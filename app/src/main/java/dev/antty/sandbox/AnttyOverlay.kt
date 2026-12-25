package dev.antty.sandbox

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 环境里的 `/.antty`：antty 放进环境的东西都在这个宿主目录里生成，再由 proot 绑进去，rootfs 一个文件都不写
 * （架构方案 1.3）。这样任何发行版不用改就能跑，App 升级、改文案、换语言只要重写这里，不用动环境。
 *
 * ```
 * <dir>/                    → /.antty
 *   bin/su  bin/adb           转给 antty 的小脚本（PATH 里 /.antty/bin 排在最前）
 *   bin/antty                 空的占位文件：真正的 antty 从 nativeLibraryDir 绑到这里（数据目录里的文件不能执行）
 *   etc/profile.sh            → /etc/profile.d/antty.sh（和老版本写进 rootfs 的同名，老环境里会被盖住）
 *   etc/resolv.conf  hosts  hostname → /etc/ 下同名文件
 *   etc/apt.conf              → /etc/apt/apt.conf.d/99antty-proot（只有 apt 系）
 *   AGENTS.md                 → 同时绑到 ~/AGENTS.md
 *   dev/                      → /dev：fd、stdin… 的符号链接和设备节点的挂载点
 * ```
 *
 * 这个目录绑进了环境，环境里的进程（和 App 同一个 uid）改得动它，「只读」只是约定：改了只影响环境自己，
 * 每次开会话都会重写。写的时候路径在目录里像 chroot 一样解析、最后一段不跟随链接（[RootPath]），
 * 环境把这里的文件或子目录换成链接也不会让 App 写到别处。
 *
 * 只用 java.nio，可以在 JVM 上做单元测试。
 */
class AnttyOverlay(val dir: File) {

    /** 一次要写进 `/.antty` 的内容。 */
    data class Content(
        /** `~/AGENTS.md` 的全文（[dev.antty.session.EnvDoc.render]）。 */
        val agentsMd: String,
        /** DNS 服务器，按顺序写进 resolv.conf；空的话用 [FALLBACK_DNS]。 */
        val dns: List<String> = emptyList(),
        /** 环境的包管理器（[Distros]，不认识的是 null）：决定找不到命令时的提示。 */
        val packageManager: Distros.PackageManager? = null,
        /** 圣诞期间：开会话时先画一个 [Reindeer] */
        val holiday: Boolean = false,
    )

    fun write(c: Content) {
        val root = dir.toPath()
        Files.createDirectories(root)
        for ((name, bridge) in SHIMS) write(root, "bin/$name", shim(bridge), EXEC)
        // antty 本体的绑定目标先放一个空文件，绑定落在已存在的文件上
        if (!Files.isRegularFile(RootPath.resolve(root, "bin/antty", followLast = false), NOFOLLOW_LINKS)) {
            write(root, "bin/antty", "", EXEC)
        }
        write(root, "etc/profile.sh", profile(c.packageManager, c.holiday))
        write(root, RESOLV_FILE, resolvConf(c.dns))
        write(root, "etc/hosts", HOSTS)
        write(root, "etc/hostname", "$HOSTNAME\n")
        write(root, "etc/apt.conf", APT_CONF)
        write(root, "AGENTS.md", c.agentsMd)
        writeDev(root)
    }

    /**
     * 绑到环境 /dev 的目录：fd、stdin 这几个是符号链接（由环境里的进程自己解析 /proc/self，每个进程看到自己的），
     * 设备节点和 pts、shm 只放挂载点，真东西由 [ProotCommand] 一个个绑上来。
     * 不能把 /proc/self/fd 直接当绑定源：proot 启动时就把它解析成了自己的 fd。
     */
    private fun writeDev(root: Path) {
        for ((name, target) in DEV_LINKS) {
            val link = RootPath.resolve(root, "dev/$name", followLast = false, create = true)
            if (Files.isSymbolicLink(link) && Files.readSymbolicLink(link).toString() == target) continue
            RootPath.deleteTree(link)
            Files.createSymbolicLink(link, java.nio.file.Paths.get(target))
        }
        for (name in DEV_DIRS) {
            val d = RootPath.resolve(root, "dev/$name", followLast = false, create = true)
            if (!Files.isDirectory(d, NOFOLLOW_LINKS)) { RootPath.deleteTree(d); Files.createDirectory(d) }
        }
        for (name in DEV_FILES) {
            val f = RootPath.resolve(root, "dev/$name", followLast = false, create = true)
            if (!Files.isRegularFile(f, NOFOLLOW_LINKS)) { RootPath.deleteTree(f); Files.createFile(f) }
        }
    }

    /** 只重写 AGENTS.md（授权、语言变化时）。目录还没生成过时什么也不做，开会话时会整套写。 */
    fun writeAgentsMd(text: String) {
        val root = dir.toPath()
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return
        write(root, "AGENTS.md", text)
    }

    fun file(path: String): File = File(dir, path)

    /**
     * 先写到同目录的临时文件再改名换上去：环境里的进程随时可能在读（比如正在 cat AGENTS.md），不让它读到写了一半的文件。
     * 父目录在 [root] 里解析；改名替换的是最后一段本身，它是链接也只换掉链接。
     */
    private fun write(root: Path, path: String, text: String, mode: Int = 0x1A4 /* 0644 */) {
        val target = RootPath.resolve(root, path, followLast = false, create = true)
        if (target == root) throw IOException("unsafe overlay path: $path")
        if (Files.isDirectory(target, NOFOLLOW_LINKS)) RootPath.deleteTree(target)
        val tmp = target.resolveSibling(".${target.fileName}.tmp")
        RootPath.deleteTree(tmp)
        Files.write(tmp, text.toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS)
        RootPath.chmod(tmp, mode)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        /**
         * 绑定目标里必须在目录列表里看得见的几个：proot 绑到不存在的路径时能打开、但列目录看不到，
         * 而 /etc/profile 是通配 profile.d 下的 .sh 找脚本的，apt 也是列 apt.conf.d。
         * 这里只在根文件系统里放**空的挂载点**（和 ~/.config/antty 先建好目录是一个道理），内容全部来自绑定；
         * 已经存在（老环境里是旧版写的文件）就不动。路径在根里解析、最后一段不跟随链接。
         */
        fun ensureMountPoints(rootfs: Path, apt: Boolean) {
            val files = buildList {
                add("/etc/profile.d/antty.sh")
                if (apt) add(APT_GUEST)
                add("/root/AGENTS.md")
            }
            for (path in files) {
                val parent = RootPath.resolve(rootfs, path.substringBeforeLast('/'))
                if (!Files.isDirectory(parent)) continue
                val target = RootPath.resolve(rootfs, path, followLast = false)
                if (Files.exists(target, NOFOLLOW_LINKS)) continue
                Files.createFile(target)
            }
        }


        /** 环境里看到的位置。 */
        const val GUEST_DIR = "/.antty"
        const val GUEST_BIN = "$GUEST_DIR/bin"
        const val GUEST_ANTTY = "$GUEST_BIN/antty"

        /** 环境里的主机名（/etc/hostname、/etc/hosts）。 */
        const val HOSTNAME = "antty"

        /** 拿不到系统的 DNS 时用的公共 DNS。 */
        val FALLBACK_DNS = listOf("1.1.1.1", "8.8.8.8")

        /** 环境 /dev 里的符号链接。 */
        val DEV_LINKS = linkedMapOf(
            "fd" to "/proc/self/fd",
            "stdin" to "/proc/self/fd/0",
            "stdout" to "/proc/self/fd/1",
            "stderr" to "/proc/self/fd/2",
        )
        /** 环境 /dev 里绑定目标的挂载点（目录 / 文件）。 */
        val DEV_DIRS = listOf("pts", "shm")
        val DEV_FILES = listOf("null", "zero", "random", "urandom", "tty", "ptmx")

        /** 小脚本名 → 桥接名。 */
        val SHIMS = linkedMapOf("su" to "su", "adb" to "adb")

        private const val EXEC = 0x1ED // 0755

        /**
         * 环境里的路径 → `/.antty` 里的文件（相对路径）。apt 那一项只在环境有 /etc/apt 时绑。
         * profile 用老版本写进 rootfs 的同一个名字（antty.sh），老环境里那份旧的（中文提示）就被盖住了。
         */
        val ETC_BINDS = linkedMapOf(
            "/etc/profile.d/antty.sh" to "etc/profile.sh",
            "/etc/resolv.conf" to RESOLV_FILE,
            "/etc/hosts" to "etc/hosts",
            "/etc/hostname" to "etc/hostname",
        )
        const val RESOLV_FILE = "etc/resolv.conf"
        const val APT_GUEST = "/etc/apt/apt.conf.d/99antty-proot"
        const val APT_FILE = "etc/apt.conf"

        /**
         * 审批放在桥接入口，不在命令字符串上做匹配：su 和 adb 都是转给 antty 的小脚本，
         * 无论是手敲、写进脚本还是 Agent 用 sh -c 调用，都走到同一个桥接（画布 06 屏）。
         * 发行版自己的 /usr/bin/su 不再用 dpkg 转移让位：它在 proot 里只能切换环境里的假用户，碰不到宿主（安全靠桥接）。
         */
        fun shim(bridge: String) = "#!/bin/sh\nexec $GUEST_ANTTY $bridge \"\$@\"\n"

        fun resolvConf(dns: List<String>): String {
            // 链路本地的 IPv6（fe80::）离不开网卡后缀，环境里用不上，丢掉
            val servers = dns.map { it.trim().substringBefore('%') }
                .filter { isIpLiteral(it) && !it.lowercase().startsWith("fe80:") }
                .distinct().ifEmpty { FALLBACK_DNS }
            return servers.joinToString("") { "nameserver $it\n" }
        }

        /** 只收 IPv4 / IPv6 字面量。 */
        private fun isIpLiteral(s: String): Boolean =
            s.isNotEmpty() && s.length <= 45 && (s.all { it.isDigit() || it == '.' } || (':' in s && s.all { it.isLetterOrDigit() || it == ':' || it == '.' }))

        /** 包名放进 case 分支：有空格时加双引号（包名只含字母、数字和 .+-，不需要转义）。 */
        private fun shellWord(s: String): String {
            require(s.all { it.isLetterOrDigit() || it in ".+-_ " }) { "bad package name: $s" }
            return if (' ' in s) "\"$s\"" else s
        }

        const val HOSTS = "127.0.0.1 localhost $HOSTNAME\n::1 localhost ip6-localhost ip6-loopback\n"

        /**
         * apt 在 proot 里：环境里的 root 是 proot 的假 root（进程仍是 App 的 uid），apt 下载时降权成 _apt
         * 没有任何隔离作用，反而要靠 proot 模拟 setgroups / setresuid 再切回来的语义，容易出错，所以直接以（假）root 下载。
         */
        const val APT_CONF = "// antty: the root under proot is fake, so dropping apt to _apt is pointless; downloads run as the fake root\n" +
            "APT::Sandbox::User \"root\";\n"

        /**
         * 登录 shell 读的 profile 片段（/etc/profile.d/antty.sh）。
         * Debian 的 /etc/profile 会把 PATH 重设成标准值，profile.d 在它之后读，所以这里把 /.antty/bin 补回最前面，
         * 后面跟着 ~/.local/bin（Claude Code、agy 的官方安装器装在那里，root 的 .profile 不加它）。
         * PS1 不 export：/bin/sh 可能是 dash，认不得 \w。
         * 找不到命令时的提示按包管理器 [pm] 的数据生成（安装命令、命令名 → 包名），不认识的包管理器不给提示。
         */
        fun profile(pm: Distros.PackageManager?, holiday: Boolean = false): String {
            val hint = pm?.install
            val d = '$'
            val lines = mutableListOf(
                "# antty (generated by the app, bound from $GUEST_DIR; edits are lost on the next session): PATH, prompt and hints for login shells.",
                "case \":${d}PATH:\" in *\":${d}HOME/.local/bin:\"*) ;; *) PATH=\"${d}HOME/.local/bin:${d}PATH\" ;; esac",
                "case \":${d}PATH:\" in *\":$GUEST_BIN:\"*) ;; *) PATH=\"$GUEST_BIN:${d}PATH\" ;; esac",
                "export PATH",
                "if [ -n \"${d}{BASH_VERSION-}\" ]; then",
                "  PS1='\\w \\$ '",
            )
            lines += HISTORY
            if (hint != null) lines += listOf(
                "  # Minimal images lack common tools. On a missing command, suggest installing it; a command-not-found package takes over if installed.",
                "  if ! declare -F command_not_found_handle >/dev/null; then",
                "    command_not_found_handle() {",
                "      local pkg",
                "      case \"${d}1\" in",
            ) + pm!!.packages.entries.groupBy({ it.value }, { it.key }).map { (pkg, cmds) ->
                "        ${cmds.joinToString("|")}) pkg=${shellWord(pkg)} ;;"
            } + listOf(
                "        *) pkg=\"${d}1\" ;;",
                "      esac",
                "      printf 'bash: %s: command not found. Try: $hint %s\\n' \"${d}1\" \"${d}pkg\" >&2",
                "      return 127",
                "    }",
                "  fi",
            )
            val oldHome = RootfsInstaller.oldHomeName("alpine")
            lines += listOf(
                "else",
                "  PS1='$ '",
                "  export HISTFILESIZE=$HISTORY_LINES", // busybox 的 ash 每条命令都会存，只要放宽上限
                "fi",
                "# Hints only for interactive shells: agents often run bash -lc 'command' (a non-interactive login shell), and the hints would mix into the command output",
                "case \"${d}-\" in *i*)",
                "  if [ -z \"${d}{ANTTY_QUIET-}\" ]; then",
            )
            if (holiday) lines += "    printf '${Reindeer.lines().joinToString("\\n", postfix = "\\n")}'"
            lines += listOf(
                "    [ -f \"${d}HOME/AGENTS.md\" ] && echo \"antty: see ~/AGENTS.md for this environment; bridge commands: antty --help\"",
                "    [ -d \"${d}HOME/$oldHome\" ] && echo \"antty: the home directory from before Debian is in ~/$oldHome\"",
                "  fi",
                "esac",
                "true",
            )
            return lines.joinToString("\n", postfix = "\n")
        }

        /** 命令历史保留多少条。用户自己设得更大、不限或者 0（不记）时听用户的。 */
        const val HISTORY_LINES = 10_000

        /**
         * bash 的历史：每条命令执行完就写进 ~/.bash_history（bash 自己只在退出时写，App 被系统杀掉就全丢了），
         * 多个会话往同一个文件里追加，不互相覆盖。
         *
         * 发行版的 ~/.bashrc 常把上限设成 1000 / 2000，而 bash 一设 HISTFILESIZE 就当场把文件截短。所以读启动文件期间
         * 先把 HISTFILE 留空，到第一个提示符再定上限、读历史。这段挂在 PROMPT_COMMAND 数组靠后的一格：
         * 启动文件里写 PROMPT_COMMAND=… 只动第 0 格。bash 5.1 之前没有数组，只能直接设，不留空。
         * 上限导出给嵌套的 bash：它们默认 500 条，退出时会把文件截短。
         */
        private val HISTORY = """
            |  case "${'$'}-" in *i*)
            |    # History: saved after every command, $HISTORY_LINES entries (set HISTSIZE / HISTFILESIZE higher, or to 0, in ~/.bashrc to change it)
            |    export HISTSIZE=$HISTORY_LINES HISTFILESIZE=$HISTORY_LINES
            |    shopt -s histappend
            |    __antty_history() {
            |      if [ -n "${'$'}{__antty_history_new-}" ]; then
            |        unset __antty_history_new
            |        case "${'$'}{HISTSIZE-}" in ""|0|*[!0-9]*) ;; *) [ "${'$'}HISTSIZE" -ge $HISTORY_LINES ] || HISTSIZE=$HISTORY_LINES ;; esac
            |        # Still empty: no startup file chose another history file
            |        if [ "${'$'}{HISTFILE-unset}" = "" ]; then HISTFILE="${'$'}HOME/.bash_history"; history -r 2>/dev/null; fi
            |        case "${'$'}{HISTFILESIZE-}" in ""|0|*[!0-9]*) ;; *) [ "${'$'}HISTFILESIZE" -ge $HISTORY_LINES ] || HISTFILESIZE=$HISTORY_LINES ;; esac
            |      fi
            |      [ -z "${'$'}{HISTFILE-}" ] || history -a
            |    }
            |    __antty_history_new=1
            |    if [ "${'$'}{BASH_VERSINFO[0]}" -gt 5 ] || { [ "${'$'}{BASH_VERSINFO[0]}" -eq 5 ] && [ "${'$'}{BASH_VERSINFO[1]}" -ge 1 ]; }; then
            |      HISTFILE=
            |      PROMPT_COMMAND[9]=__antty_history
            |    else
            |      PROMPT_COMMAND="__antty_history${'$'}{PROMPT_COMMAND:+; ${'$'}PROMPT_COMMAND}"
            |    fi
            |  esac
        """.trimMargin().lines()
    }
}
