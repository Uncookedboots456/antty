package dev.antty.sandbox

/**
 * 装完环境给的预检报告（architecture.md 1.9）：架构、登录 shell、包管理器、自动处理了哪些、已知不支持哪些。
 * 纯数据，界面和测试都用它；适配说明页顶上也是这份。
 */
data class PreflightReport(
    val arch: String,
    val shell: String,
    /** apt / apk / …；null 是没认出来（「通用」）。 */
    val packageManager: String?,
    /** 已自动处理的 compat 条目 id。 */
    val handled: List<String>,
    /** 已知限制的 compat 条目 id（只能知道、绕开）。 */
    val limitations: List<String>,
) {
    companion object {
        fun of(m: EnvManifest, base: Compat.Base, adapters: Distros.Base): PreflightReport {
            val fixIds = adapters.packageManagers.flatMap { pm -> pm.fixes.map { it.id } }.toSet()
            val items = Compat.items(base, m, fixIds)
            return PreflightReport(
                arch = m.arch,
                shell = m.shell,
                packageManager = m.packageManager,
                handled = items.filter { it.handled }.map { it.entry.id },
                limitations = items.filter { !it.handled }.map { it.entry.id },
            )
        }
    }
}
