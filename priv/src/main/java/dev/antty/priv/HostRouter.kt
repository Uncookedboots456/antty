package dev.antty.priv

/**
 * 按命令要的身份，从登记的来源里挑一个（architecture.md 2.4）。只认 [PrivilegeSource] 接口，不认具体来源。
 *
 * [AUTO]：已连上的优先，其次是能连的，同一档里按来源的 [PrivilegeSource.Factory.order]；前一个连不上就试下一个。
 * 都用不了时抛 [SourceUnavailable]：没有任何来源能给这个身份 → `no_privilege_source`；否则用第一个来源自己的原因码。
 * 「优先使用」选了具体来源（2026-12-19 用户定）：**只用它，不回退**。它不可用就用它自己的原因码和文字；
 * 它给不了这个身份（例如 adb 模式的 Shizuku 和 su）→ [LACKS_IDENTITY]。
 * 选的 id 在这个包里没有登记（例如去掉了 `:priv-shizuku`）时当 [AUTO]，和设置页显示「自动」一致。
 * 「优先使用」设成 [OFF] 时所有来源都不用（`sources_off`）。
 */
class HostRouter(val sources: List<PrivilegeSource>) {

    /** 一条路：用哪个来源的 helper，要不要降权到 shell。 */
    class Route(val source: PrivilegeSource, val helper: IPrivHelper, val asShell: Boolean)

    /**
     * 还没执行时预告的路（批准卡片的身份行、AGENTS.md）：用哪个来源，会不会降权（不知道时为 null）。
     * [available] 为 false 只出现在选了具体来源、而它现在用不了的时候（不回退，执行时会是 69）。
     */
    class Preview(val source: PrivilegeSource, val identity: Identity, val downgraded: Boolean?, val available: Boolean = true)

    /** 设置 › 权限与桥接 ›「优先使用」：[AUTO]、来源 id 或 [OFF]。改了下一条命令就按新的挑。 */
    @Volatile var preference: String = AUTO

    /** 「优先使用」选中、且在这个包里登记了的来源；[AUTO]、[OFF] 或没登记的 id 时为 null。 */
    fun pinned(): PrivilegeSource? = sources.firstOrNull { it.id == preference }

    /** 给 `antty info` 看的一行：每个来源的状态和能给的身份（英文，例如 `root: ready (uid 0; root, shell)`）。 */
    fun describe(): String {
        if (sources.isEmpty()) return "none"
        if (preference == OFF) return "turned off by the user in antty settings"
        val pref = pinned()?.let { "only ${it.id} (chosen in antty settings, no fallback); " } ?: ""
        return pref + sources.joinToString("; ") { src ->
            val state = when (val st = src.status.value) {
                is SourceStatus.Ready -> "ready (uid ${st.uid})"
                is SourceStatus.Unavailable -> "unavailable (${st.code})"
                SourceStatus.Available -> "available, not connected yet"
                SourceStatus.Connecting -> "connecting"
            }
            "${src.id}: $state, gives ${src.identities().joinToString(", ") { it.name.lowercase() }}"
        }
    }

    /** AGENTS.md 里「现在 su / adb 由谁执行」的一句（英文）。 */
    fun describeRoute(identity: Identity): String {
        if (preference == OFF) return "unavailable: privilege sources are turned off in antty settings (exit 69)"
        val p = preview(identity) ?: return "unavailable right now: no privilege source is ready (exit 69; `antty info` shows why)"
        val name = p.source.label() ?: p.source.id
        if (!p.available) {
            // 来源没起来时它报的身份不全（例如 Shizuku 停了只剩 SHELL），先说「没准备好」
            val why = if (p.source.status.value is SourceStatus.Unavailable || identity in p.source.identities()) "is not ready" else "cannot run commands as ${whoOf(identity)}"
            return "unavailable right now: $name is the only privilege source allowed in antty settings and it $why " +
                "(exit 69; `antty info` shows why)"
        }
        val user = if (identity == Identity.ROOT) "root (uid 0)" else "the shell user (uid 2000)"
        val how = when (p.downgraded) {
            true -> ", dropped from root by antty's helper"
            null -> if (identity == Identity.SHELL) " (dropped from root if $name runs as root)" else ""
            false -> ""
        }
        val state = if (p.source.status.value is SourceStatus.Ready) "" else "; antty connects to it on first use"
        val only = if (pinned() != null) "; the only source allowed in antty settings" else ""
        return "runs as $user via $name$how$state$only"
    }

    /** 按顺序要试的来源。选了具体来源时只有它（它能给这个身份、也不是 Unavailable 时），否则为空。 */
    fun candidates(identity: Identity): List<PrivilegeSource> {
        if (preference == OFF) return emptyList()
        pinned()?.let { src -> return if (usable(src, identity)) listOf(src) else emptyList() }
        val able = sources.filter { identity in it.identities() }
        return able.filter { it.status.value is SourceStatus.Ready } +
            able.filter { it.status.value.let { s -> s !is SourceStatus.Ready && s !is SourceStatus.Unavailable } }
    }

    private fun usable(src: PrivilegeSource, identity: Identity) =
        identity in src.identities() && src.status.value !is SourceStatus.Unavailable

    /**
     * 现在执行 [identity] 的命令会走哪个来源；没有能用的返回 null。选了具体来源而它用不了时返回它、`available = false`。
     * 不连、不弹授权。
     */
    fun preview(identity: Identity): Preview? {
        if (preference == OFF) return null
        val pin = pinned()
        if (pin != null && !usable(pin, identity)) return Preview(pin, identity, downgraded = null, available = false)
        val src = candidates(identity).firstOrNull() ?: return null
        val downgraded = when (identity) {
            Identity.ROOT -> false
            Identity.SHELL -> src.expectedUid()?.let { it != SHELL_UID }
        }
        return Preview(src, identity, downgraded)
    }

    suspend fun open(identity: Identity): Route {
        if (preference == OFF) throw SourceUnavailable("sources_off", OFF_MESSAGE)
        pinned()?.let { return openPinned(it, identity) }
        val able = sources.filter { identity in it.identities() }
        if (able.isEmpty()) throw SourceUnavailable("no_privilege_source", noSourceMessage(identity))
        able.forEach { if (it.status.value is SourceStatus.Unavailable) it.probe() }
        var last: SourceUnavailable? = null
        for (source in candidates(identity)) {
            try {
                // 不弹授权：没授权的来源在 status 里就是 Unavailable，不会走到这里；这里再保险一次
                val helper = source.connect(interactive = false)
                return Route(source, helper, asShell = identity == Identity.SHELL && helper.uid() != SHELL_UID)
            } catch (e: SourceUnavailable) {
                last = e
            }
        }
        throw last ?: able.first().let { src ->
            val code = (src.status.value as? SourceStatus.Unavailable)?.code ?: "no_privilege_source"
            SourceUnavailable(code, src.unavailableMessage(code, identity))
        }
    }

    /** 只用选中的来源：先让它重新看一眼状态，不可用就用它自己的原因；连不上的异常原样抛出，不试别的来源。 */
    private suspend fun openPinned(src: PrivilegeSource, identity: Identity): Route {
        if (src.status.value is SourceStatus.Unavailable) src.probe()
        (src.status.value as? SourceStatus.Unavailable)?.let {
            throw SourceUnavailable(it.code, src.unavailableMessage(it.code, identity))
        }
        if (identity !in src.identities()) {
            val name = src.label() ?: src.id
            throw SourceUnavailable(
                LACKS_IDENTITY,
                "$name is the only privilege source allowed in antty Settings > Permissions & bridge, " +
                    "and it cannot run commands as ${whoOf(identity)}. Only the user can choose another source there.",
            )
        }
        val helper = src.connect(interactive = false)
        return Route(src, helper, asShell = identity == Identity.SHELL && helper.uid() != SHELL_UID)
    }

    companion object {
        const val SHELL_UID = 2000
        const val AUTO = "auto"
        const val OFF = "off"
        /** 选中的来源给不了要的身份（例如 adb 模式的 Shizuku 和 su）。 */
        const val LACKS_IDENTITY = "preferred_source_lacks_identity"
        const val OFF_MESSAGE = "Privilege sources are turned off in antty Settings > Permissions & bridge, so su and adb are unavailable. Only the user can turn them back on."

        private fun whoOf(identity: Identity) = if (identity == Identity.ROOT) "root" else "the shell user (adb)"

        private fun noSourceMessage(identity: Identity) = when (identity) {
            Identity.ROOT -> "No root source is available in this build of antty."
            Identity.SHELL -> "No privilege source for adb (shell) is available in this build of antty."
        }

        /** 给 Agent 看的英文（机器码在 code 里）。 */
        fun unavailableMessage(code: String, identity: Identity): String = when (code) {
            "no_root" -> if (identity == Identity.ROOT) "The device is not rooted (no su on the host), so su is unavailable."
                else "No privilege source for adb: the device is not rooted."
            "root_denied" -> "The su manager (Magisk / KernelSU / APatch) refused antty root access. Ask the user to grant it there."
            "root_timeout" -> "Timed out waiting for root access (the su manager prompt was not answered)."
            "root_failed" -> "Could not start antty's root helper."
            else -> "No privilege source is available ($code)."
        }
    }
}
