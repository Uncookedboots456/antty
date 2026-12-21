package dev.antty.sandbox

import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * `antty doctor` 的检查：在 App 这边只读地看环境（不起 proot，不改任何东西），经桥接把结果交给环境里的 antty。
 * 每项检查对应 [Compat] 里的一条（同一个 id）。说明固定英文。
 *
 * 和 Android 相关的事实（系统版本、能不能解析域名、子进程限制开关、EnvDoctor 的报告）由调用方经 [Facts] 给，
 * 这里只用 java.nio，可以在 JVM 上做单元测试。
 */
class Doctor(
    private val env: EnvDirs,
    private val manifest: EnvManifest,
    private val entries: List<Compat.Entry>,
    private val facts: Facts,
    /** DNS 检查解析的域名：环境的软件源（见 Distros.Match.probeHost），默认 Debian 的。 */
    private val probeHost: String = PROBE_HOST,
) {
    class Facts(
        val sdk: Int,
        /** Android 14+ 开发者选项「停用子进程限制」：true 已停用，false 没停用，null 读不到。 */
        val phantomMonitorDisabled: Boolean?,
        /** 在 App 这边解析域名（看手机能不能上网、DNS 通不通）。 */
        val resolves: (String) -> Boolean,
        /** EnvDoctor 的检查结果（dpkg 数据库、断掉的假硬链接）；null 表示没查。 */
        val dpkg: () -> EnvDoctor.Report?,
        /** App 是否不受电池优化限制：true 不受限，false 受限，null 读不到。 */
        val batteryUnrestricted: Boolean? = null,
    )

    /** [status]：ok / warn / fail / info。[fix] 只在有问题时给。 */
    @Serializable
    data class Result(val id: String, val status: String, val detail: String, val fix: String? = null)

    fun run(): List<Result> = entries.filter { it.check }.mapNotNull { e ->
        runCatching { check(e) }.getOrElse { Result(e.id, WARN, "check failed: ${it.message ?: it.javaClass.simpleName}") }
    }

    private fun check(e: Compat.Entry): Result? = when (e.id) {
        "ca-certificates" -> {
            val f = runCatching { RootPath.resolve(env.rootfs.toPath(), CA_BUNDLE) }.getOrNull()
            if (f != null && Files.isRegularFile(f, NOFOLLOW_LINKS) && Files.size(f) > 0) ok(e, "CA certificate bundle present")
            else fail(e, "No CA certificate bundle ($CA_BUNDLE): HTTPS will fail")
        }
        "dns" -> {
            val servers = runCatching { env.overlay.resolve(AnttyOverlay.RESOLV_FILE).readLines() }.getOrDefault(emptyList())
                .filter { it.startsWith("nameserver") }.map { it.removePrefix("nameserver").trim() }
            when {
                servers.isEmpty() -> fail(e, "No nameservers in /etc/resolv.conf")
                !facts.resolves(probeHost) -> fail(e, "Cannot resolve $probeHost (nameservers: ${servers.joinToString()}); the phone may be offline")
                servers == AnttyOverlay.FALLBACK_DNS -> Result(e.id, WARN,
                    "Using fallback public DNS (${servers.joinToString()}) because the phone's DNS could not be read; $probeHost resolves", e.fix)
                else -> ok(e, "nameservers: ${servers.joinToString()}; $probeHost resolves")
            }
        }
        "apt-sandbox" -> {
            val conf = runCatching { env.overlay.resolve(AnttyOverlay.APT_FILE).readText() }.getOrDefault("")
            if ("APT::Sandbox::User \"root\"" in conf) ok(e, "Handled automatically (${AnttyOverlay.APT_GUEST})")
            else fail(e, "${AnttyOverlay.APT_GUEST} is missing; open a new session to regenerate it")
        }
        "link2symlink-damage" -> {
            val r = facts.dpkg()
            when {
                r == null -> Result(e.id, INFO, "Not checked")
                // dpkg / apt 正在运行时包的状态可能只是还在装，结果不准：只提醒，不当成损坏
                r.busy && r.damagedEnv -> Result(e.id, WARN,
                    "dpkg or apt is running, so the package check is not reliable right now; run antty doctor again when it has finished")
                r.damagedEnv -> fail(e, "Package database or package files are damaged " +
                    "(${r.dbFiles.size} database files, ${r.brokenLinks.size + r.relinkable.size} broken links, " +
                    "${r.unconfigured.size} unconfigured, ${r.damaged.size} packages" +
                    (if (r.journalPending) ", interrupted dpkg run" else "") + ")")
                else -> ok(e, "Package database is intact")
            }
        }
        "no-systemd" -> Result(e.id, INFO, "No init system: start services by hand")
        "phantom-processes" -> when {
            facts.sdk < 31 -> ok(e, "No phantom process limit before Android 12")
            facts.phantomMonitorDisabled == true -> ok(e, "Child process restrictions are disabled")
            else -> Result(e.id, WARN, "Android may kill background processes beyond its limit", e.fix)
        }
        "background-freeze" -> when (facts.batteryUnrestricted) {
            true -> ok(e, "antty is exempt from battery optimization")
            false -> Result(e.id, WARN,
                "antty is under battery optimization: Android may freeze or kill sessions while the app is in the background", e.fix)
            null -> Result(e.id, INFO, "Not checked")
        }
        else -> null
    }

    private fun ok(e: Compat.Entry, detail: String) = Result(e.id, OK, detail)
    private fun fail(e: Compat.Entry, detail: String) = Result(e.id, FAIL, detail, e.fix)

    /** 给终端看的报告（固定英文）。 */
    fun render(results: List<Result>): String = buildString {
        val os = manifest.os?.prettyName ?: manifest.name
        append("antty doctor · environment ").append(env.id).append(" (").append(os).append(")\n")
        val width = results.maxOfOrNull { it.id.length } ?: 0
        for (r in results) {
            append(LABEL.getValue(r.status)).append(' ').append(r.id.padEnd(width)).append("  ").append(r.detail).append('\n')
            r.fix?.let { append(" ".repeat(7 + width + 2)).append("fix: ").append(it).append('\n') }
        }
        val problems = results.count { it.status == FAIL || it.status == WARN }
        append(if (problems == 0) "No problems found." else "$problems problem(s) found.")
        append(" Known limitations of this environment are listed in ~/AGENTS.md.\n")
    }

    companion object {
        const val OK = "ok"
        const val WARN = "warn"
        const val FAIL = "fail"
        const val INFO = "info"
        private val LABEL = mapOf(OK to "[ ok ]", WARN to "[warn]", FAIL to "[FAIL]", INFO to "[info]")
        const val CA_BUNDLE = "/etc/ssl/certs/ca-certificates.crt"
        /** 解析这个域名来看网络和 DNS（Debian 的软件源，apt 本来就要连它）。 */
        const val PROBE_HOST = "deb.debian.org"

        /** 有 fail 时退出码 1，否则 0。 */
        fun exitCode(results: List<Result>): Int = if (results.any { it.status == FAIL }) 1 else 0
    }
}
