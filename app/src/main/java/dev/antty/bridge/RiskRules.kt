package dev.antty.bridge

import dev.antty.bridge.ApprovalCenter.Assessment
import dev.antty.bridge.ApprovalCenter.Risk

/**
 * 风险分级 v2（architecture.md 2.7）。这只是给批准卡片和 Agent 看的标签，以及「能不能记住」的依据，不是拦截：
 * 不管分成哪级，都要经过批准。所以拿不准的一律往高里标。
 *
 * - su、install、uninstall、reboot 这几种操作本身就是高风险。
 * - shell 命令是「简单命令」（每段只含 [HostExecutor.shellQuote] 的免引号字符，第一段不含 `=`）时，按「命令 + 子命令」查 [TABLE]：
 *   只读的标 READ，危险的标 HIGH。查不到的再在全文找危险词。
 * - 不是简单命令的（有 `;`、`|`、`$`、引号…）照旧在全文找危险词 [WORDS]：参数先按非单词字符切开，
 *   `sh -c "pm uninstall x"` 里的 pm 和 uninstall 也要认出来。
 *
 * [Assessment.reason] 是给 Agent 看的固定英文短语，[Assessment.code] 是机器码，界面按 `approval_risk_<code>` 查资源。
 */
object RiskRules {
    private fun high(code: String, reason: String) = Assessment(Risk.HIGH, reason, code)
    private val READ = Assessment(Risk.READ)
    private val NORMAL = Assessment(Risk.NORMAL)

    private val UNINSTALL = high("uninstall_app", "Uninstall app")
    private val INSTALL = high("install_app", "Install app")
    private val DELETE = high("delete_files", "Delete files")
    private val REBOOT = high("reboot_device", "Reboot device")
    private val WIPE = high("wipe_data", "Wipe data")
    private val FORMAT = high("format", "Format storage")
    private val RAW_WRITE = high("raw_device_write", "Write directly to a device")
    private val SETPROP = high("set_system_property", "Change system properties")
    private val SETTINGS = high("change_system_settings", "Change system settings")
    private val PACKAGES = high("manage_packages", "Manage packages")
    private val CLEAR_DATA = high("clear_app_data", "Clear app data")
    private val PERMISSIONS = high("change_permissions", "Change app permissions")
    private val DISABLE_APP = high("disable_app", "Disable app")
    private val STOP = high("stop_app", "Stop apps or processes")
    private val INPUT = high("simulate_input", "Send input events")
    private val SERVICE = high("control_system_service", "Control a system service")
    private val CLEAR_LOGS = high("clear_logs", "Clear or resize system logs")
    private val WRITE_FILES = high("write_files", "Write files")

    fun classify(op: Operation): Assessment = when (op.kind) {
        Operation.Kind.SU -> high("run_as_root", "Run as root")
        Operation.Kind.INSTALL -> INSTALL
        Operation.Kind.UNINSTALL -> UNINSTALL
        Operation.Kind.REBOOT -> REBOOT
        Operation.Kind.LOGCAT -> logcat(op.hostArgv.drop(1))
        Operation.Kind.PUSH, Operation.Kind.PULL -> NORMAL
        Operation.Kind.SHELL, Operation.Kind.EXEC_OUT -> shell(op.command.orEmpty())
    }

    /** 免引号字符：和 [HostExecutor.shellQuote] 不加引号的集合一致（只限 ASCII）。 */
    private val SIMPLE_WORD = Regex("[A-Za-z0-9_./=:@%+,-]+")

    /** 简单命令按空格切开的各段；不是简单命令时返回 null。 */
    fun simpleWords(command: String): List<String>? {
        val words = command.trim().split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty() || words.any { !SIMPLE_WORD.matches(it) } || '=' in words[0]) return null
        return words
    }

    fun shell(command: String): Assessment {
        val words = simpleWords(command) ?: return scan(command)
        return table(words) ?: scan(command)
    }

    /**
     * 只读的命令。大多数整条都是读；dumpsys、screencap、date、logcat 要看参数（见 [table]），
     * 带写文件 / 改状态的参数时不算只读，所以只读前缀不会顺带放行它们。
     */
    private val READ_COMMANDS = setOf(
        "getprop", "dumpsys", "ls", "cat", "id", "df", "whoami", "uname", "pwd", "ps", "date", "stat", "du",
        "head", "tail", "wc", "grep", "echo", "which", "uptime", "free", "readlink", "realpath", "getenforce",
        "md5sum", "sha1sum", "sha256sum", "file", "lsof", "netstat", "printenv", "true", "false",
        "screencap", "test", "[", "basename", "dirname", "sleep",
    )

    /**
     * 有子命令的命令要几段才算「到了子命令」（和下面 [table] 的分支一一对应：pm 看第 2 段、cmd 看第 3 段…）。
     * 前缀规则至少要这么长；[READ_COMMANDS] 和 logcat 没有子命令，1 段就够。不在这两处的命令不能记成前缀。
     */
    private val SUBCOMMAND_DEPTH = mapOf(
        "pm" to 2, "cmd" to 3, "settings" to 2, "appops" to 2, "am" to 2, "wm" to 2,
        // dumpsys 的参数交给服务自己的 dump，有的会改状态（battery set、deviceidle force-idle），前缀至少要到服务
        "dumpsys" to 2,
    )

    /** 命令 [cmd] 的前缀规则最少要几段；不能记成前缀时返回 null。 */
    fun prefixDepth(cmd: String): Int? = when {
        cmd in WRAPPERS || cmd == "toybox" || cmd == "busybox" -> null
        else -> SUBCOMMAND_DEPTH[cmd] ?: if (cmd in READ_COMMANDS || cmd == "logcat") 1 else null
    }

    /**
     * 会去执行别的命令的「外壳」：后面跟的才是真正要跑的东西，查表看不出来，交给全文找词。
     * toybox / busybox 后面跟的是子命令，去掉它再查。
     */
    private val WRAPPERS = setOf(
        "sh", "bash", "mksh", "ash", "env", "nice", "nohup", "timeout", "xargs", "exec", "run-as", "su", "time",
        "setsid", "chrt", "taskset", "ionice", "strace", "find", "watch", "eval", "command", "builtin", "busybox-shell",
    )

    private fun table(all: List<String>): Assessment? {
        val w = if (all[0] == "toybox" || all[0] == "busybox") all.drop(1) else all
        if (w.isEmpty()) return null
        val cmd = w[0]
        val sub = w.getOrNull(1)
        if (cmd in WRAPPERS) return null
        return when (cmd) {
            "dumpsys" -> dumpsys(w.drop(2))
            "screencap" -> screencap(w.drop(1))
            "date" -> date(w.drop(1))
            in READ_COMMANDS -> READ
            "logcat" -> logcat(w.drop(1))
            "pm" -> pm(sub)
            "cmd" -> cmd(sub, w.getOrNull(2))
            "settings" -> settings(sub)
            "appops" -> when (sub) {
                "get", "query-op" -> READ
                else -> PERMISSIONS
            }
            "am" -> when (sub) {
                "force-stop", "kill", "kill-all", "crash", "stop-user" -> STOP
                // am stack 还有 move-task、resize、remove 这些会改窗口的
                "stack" -> if (w.getOrNull(2) in setOf(null, "list", "info")) READ else SERVICE
                "get-config", "get-current-user", "get-inactive", "get-standby-bucket", "help" -> READ
                else -> null
            }
            "wm" -> if (w.size <= 2) READ else null
            "svc" -> SERVICE
            "input" -> INPUT
            "setprop" -> SETPROP
            "rm", "rmdir" -> DELETE
            "dd" -> RAW_WRITE
            "reboot" -> REBOOT
            "wipe", "recovery" -> WIPE
            "kill", "killall", "pkill" -> STOP
            else -> if (cmd.startsWith("mkfs") || cmd.startsWith("mke2fs") || cmd == "format") FORMAT else null
        }
    }

    private fun pm(sub: String?): Assessment = when (sub) {
        "list", "path", "dump", "resolve-activity", "query-activities", "query-services", "query-receivers",
        "get-install-location", "get-max-users", "has-feature", "help" -> READ
        "uninstall" -> UNINSTALL
        "install", "install-create", "install-write", "install-commit", "install-existing", "install-streaming" -> INSTALL
        "clear" -> CLEAR_DATA
        "grant", "revoke", "reset-permissions", "set-permission-flags", "clear-permission-flags" -> PERMISSIONS
        "disable", "disable-user", "disable-until-used", "hide", "suspend" -> DISABLE_APP
        "trim-caches" -> DELETE
        // pm 的子命令很多，认不出的按管理软件包算（不能记住）
        else -> PACKAGES
    }

    private fun settings(sub: String?): Assessment = when (sub) {
        "get", "list" -> READ
        else -> SETTINGS
    }

    private fun cmd(service: String?, sub: String?): Assessment = when (service) {
        "package" -> pm(sub)
        "settings" -> settings(sub)
        "appops" -> if (sub == "get" || sub == "query-op") READ else PERMISSIONS
        null -> READ // 不带参数只列出服务
        // 别的服务能做的事查不过来：只有明显是读的子命令标只读，其余按控制系统服务算
        else -> if (sub == null || READ_PREFIXES.any { sub.startsWith(it) }) READ else SERVICE
    }

    private val READ_PREFIXES = listOf("get", "list", "dump", "query", "help", "print", "is-", "has-")

    /**
     * logcat：-c / -G / -P 清日志或改缓冲区；-f / -r / -n 把日志写进文件（`-f /sdcard/x.pdf` 会覆盖任意文件）。
     * 短选项可以连写（`-df x`），按 getopt 的规则逐个字母看，遇到带参数的字母后面就是参数。
     */
    private fun logcat(args: List<String>): Assessment {
        var clear = false
        var write = false
        for (a in args) {
            when {
                a == "--clear" || a.startsWith("--buffer-size") || a.startsWith("--prune") -> clear = true
                a.startsWith("--file") || a.startsWith("--rotate-kbytes") || a.startsWith("--rotate-count") -> write = true
                a.startsWith("--") || !a.startsWith("-") -> {}
                else -> for (ch in a.drop(1)) {
                    when (ch) {
                        'c' -> clear = true
                        'G', 'P' -> { clear = true; break }
                        'f', 'r', 'n' -> { write = true; break }
                        'b', 'v', 't', 'T', 'e', 'm' -> break
                    }
                }
            }
        }
        return when {
            write -> WRITE_FILES
            clear -> CLEAR_LOGS
            else -> READ
        }
    }

    /** dumpsys 服务后面的参数里出现这些词（或以它们开头）就是在改状态，不是读。宁可多认。 */
    private val DUMPSYS_WRITE = listOf(
        "set", "reset", "unplug", "force", "unforce", "enable", "disable", "put", "clear", "delete", "remove", "add",
        "kill", "start", "stop", "step", "suspend", "whitelist", "tempwhitelist", "except-idle", "sys-whitelist",
        "trigger", "inject", "simulate", "override", "update", "reload", "restart", "apply", "grant", "revoke", "wipe",
        "write", "toggle", "freeze", "unfreeze", "allow", "deny", "block", "unblock", "mute", "unmute",
    )

    /** [args] 是服务名之后的参数。选项（`-a`、`--proto`）和包名照旧是读。 */
    private fun dumpsys(args: List<String>): Assessment {
        val write = args.any { a ->
            !a.startsWith("-") && (a.startsWith("+") || DUMPSYS_WRITE.any { a.lowercase().startsWith(it) })
        }
        return if (write) SERVICE else READ
    }

    /** screencap [-hpj] [-d id] [文件]：带文件名就是写文件（会覆盖同名的照片）。 */
    private fun screencap(args: List<String>): Assessment {
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "-d" || a == "--display-id" -> i++
                a.startsWith("-") -> {}
                else -> return WRITE_FILES
            }
            i++
        }
        return READ
    }

    /** date：`-s` 或 `MMDDhhmm` 这样的位置参数是设时间；`+格式`、`-d 字符串` 是读。 */
    private fun date(args: List<String>): Assessment {
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when {
                a == "-s" || a.startsWith("--set") -> return SERVICE
                a == "-d" || a == "-D" || a == "-r" || a == "--date" || a == "--reference" -> i++
                a.startsWith("-") || a.startsWith("+") -> {}
                else -> return SERVICE
            }
            i++
        }
        return READ
    }

    /** 全文找词：出现这些词就算高风险。 */
    private val WORDS = linkedMapOf(
        "uninstall" to UNINSTALL,
        "install" to INSTALL,
        "rm" to DELETE,
        "reboot" to REBOOT,
        "wipe" to WIPE,
        "format" to FORMAT,
        "dd" to RAW_WRITE,
        "setprop" to SETPROP,
        "settings" to SETTINGS,
        "pm" to PACKAGES,
        "svc" to SERVICE,
        "input" to INPUT,
        "appops" to PERMISSIONS,
        "force-stop" to STOP,
        "kill" to STOP,
        "killall" to STOP,
        "pkill" to STOP,
        "mkfs" to FORMAT,
    )

    private val WORD_SEPARATOR = Regex("[^A-Za-z0-9_.-]+")

    private fun scan(command: String): Assessment {
        val words = command.split(WORD_SEPARATOR).toSet()
        return WORDS.entries.firstOrNull { it.key in words || (it.key == "mkfs" && words.any { w -> w.startsWith("mkfs") }) }?.value
            ?: NORMAL
    }
}
