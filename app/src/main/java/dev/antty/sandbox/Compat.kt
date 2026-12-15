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
}
