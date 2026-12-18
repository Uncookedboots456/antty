package dev.antty.sandbox

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 适配问题知识库（assets/compat.json，architecture.md 1.9）：发行版在 proot / Android 上的已知问题，每条一个现象、原因、办法。
 * 用在三处：AGENTS.md 的「Known limitations」、环境里的 `antty doctor`（[Doctor]）、以后环境详情页的「适配说明」。
 * 文字固定英文（给 Agent 和 `antty doctor`）；界面以后按 [Entry.id] 查资源显示。
 */
object Compat {
    @Serializable
    data class Base(val version: Int = 1, val entries: List<Entry> = emptyList())

    /**
     * [check] 为 true 时 [Doctor] 有对应的检查（按 [id] 找）；[auto] 表示 antty 已经自动处理了。
     */
    @Serializable
    data class Entry(
        val id: String,
        val category: String,
        val appliesTo: AppliesTo = AppliesTo(),
        val symptom: String,
        val cause: String,
        val fix: String,
        val auto: Boolean = false,
        val check: Boolean = false,
    )

    /** 适用范围：每项为空表示不限。[os] 和 os-release 的 ID、ID_LIKE 比较。 */
    @Serializable
    data class AppliesTo(val packageManager: List<String> = emptyList(), val os: List<String> = emptyList())

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(text: String): Base = json.decodeFromString(Base.serializer(), text)

    /** 和环境 [m] 相关的条目。 */
    fun forEnv(base: Base, m: EnvManifest): List<Entry> = base.entries.filter { applies(it, m) }

    fun applies(e: Entry, m: EnvManifest): Boolean {
        val pm = e.appliesTo.packageManager
        if (pm.isNotEmpty() && m.packageManager !in pm) return false
        val os = e.appliesTo.os
        if (os.isNotEmpty()) {
            val ids = listOfNotNull(m.os?.id) + m.os?.idLike.orEmpty()
            if (ids.none { it in os }) return false
        }
        return true
    }

    /**
     * 「适配说明」里的一项：[handled] 为 true 是 antty 已经处理了（装的时候改了配置，或者靠绑定），false 是已知限制（只能知道、绕开）。
     */
    data class Item(val entry: Entry, val handled: Boolean)

    /**
     * 条目 [e] 在环境 [m] 里算不算已处理：标了 auto，而且如果它对应安装时改 rootfs 的修改（[fixIds] 里有它的 id，比如 pacman 的三项），
     * 要环境清单的 appliedFixes 里真的有它；绑定类的（apt-sandbox）装环境时不改 rootfs，标了 auto 就是处理了。
     */
    fun handled(e: Entry, m: EnvManifest, fixIds: Set<String>): Boolean = e.auto && (e.id !in fixIds || e.id in m.appliedFixes)

    /** 预检报告和适配说明页用：和环境相关的条目，已处理的排前面（各自保持知识库里的顺序）。 */
    fun items(base: Base, m: EnvManifest, fixIds: Set<String>): List<Item> =
        forEnv(base, m).map { Item(it, handled(it, m, fixIds)) }.sortedByDescending { it.handled }
}
