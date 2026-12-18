package dev.antty.session

import dev.antty.bridge.ApprovalCenter
import dev.antty.sandbox.ProotCommand
import dev.antty.sandbox.RootPath
import dev.antty.sandbox.RootfsInstaller
import dev.antty.settings.SettingsStore
import dev.antty.sandbox.Compat
import dev.antty.sandbox.EnvDirs
import dev.antty.sandbox.Distros
import dev.antty.sandbox.EnvManifest
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * 生成环境里的 ~/AGENTS.md（实际文件在 /.antty/AGENTS.md）：告诉 Agent（和人）这是什么环境、有哪些桥接、被拦下时该怎么做（画布 10 屏）。
 * 它只是说明，真正的拦截永远在桥接上：Agent 读错或不读这份文件，安全性都不受影响。
 * 给 Agent 看的文字固定英文（不跟 App 语言），只有开头的「用户语言」一行跟着变。
 */
object EnvDoc {
    /** 换成 Debian 之前（Alpine）的主目录，RootfsInstaller 搬进来的。 */
    private val OLD_HOME = RootfsInstaller.oldHomeName("alpine")

    /**
     * 生成 AGENTS.md 的全文。它写在 [dev.antty.sandbox.AnttyOverlay] 里、绑到环境的 ~/AGENTS.md，不写进根文件系统。
     * [userLang] 是用户界面语言的 BCP 47 标签（en / zh-Hans / zh-Hant）。
     */
    /** 现在 su / adb 由哪个特权来源、以什么身份执行（英文一句，[dev.antty.priv.HostRouter.describeRoute] 生成）。 */
    data class Routes(val su: String, val adb: String)

    fun text(
        env: EnvDirs,
        approvals: ApprovalCenter,
        userLang: String = "en",
        limitations: List<Compat.Entry> = emptyList(),
        manifest: EnvManifest? = null,
        pm: Distros.PackageManager? = null,
        routes: Routes? = null,
    ): String {
        val home = runCatching { RootPath.resolve(env.rootfs.toPath(), ProotCommand.HOME) }.getOrNull()
        val oldHome = OLD_HOME.takeIf { home != null && Files.isDirectory(home.resolve(it), NOFOLLOW_LINKS) }?.let { "~/$it" }
        val missing = BASICS.filter { (_, path) -> !EnvManifest.isFile(env.rootfs.toPath(), path) }.map { it.first }
        val bundled = manifest == null || manifest.source.kind == EnvManifest.SOURCE_BUNDLED
        return render(
            approvals.timeoutSec, approvals.remembered.value, oldHome, userLang, envId = env.id, limitations = limitations, missing = missing,
            system = if (bundled) DEBIAN_SYSTEM else systemLine(manifest!!, libc(env.rootfs.toPath())),
            packages = if (bundled) DEBIAN_PACKAGES else packagesLine(pm),
            install = if (bundled) "apt install -y" else pm?.install,
            routes = routes,
        )
    }

    /** 内置环境的说明（推荐版 Debian）。 */
    internal const val DEBIAN_SYSTEM = "Debian 13 (trixie, glibc) on Android"
    internal const val DEBIAN_PACKAGES =
        "Packages: apt (run `apt update` first, then `apt install -y python3 nodejs git`). You are already (fake) root; sudo is not needed and not installed"

    /** 导入的环境：os-release 的名字和 C 库。 */
    internal fun systemLine(m: EnvManifest, libc: String?): String {
        val name = m.os?.prettyName ?: m.os?.name ?: m.name
        val from = when (m.source.kind) {
            EnvManifest.SOURCE_OCI -> "pulled by the user from the container image `${m.source.ref ?: "?"}`"
            EnvManifest.SOURCE_CATALOG -> "installed from the antty distribution catalog"
            else -> "imported by the user from a rootfs archive"
        }
        return "$name${libc?.let { " ($it)" } ?: ""} on Android, $from"
    }

    internal fun packagesLine(pm: Distros.PackageManager?): String =
        if (pm == null) "Packages: no package manager was recognised in this environment. You are already (fake) root; sudo is not needed"
        else "Packages: ${pm.agentHint}. You are already (fake) root; sudo is not needed"

    /** 看动态载入器认 C 库：glibc 还是 musl（Agent 下载预编译程序时要知道）。 */
    internal fun libc(rootfs: java.nio.file.Path): String? = when {
        listOf("/lib/ld-musl-aarch64.so.1").any { EnvManifest.isFile(rootfs, it) } -> "musl libc"
        listOf("/lib/ld-linux-aarch64.so.1", "/lib64/ld-linux-aarch64.so.1", "/usr/lib/ld-linux-aarch64.so.1").any { EnvManifest.isFile(rootfs, it) } -> "glibc"
        else -> null
    }

    /**
     * 推荐版 rootfs（tools/sandbox/build-rootfs.sh）自带的几个包 → 判断装没装的文件。老环境是 slim，没有它们；
     * 用户也可能卸掉。AGENTS.md 按环境里实际有的写。
     */
    internal val BASICS = listOf(
        "ca-certificates" to "/etc/ssl/certs/ca-certificates.crt",
        "curl" to "/usr/bin/curl",
        "unzip" to "/usr/bin/unzip",
    )

    /** [missing] 是 [BASICS] 里没装的包名；[install] 是这个环境的安装命令（不认识的包管理器为 null）。 */
    internal fun basicsLine(missing: List<String>, install: String? = "apt install -y"): String =
        if (missing.isEmpty()) {
            "Preinstalled: ca-certificates, curl and unzip (enough for `curl -fsSL ... | bash` installers). There is no editor; install one if you need it" +
                (install?.let { " (for example `$it vim`)" } ?: "")
        } else {
            "Not installed: ${missing.joinToString(", ")}, and no editor. Install what you need first" +
                (install?.let { " (for example `$it ${missing.joinToString(" ")} vim`)" } ?: "")
        }

    /** 语言标签 → 英文语言名（给 Agent 看，固定英文，不进资源）。 */
    internal fun languageName(tag: String): String = when (tag) {
        "zh-Hans" -> "Simplified Chinese"
        "zh-Hant" -> "Traditional Chinese"
        else -> "English"
    }

    /** [oldHome]：换成 Debian 之前的主目录在环境里的位置（比如「~/alpine-home」），没有就是 null。 */
    fun render(
        timeoutSec: Int,
        remembered: ApprovalCenter.Remembered,
        oldHome: String? = null,
        userLang: String = "en",
        envId: String = "debian",
        limitations: List<Compat.Entry> = emptyList(),
        missing: List<String> = emptyList(),
        routes: Routes? = null,
        system: String = DEBIAN_SYSTEM,
        packages: String = DEBIAN_PACKAGES,
        install: String? = "apt install -y",
    ): String = """
        |User language: ${languageName(userLang)} ($userLang). Everything antty prints is in English so its meaning stays stable; talk to the user in their language.
        |
        |# Environment (generated by antty, do not edit)
        |
        |$system · runs under proot · the root you see is fake: processes have no real privileges
        |Environment id: `$envId` (also in `${'$'}ANTTY_ENV`); each environment has its own root filesystem and its own copy of this file
        |$packages
        |${basicsLine(missing, install)}
        |${oldHomeLine(oldHome)}
        |# Bridge
        |
        |- su   runs the command as root on the host (`sh -c`, in antty's privileged helper). High risk: the user must approve every time and it cannot be remembered. Needs a rooted device (Magisk / KernelSU / APatch, whose su manager asks once when antty first needs root) or Shizuku started as root
        |- adb  is a facade, not a real adb: there is one device (this phone, serial `antty`) and commands run on it as the shell user (uid 2000): through Shizuku, or on a rooted device through antty's root helper, which drops to that user first. Each one needs approval except `devices`, `get-state`, `get-serialno` and `version`, which antty answers itself
        |  - `adb shell <command...>` and `adb exec-out <command...>` (binary-safe: `adb exec-out screencap -p > s.png`); options -n, -T, -x
        |  - `adb install [-r] [-d] [-t] [-g] file.apk` and `adb uninstall [-k] package` (high risk: asked every time)
        |  - `adb push <local file> <device path>` and `adb pull <device file> [local path]`: single files; a pulled file appears only when the pull succeeds (until then it is a hidden `.<name>.antty-pull-<pid>` next to it)
        |  - `adb logcat [options...]` streams until you stop it; `adb logcat -d` prints and exits
        |  - `adb reboot [bootloader|recovery]` (high risk)
        |  - not supported (exit 64 with the reason): interactive `adb shell`, `adb shell -t`, root, remount, sideload, tcpip, connect, pair, forward, reverse (not needed: localhost is the phone), install-multiple, directories in push and pull (use `tar c dir | adb shell tar x -C /sdcard`)
        |
        |${routeLines(routes)}
        |Just run `su -c 'command'` or `adb ...` and it goes through the bridge; `antty su <command>` works too. `su` and `adb` resolve to `/.antty/bin`, which is first on PATH. `antty info` shows which privilege sources are available.
        |Risk labels: `read` (recognised read-only commands such as `pm list`, `settings get`, `getprop`), `normal`, `high`. They are only labels: every command still needs approval, and high-risk ones cannot be remembered.
        |Do not call `/usr/bin/su` directly: it may be the distribution's own su, which only switches between fake users inside proot and gives no Android privileges.
        |`su -c` takes exactly one argument: quote the whole command.
        |Standard input, output and error go straight to the host command: output streams as it is produced, binary-safe, with no size limit, so pipes and redirections work (`su -c 'logcat -d' | grep foo`). Interrupting antty (Ctrl-C, killing it) stops the host command.
        |
        |# When a request is held
        |
        |The command prints a request number, its risk and the timeout, and exits with code 75. Use `antty wait <number>` to get the result, or carry on with other work.
        |If `antty wait` is interrupted (Ctrl-C, tool timeout) the request stays valid; wait on the same number again.
        |- Approved: the command's output, and its own exit code
        |- Denied, or no answer within the timeout ($timeoutSec s): exit code 77
        |- Usage error: exit code 64, no approval request is made
        |
        |For `adb install`, `push` and `pull` the local file is opened when you run the command; `antty wait` uses that same file, so run the original command again if the app says the file is gone.
        |
        |For a machine-readable result, run `antty --json su ...` or set `ANTTY_FORMAT=json`: the app's reply is printed as one JSON line on stdout, after the command's own output (fields: `status`, `exit`, `id`, `reason`, `risk`, `riskCode`, `timeoutSec`, `text`). Codes in `status`, `reason` and `riskCode` are stable.
        |
        |After a denial, do not retry the same action in another form: every call goes through the same bridge, so rewording changes nothing.
        |
        |# MCP (optional)
        |
        |The commands above are the main interface. If your agent prefers MCP, `antty mcp` is a stdio MCP server on the same bridge with the same approvals. Tools: `android_shell`, `android_root`, `android_install`, `android_push`, `android_pull`, `approval_wait`, `bridge_info`.
        |Set it up with the snippet printed by `antty mcp --print-config claude` (or `codex`, `json`); it changes no files. Start the agent from an antty session: the server uses that session's `ANTTY_BRIDGE` and `ANTTY_TOKEN`.
        |A result with `"status": "pending"` has a `request_id`: call `approval_wait` with it (`wait_seconds` 0-120, default 45). Approval happens only in the antty app; an MCP client cannot approve, even one set to auto-approve tool calls.
        |`apk_path` and `local_path` are absolute paths in this environment (or start with `~/`). stdout and stderr are cut at 64 KiB each: redirect large output to a file on the phone and fetch it with `android_pull`.
        |Third-party MCP servers: stdio servers (`npx ...`, `uvx ...`) run like any other program. This environment shares the phone's network, so a server listening on localhost is reachable by every app on the phone: give local HTTP servers authentication, or use stdio. Docker is not available.
        |
        |# Known limitations
        |
        |Known problems of this environment under proot on Android. When you hit one of these errors, use the fix given here instead of reworking the system.
        |`antty doctor` checks the ones it can and prints OK or the problem with its fix (`antty doctor --json` for a machine-readable result; exit code 1 when something fails). It needs no approval.
        |
        |${limitationLines(limitations)}
        |
        |# Settings
        |
        |Appearance, terminal, keyboard and other ordinary settings are in `${SettingsStore.ENV_CONFIG_PATH}` (JSON); the app re-reads it on save.
        |Approval settings (timeout, whether global grants are allowed) are not in this file. Only the user can change them, in the app's settings screen.
        |
        |# Remembered grants
        |
        |Usually what is remembered is the full command: only an identical command is allowed without asking. Entries marked [session <id>] apply to that session only (your session id is in `${'$'}ANTTY_SESSION`); entries marked [global] apply to every session.
        |Entries marked [prefix] cover every `adb shell` (or `adb exec-out`) command that starts with those words and is a simple command: words separated by single spaces, only letters, digits and `_ . / = : @ % + , -`, nothing like `;`, `|`, `${'$'}`, quotes or redirections. A prefix marked (read-only) only covers commands antty also classifies as read-only. Add arguments after the prefix words, never before them.
        |High-risk operations (su, install, uninstall, delete and so on) cannot be remembered and need approval every time, even when they start with a remembered prefix.
        |
        |${grantLines(remembered)}
        |""".trimMargin()

    private fun oldHomeLine(oldHome: String?): String =
        if (oldHome == null) "" else "The home directory from before the switch to Debian (Alpine) is kept in `$oldHome`; move things out as needed.\n"

    /** 知识库里和这个环境相关的条目，一条一行（固定英文）。 */
    private fun limitationLines(entries: List<Compat.Entry>): String =
        if (entries.isEmpty()) "(none recorded)"
        else entries.joinToString("\n") { e ->
            val auto = if (e.auto) " (handled automatically)" else ""
            "- `${e.id}`$auto: ${e.symptom}. Cause: ${e.cause}. Fix: ${e.fix}."
        }

    /** 「su / adb 现在由谁执行」；还不知道（单元测试、来源还没登记）时不写。 */
    private fun routeLines(r: Routes?): String =
        if (r == null) "" else "Right now: su ${r.su}; adb ${r.adb}. `antty info` shows every privilege source and its state."

    private fun prefixLine(scope: String, p: dev.antty.bridge.PrefixRule) =
        "- [$scope] [prefix] `${p.display}`" + if (p.readOnly) " (read-only)" else ""

    private fun grantLines(r: ApprovalCenter.Remembered): String {
        val lines = r.global.sorted().map { "- [global] `$it`" } +
            r.globalPrefixes.sortedBy { it.key }.map { prefixLine("global", it) } +
            r.sessions.toSortedMap().flatMap { (session, keys) -> keys.sorted().map { "- [session $session] `$it`" } } +
            r.sessionPrefixes.toSortedMap().flatMap { (session, rules) -> rules.sortedBy { it.key }.map { prefixLine("session $session", it) } }
        return if (lines.isEmpty()) "(none)" else lines.joinToString("\n")
    }
}
