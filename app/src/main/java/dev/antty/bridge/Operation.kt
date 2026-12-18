package dev.antty.bridge

import dev.antty.priv.Identity

/**
 * 一次桥接调用解析后的样子：要做什么（[kind]）、要什么身份（[identity]）、在宿主上怎么执行。
 * 审批、记住、风险分级、执行都只看它，不看原始 argv（见 architecture.md 2.4）：
 * `adb shell a b` 和 `adb shell "a b"` 在设备上是同一条命令，解析出来的 Operation 也一样。
 *
 * 门面（[SuFacade]、[AdbFacade]）只产出 Operation，不知道由哪个特权来源执行。
 */
data class Operation(
    val target: String,
    val kind: Kind,
    val identity: Identity,
    /** 规范化的命令行：批准卡片上显示的、记住授权用的 key。 */
    val display: String,
    /** SU / SHELL / EXEC_OUT：交给宿主 `sh -c` 的命令。 */
    val command: String? = null,
    /** 其余种类：宿主上直接 exec 的参数（不经 shell，参数原样传）。 */
    val hostArgv: List<String> = emptyList(),
    /** 要调用方随请求交来的本地文件（antty 在环境里打开，fd 跟在 0 / 1 / 2 后面）。 */
    val file: FileUse? = null,
    /** `adb shell -n`：命令的标准输入换成 /dev/null。 */
    val noStdin: Boolean = false,
    /** 给 Agent 看的结果说明用：push 的本地文件、pull 的设备路径。 */
    val label: String? = null,
    /** push / pull 在设备上的路径（批准卡片的操作摘要用）。 */
    val remote: String? = null,
) {
    enum class Kind { SU, SHELL, EXEC_OUT, INSTALL, UNINSTALL, PUSH, PULL, LOGCAT, REBOOT }

    /** [arg] 是文件在 argv（`adb` 之后的参数）里的下标；[mode] 是 `r`（读，作为标准输入）或 `w`（写，作为标准输出）。 */
    data class FileUse(val arg: Int, val mode: String)
}

/** 门面解析的结果。 */
sealed interface Parsed {
    /** 要审批、在宿主上执行。 */
    data class Op(val op: Operation) : Parsed

    /** App 直接回答（`adb devices`、`adb version`…），不碰宿主权限，不审批。[text] 打到标准输出。 */
    data class Local(val text: String, val exit: Int = 0) : Parsed

    /** 用法错误：在发出审批请求之前就返回 64。[message] 是给人和 Agent 看的英文。 */
    data class Usage(val code: String, val message: String) : Parsed
}

object Facades {
    fun parse(target: String, argv: List<String>, device: AdbFacade.Device = AdbFacade.Device()): Parsed = when (target) {
        "su" -> SuFacade.parse(argv)
        "adb" -> AdbFacade.parse(argv, device)
        else -> Parsed.Usage("unknown_target", "unknown bridge: $target")
    }

    /** 把命令拼回一行，每个参数按 shell 规则加引号：`["a b"]` 和 `["a", "b"]` 不会拼成同一行。 */
    fun commandLine(words: List<String>): String = words.joinToString(" ") { HostExecutor.shellQuote(it) }
}

/** `su`：只支持 `su -c '命令'` 和 `su 命令 参数…` 两种写法，都以 root 跑 `sh -c`。 */
object SuFacade {
    fun parse(argv: List<String>): Parsed {
        when {
            // 交互式 root shell：桥接不提供，环境里也不应该出现真 root 的长驻 shell
            argv.isEmpty() -> return Parsed.Usage("su_interactive", "Interactive su is not supported. Use su -c 'command' or antty su <command>.")
            // 真 su 的 -c 只吃一个参数。多出来的参数如果拼进命令，`su -c ls '; reboot'` 就会变成 `ls ; reboot`
            argv[0] == "-c" && argv.size != 2 -> return Parsed.Usage("su_args", "su -c takes exactly one argument: quote the whole command, for example su -c 'id; whoami'.")
            argv[0] != "-c" && argv[0].startsWith("-") -> return Parsed.Usage("su_option", "Only two forms are supported: su -c 'command' or su command args... (options such as ${argv[0]} are not supported).")
        }
        // -c 的参数原样交给宿主 shell；其他写法每个参数加引号，执行的就是批准卡片上显示的那条命令
        val command = if (argv[0] == "-c") argv[1] else Facades.commandLine(argv)
        return Parsed.Op(
            Operation(
                target = "su", kind = Operation.Kind.SU, identity = Identity.ROOT,
                display = Facades.commandLine(listOf("su") + argv), command = command,
            ),
        )
    }
}

/**
 * `adb` 门面（architecture.md 2.6）。环境里没有真 adb，常用子命令翻成宿主上的操作，以 shell 身份（uid 2000）执行。
 * 只有一台设备（就是这台手机），序列号叫 [SERIAL]。支持不了的子命令返回 64 并写明原因。
 *
 * 带本地文件的子命令（install、push、pull）由 antty 在环境里打开文件，这里只核对它交来的是哪个参数；
 * antty.c 里跳过全局选项、找本地文件参数的规则要和这里一致（[GLOBAL_WITH_VALUE]）。
 */
object AdbFacade {
    const val SERIAL = "antty"

    /** `adb devices -l` 里显示的型号信息。 */
    data class Device(val product: String = "unknown", val model: String = "unknown", val device: String = "unknown")

    /** 带一个值的全局选项（antty.c 跳过它们时也是这几个）。 */
    val GLOBAL_WITH_VALUE = setOf("-s", "-t", "-H", "-P", "-L")

    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
    private val INSTALL_OPTIONS = setOf("-r", "-d", "-t", "-g")
    private const val PM = "/system/bin/pm"

    /** push 的宿主脚本：目标是目录时和真 adb 一样放到目录里、用本地文件名。标准输入是本地文件。 */
    const val PUSH_SCRIPT = "d=\$1; if [ -d \"\$d\" ]; then d=\"\${d%/}/\$2\"; fi; exec cat > \"\$d\""

    private val UNSUPPORTED = mapOf(
        "root" to "the environment never gets a root adbd; use su -c '...' for root commands (each one needs approval)",
        "unroot" to "the environment never gets a root adbd",
        "remount" to "remounting system partitions is not supported",
        "disable-verity" to "changing verified boot is not supported",
        "enable-verity" to "changing verified boot is not supported",
        "sideload" to "sideloading is not supported",
        "tcpip" to "there is no adb daemon connection to reconfigure; commands run on this device directly",
        "usb" to "there is no adb daemon connection to reconfigure; commands run on this device directly",
        "connect" to "only this device is reachable; there is no adb server to connect to other devices",
        "disconnect" to "only this device is reachable; there is no adb server connection",
        "pair" to "pairing is not needed: commands run on this device directly",
        "forward" to "not needed: the environment shares the phone's network, so localhost is the phone itself",
        "reverse" to "not needed: the environment shares the phone's network, so localhost is the phone itself",
        "install-multiple" to "split APKs are not supported yet; install a single APK",
        "install-multi-package" to "multi-package installs are not supported yet; install one APK at a time",
        "sync" to "sync is not supported; use adb push for single files",
        "backup" to "backup is not supported",
        "restore" to "restore is not supported",
        "bugreport" to "bugreport is not supported yet; use adb shell bugreportz or adb logcat -d",
        "jdwp" to "jdwp is not supported",
        "emu" to "there is no emulator",
        "start-server" to "there is no adb server: commands go through antty's bridge",
        "kill-server" to "there is no adb server: commands go through antty's bridge",
        "reconnect" to "there is no adb server: commands go through antty's bridge",
        "keygen" to "there is no adb server: commands go through antty's bridge",
        "mdns" to "there is no adb server: commands go through antty's bridge",
        "attach" to "there is no adb server: commands go through antty's bridge",
        "detach" to "there is no adb server: commands go through antty's bridge",
        "ppp" to "ppp is not supported",
    )

    val HELP = """
        |antty adb: a facade for the common adb commands. Commands run on this device as the shell user (uid 2000) after the user approves them.
        |  adb devices [-l] | get-state | get-serialno | version     answered by antty, no approval
        |  adb shell [-n] [-T] [-x] <command...>                   run a shell command (no interactive shell yet)
        |  adb exec-out <command...>                               same, for binary output (screencap -p > s.png)
        |  adb install [-r] [-d] [-t] [-g] <file.apk>              high risk: asked every time
        |  adb uninstall [-k] <package>                            high risk: asked every time
        |  adb push <local file> <device path>                     single files only
        |  adb pull <device file> [local path]                     single files only; the local file appears only on success
        |  adb logcat [options...]                                 streams; Ctrl-C stops it
        |  adb reboot [bootloader|recovery]                        high risk
        |Global options: -s $SERIAL, -d. Anything else exits with 64 and says why.
        |""".trimMargin()

    private fun usage(code: String, message: String) = Parsed.Usage(code, message)

    fun parse(argv: List<String>, device: Device = Device()): Parsed {
        // 全局选项
        var i = 0
        while (i < argv.size && argv[i].startsWith("-")) {
            when (val a = argv[i]) {
                "-s" -> {
                    val serial = argv.getOrNull(i + 1) ?: return usage("adb_option", "adb -s needs a serial number.")
                    if (serial != SERIAL) return usage("adb_other_device", "Only this device is reachable; its serial is $SERIAL (adb -s $SERIAL), not $serial.")
                    i += 2
                }
                "-d" -> i++
                "-e" -> return usage("adb_other_device", "There is no emulator; only this device ($SERIAL) is reachable.")
                "-h", "--help", "help" -> return Parsed.Local(HELP)
                else -> return usage(
                    "adb_option",
                    if (a in GLOBAL_WITH_VALUE) "adb $a is not supported: only this device is reachable, through antty's bridge."
                    else "Unknown adb option $a. Supported global options: -s $SERIAL, -d.",
                )
            }
        }
        val sub = argv.getOrNull(i) ?: return usage("adb_no_command", "adb needs a command.\n$HELP")
        val rest = argv.subList(i + 1, argv.size)
        val base = i + 1 // rest[0] 在 argv 里的下标
        return when (sub) {
            "devices" -> when {
                rest.isEmpty() -> Parsed.Local("List of devices attached\n$SERIAL\tdevice\n\n")
                rest == listOf("-l") -> Parsed.Local(
                    "List of devices attached\n$SERIAL\tdevice product:${device.product} model:${device.model.replace(' ', '_')} device:${device.device} transport_id:1\n\n",
                )
                else -> usage("adb_args", "adb devices takes only -l.")
            }
            "get-state" -> if (rest.isEmpty()) Parsed.Local("device\n") else usage("adb_args", "adb get-state takes no arguments.")
            "get-serialno" -> if (rest.isEmpty()) Parsed.Local("$SERIAL\n") else usage("adb_args", "adb get-serialno takes no arguments.")
            "version" -> Parsed.Local("Android Debug Bridge version 1.0.41\nantty adb facade: commands run on this device through antty's bridge (not a real adb)\n")
            "wait-for-device", "wait-for-any-device", "wait-for-usb-device", "wait-for-any" -> Parsed.Local("")
            "shell" -> shell(rest)
            "exec-out" -> command(Operation.Kind.EXEC_OUT, "exec-out", rest, noStdin = false)
            "install" -> install(rest, base)
            "uninstall" -> uninstall(rest)
            "push" -> push(rest, base)
            "pull" -> pull(rest, base)
            "logcat" -> Parsed.Op(
                Operation(
                    target = "adb", kind = Operation.Kind.LOGCAT, identity = Identity.SHELL,
                    display = Facades.commandLine(listOf("adb", "logcat") + rest),
                    hostArgv = listOf("/system/bin/logcat") + rest,
                ),
            )
            "reboot" -> when (rest.singleOrNull() ?: if (rest.isEmpty()) "" else null) {
                "" -> reboot(null)
                "bootloader", "recovery", "fastboot" -> reboot(rest[0])
                else -> usage("adb_args", "adb reboot takes nothing, bootloader or recovery.")
            }
            in UNSUPPORTED -> usage("adb_unsupported", "adb $sub is not supported: ${UNSUPPORTED[sub]}.")
            else -> usage("adb_unknown_command", "Unknown adb command: $sub.\n$HELP")
        }
    }

    private fun shell(rest: List<String>): Parsed {
        var j = 0
        var noStdin = false
        while (j < rest.size && rest[j].startsWith("-")) {
            when (rest[j]) {
                "-T", "-x" -> j++
                "-n" -> { noStdin = true; j++ }
                "-t", "-tt" -> return usage("adb_shell_pty", "adb shell -t is not supported yet: there is no PTY on the host side. Run a non-interactive command.")
                "--" -> { j++; break }
                else -> break // 真 adb 也把认不出的选项当成命令的开头（adb shell -la 不常见，按命令处理）
            }
        }
        return command(Operation.Kind.SHELL, "shell", rest.subList(j, rest.size), noStdin)
    }

    /** shell / exec-out：和真 adb 一样把参数用空格拼成一条，在宿主的 `sh -c` 里跑。 */
    private fun command(kind: Operation.Kind, name: String, words: List<String>, noStdin: Boolean): Parsed {
        val command = words.joinToString(" ")
        if (command.isBlank()) {
            return usage(
                "adb_shell_interactive",
                "Interactive adb $name is not supported yet. Pass the command, for example adb $name getprop ro.product.model.",
            )
        }
        return Parsed.Op(
            Operation(
                target = "adb", kind = kind, identity = Identity.SHELL,
                display = "adb $name $command", command = command, noStdin = noStdin,
            ),
        )
    }

    private fun install(rest: List<String>, base: Int): Parsed {
        val options = rest.filter { it.startsWith("-") }
        val files = rest.withIndex().filter { !it.value.startsWith("-") }
        options.firstOrNull { it !in INSTALL_OPTIONS }?.let {
            return usage("adb_install_option", "adb install option $it is not supported. Supported: -r -d -t -g.")
        }
        val apk = files.singleOrNull()
            ?: return usage("adb_install_args", "adb install takes exactly one APK file (split APKs are not supported yet).")
        return Parsed.Op(
            Operation(
                target = "adb", kind = Operation.Kind.INSTALL, identity = Identity.SHELL,
                display = Facades.commandLine(listOf("adb", "install") + rest),
                // -S <大小> 由执行时按交来的文件补上：pm 从标准输入读 APK
                hostArgv = listOf(PM, "install") + options.distinct(),
                file = Operation.FileUse(base + apk.index, "r"),
                label = apk.value,
            ),
        )
    }

    private fun uninstall(rest: List<String>): Parsed {
        val keep = rest.firstOrNull() == "-k"
        val args = if (keep) rest.drop(1) else rest
        val pkg = args.singleOrNull()
        if (pkg == null || !PACKAGE.matches(pkg)) return usage("adb_uninstall_args", "adb uninstall takes one package name (and optionally -k first).")
        return Parsed.Op(
            Operation(
                target = "adb", kind = Operation.Kind.UNINSTALL, identity = Identity.SHELL,
                display = Facades.commandLine(listOf("adb", "uninstall") + rest),
                hostArgv = listOf(PM, "uninstall") + (if (keep) listOf("-k") else emptyList()) + pkg,
            ),
        )
    }

    private fun push(rest: List<String>, base: Int): Parsed {
        if (rest.size != 2 || rest.any { it.startsWith("-") }) {
            return usage("adb_push_args", "adb push takes one local file and one device path (no options, no directories yet; for a directory use tar c dir | adb shell tar x -C /sdcard).")
        }
        val (local, remote) = rest
        return Parsed.Op(
            Operation(
                target = "adb", kind = Operation.Kind.PUSH, identity = Identity.SHELL,
                display = Facades.commandLine(listOf("adb", "push") + rest),
                hostArgv = listOf("/system/bin/sh", "-c", PUSH_SCRIPT, "sh", remote, local.trimEnd('/').substringAfterLast('/')),
                file = Operation.FileUse(base, "r"),
                label = local,
                remote = remote,
            ),
        )
    }

    private fun pull(rest: List<String>, base: Int): Parsed {
        if (rest.size !in 1..2 || rest.any { it.startsWith("-") }) {
            return usage("adb_pull_args", "adb pull takes one device file and optionally a local path (no options, no directories yet; for a directory use adb exec-out tar c -C /sdcard dir | tar x).")
        }
        val remote = rest[0]
        return Parsed.Op(
            Operation(
                target = "adb", kind = Operation.Kind.PULL, identity = Identity.SHELL,
                display = Facades.commandLine(listOf("adb", "pull") + rest),
                hostArgv = listOf("/system/bin/cat", "--", remote),
                // antty 在本地路径旁边建临时文件交过来（只写），成功后才改名；没给本地路径时就是当前目录
                file = Operation.FileUse(if (rest.size == 2) base + 1 else base, "w"),
                label = remote,
                remote = remote,
            ),
        )
    }

    private fun reboot(reason: String?) = Parsed.Op(
        Operation(
            target = "adb", kind = Operation.Kind.REBOOT, identity = Identity.SHELL,
            display = "adb reboot" + (reason?.let { " $it" } ?: ""),
            hostArgv = listOf("/system/bin/svc", "power", "reboot") + listOfNotNull(reason),
        ),
    )
}
