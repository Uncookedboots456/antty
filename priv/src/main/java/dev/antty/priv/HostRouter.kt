package dev.antty.priv

/**
 * 按命令要的身份，从登记的来源里挑一个（architecture.md 2.4）。只认 [PrivilegeSource] 接口，不认具体来源。
 *
 * 顺序：设置里「优先使用」的来源排第一（它能用的话）；其余已连上的优先，其次是能连的，同一档里按来源的 [PrivilegeSource.Factory.order]。
 * 都用不了时抛 [SourceUnavailable]：没有任何来源能给这个身份 → `no_privilege_source`；否则用第一个来源自己的原因码。
 * 「优先使用」设成 [OFF] 时所有来源都不用（`sources_off`）。
 */
class HostRouter(val sources: List<PrivilegeSource>) {

    /** 一条路：用哪个来源的 helper，要不要降权到 shell。 */
    class Route(val source: PrivilegeSource, val helper: IPrivHelper, val asShell: Boolean)

    /** 还没执行时预告的路（批准卡片的身份行、AGENTS.md）：用哪个来源，会不会降权（不知道时为 null）。 */
    class Preview(val source: PrivilegeSource, val identity: Identity, val downgraded: Boolean?)

    /** 设置 › 权限与桥接 ›「优先使用」：[AUTO]、来源 id 或 [OFF]。改了下一条命令就按新的挑。 */
    @Volatile var preference: String = AUTO

    /** 给 `antty info` 看的一行：每个来源的状态和能给的身份（英文，例如 `root: ready (uid 0; root, shell)`）。 */
    fun describe(): String {
        if (sources.isEmpty()) return "none"
        if (preference == OFF) return "turned off by the user in antty settings"
        val pref = if (preference == AUTO) "" else "preferred: $preference; "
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
        val user = if (identity == Identity.ROOT) "root (uid 0)" else "the shell user (uid 2000)"
        val how = when (p.downgraded) {
            true -> ", dropped from root by antty's helper"
            null -> if (identity == Identity.SHELL) " (dropped from root if $name runs as root)" else ""
            false -> ""
        }
        val state = if (p.source.status.value is SourceStatus.Ready) "" else "; antty connects to it on first use"
        return "runs as $user via $name$how$state"
    }

    fun candidates(identity: Identity): List<PrivilegeSource> {
        if (preference == OFF) return emptyList()
        val able = sources.filter { identity in it.identities() }
        val usable = able.filter { it.status.value is SourceStatus.Ready } +
            able.filter { it.status.value.let { s -> s !is SourceStatus.Ready && s !is SourceStatus.Unavailable } }
        val preferred = usable.firstOrNull { it.id == preference } ?: return usable
        return listOf(preferred) + (usable - preferred)
    }

    /** 现在执行 [identity] 的命令会走哪个来源；没有能用的返回 null。不连、不弹授权。 */
    fun preview(identity: Identity): Preview? {
        val src = candidates(identity).firstOrNull() ?: return null
        val downgraded = when (identity) {
            Identity.ROOT -> false
            Identity.SHELL -> src.expectedUid()?.let { it != SHELL_UID }
        }
        return Preview(src, identity, downgraded)
    }

    suspend fun open(identity: Identity): Route {
        if (preference == OFF) throw SourceUnavailable("sources_off", OFF_MESSAGE)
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

    companion object {
        const val SHELL_UID = 2000
        const val AUTO = "auto"
        const val OFF = "off"
        const val OFF_MESSAGE = "Privilege sources are turned off in antty Settings > Permissions & bridge, so su and adb are unavailable. Only the user can turn them back on."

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
