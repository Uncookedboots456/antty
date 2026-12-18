package dev.antty.sandbox

import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs

/**
 * 拼出交互式会话的 proot 命令行和环境变量。参数组合参考 Mika（Apache-2.0）的 ProcRunner。
 *
 * 环境是 Debian 13（trixie，glibc），见 RootfsInstaller。
 * 第一版只有 proot 模式：`-0` 让环境里看起来是 root，好让 apt / dpkg 能装包。这是假的 root，
 * 进程实际仍是 App 的 uid，拿不到任何真权限，所以不违反「环境里没有真 root」的原则。
 * 以后加 chroot 加速时（需要真 Root），进入后必须立刻降成普通用户，见 CLAUDE.md 的「安全底线」。
 */
object ProotCommand {
    /** /.antty/bin 在最前：su、adb 先找到转给桥接的小脚本（见 [AnttyOverlay]）。 */
    const val HOME = "/root"
    /** 用户自己装的命令（Claude Code、agy 的官方安装器都装到这里）；Debian 的 skel .profile 也把它放在系统目录前面。 */
    const val USER_BIN = "$HOME/.local/bin"
    const val PATH = "${AnttyOverlay.GUEST_BIN}:$USER_BIN:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    /**
     * 登录 shell 前先把 umask 设成 022：App 进程的 umask 是 0077，会一路继承下去，下载、npm 装的文件都成了 0600 / 0700。
     * 放在启动这一步而不是 profile 里：zsh、fish 不读 /etc/profile，Agent 起的子进程也都继承这里的值。
     */
    const val UMASK = "022"
    /** 环境里看到的设置目录，和 SettingsStore.ENV_CONFIG_DIR 一致。 */
    const val CONFIG_DIR = "$HOME/.config/antty"

    /** 环境里能看到的 /dev。不绑整个 /dev：binder 和 /dev/socket 能绕过限制把数据带出去。 */
    private val DEVICE_BINDS = listOf(
        "/dev/null", "/dev/zero", "/dev/random", "/dev/urandom",
        "/dev/tty", "/dev/ptmx", "/dev/pts",
    )

    /** glibc 和 Python 的 multiprocessing 要用 /dev/shm（shm_open、sem_open）：给环境一个自己的目录绑过去，见 [EnvDirs.shm]。 */
    fun shmDir(env: EnvDirs): File = env.shm

    internal fun isDir(env: EnvDirs, path: String): Boolean =
        runCatching { Files.isDirectory(RootPath.resolve(env.rootfs.toPath(), path)) }.getOrDefault(false)

    /** 老版本写进 rootfs 的小脚本还在（内容是转给 /usr/local/bin/antty）。 */
    internal fun hasLegacyShims(env: EnvDirs): Boolean = runCatching {
        val f = RootPath.resolve(env.rootfs.toPath(), "/usr/local/bin/su", followLast = false)
        Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(f) < 4096 &&
            "/usr/local/bin/antty" in String(Files.readAllBytes(f))
    }.getOrDefault(false)

    /**
     * 登录 shell：清单里记的（/etc/passwd 里 root 的 shell）还在就用它，否则有 bash 用 bash，都没有（被删了，或发行版不带）退回 /bin/sh。
     */
    fun loginShell(env: EnvDirs): String {
        val rootfs = env.rootfs.toPath()
        EnvManifest.read(env.manifest)?.shell?.takeIf { it.startsWith("/") && EnvManifest.isFile(rootfs, it) }?.let { return it }
        return if (EnvManifest.isFile(rootfs, "/bin/bash")) "/bin/bash" else "/bin/sh"
    }

    /**
     * Termux 的 TerminalSession 会直接 execvp(shellPath, args)，所以 args[0] 是进程名。
     * [shell] 是环境里的路径，比如 /bin/bash。
     */
    fun args(
        dirs: SandboxDirs,
        env: EnvDirs,
        shell: String = loginShell(env),
        exists: (String) -> Boolean = { File(it).exists() },
    ): Array<String> =
        buildList {
            fun bind(host: String, guest: String) = addAll(listOf("-b", "$host:$guest"))
            add("proot")
            addAll(listOf("--kill-on-exit", "--link2symlink", "-0", "-r", env.rootfs.path))
            // 环境的 /dev 是 /.antty 里的 dev 目录（fd、stdin… 的链接和挂载点，见 AnttyOverlay），设备节点再一个个绑上去
            bind(File(env.overlay, "dev").path, "/dev")
            DEVICE_BINDS.filter(exists).forEach { addAll(listOf("-b", it)) }
            addAll(listOf("-b", "/proc", "-b", "/sys"))
            bind(shmDir(env).path, "/dev/shm")
            // antty 放进环境的东西都在 /.antty（见 AnttyOverlay），rootfs 一个文件都不写
            val o = env.overlay
            bind(o.path, AnttyOverlay.GUEST_DIR)
            // antty 命令从 nativeLibraryDir 绑进来：数据目录里的副本不能执行
            bind(dirs.anttyCli.path, AnttyOverlay.GUEST_ANTTY)
            // 老版本在 rootfs 里写过转给 /usr/local/bin/antty 的小脚本（/usr/bin/su 等），那里也绑一份，老脚本照样能用
            if (hasLegacyShims(env)) bind(dirs.anttyCli.path, "/usr/local/bin/antty")
            for ((guest, file) in AnttyOverlay.ETC_BINDS) bind(File(o, file).path, guest)
            if (isDir(env, "/etc/apt")) bind(File(o, AnttyOverlay.APT_FILE).path, AnttyOverlay.APT_GUEST)
            bind(File(o, "AGENTS.md").path, "$HOME/AGENTS.md")
            // 普通设置（外观、终端、键盘）绑进来，人可以在终端里改；审批相关的设置在 App 私有目录，不绑
            addAll(listOf("-b", "${dirs.config.path}:$CONFIG_DIR"))
            addAll(listOf("-w", HOME))
            // sh 设好 umask 后 exec 成登录 shell（进程还是同一个）；$0 是 [shell]
            addAll(listOf("/bin/sh", "-c", "umask $UMASK; exec \"\$0\" -l", shell))
        }.toTypedArray()

    /**
     * termux 的子进程会先 clearenv() 再逐个 putenv，所以这里给出的就是完整环境。
     * [trueColor] 对应设置里的「真彩色」（terminal.trueColor）：关掉时不设 COLORTERM，程序会退回 256 色。
     * [shell] 写进 SHELL：没有 login 程序替我们设，Agent（Claude Code 等）靠它找 shell。
     * [userLang] 写进 ANTTY_USER_LANG（en / zh-Hans / zh-Hant）：告诉 Agent 用户用什么语言，antty 自己的输出固定英文。
     * 环境的 id 写进 ANTTY_ENV。
     */
    fun env(
        dirs: SandboxDirs,
        envDirs: EnvDirs,
        bridgeName: String,
        token: String,
        sessionId: String,
        trueColor: Boolean = true,
        shell: String = loginShell(envDirs),
        userLang: String = "en",
    ): Array<String> =
        linkedMapOf(
            "PROOT_LOADER" to dirs.prootLoader.path,
            "PROOT_TMP_DIR" to dirs.tmp.path,
            "HOME" to HOME,
            "USER" to "root",
            "LOGNAME" to "root",
            "SHELL" to shell,
            "PATH" to PATH,
            "LANG" to "C.UTF-8",
            "TMPDIR" to "/tmp",
            "TERM" to "xterm-256color",
            "COLORTERM" to "truecolor".takeIf { trueColor },
            // 环境里的 glibc 读不到 Android 的系统时区，每次开会话都传进去。地区名由 Debian 自带的 tzdata 解析
            // （slim 镜像里也有 /usr/share/zoneinfo）；用户卸掉 tzdata 的话只有固定偏移还能用。
            "TZ" to timezone(),
            "ANTTY_BRIDGE" to bridgeName,
            "ANTTY_TOKEN" to token,
            "ANTTY_SESSION" to sessionId,
            "ANTTY_ENV" to envDirs.id,
            "ANTTY_USER_LANG" to userLang,
        ).mapNotNull { (k, v) -> v?.let { "$k=$it" } }.toTypedArray()

    /**
     * 手机时区写成 TZ。地区名原样给（由 tzdata 解析）；固定偏移在 POSIX TZ 里符号相反，需要转换。
     * 逻辑来自 Mika 的 ProcRunner.timezone。
     */
    internal fun timezone(zone: () -> ZoneId = ZoneId::systemDefault): String {
        val z = runCatching(zone).getOrNull() ?: return "UTC"
        val fixed = z as? ZoneOffset
            ?: z.id.takeIf { it.startsWith("GMT") || it.startsWith("UT") }?.let { z.normalized() as? ZoneOffset }
        val s = fixed?.totalSeconds ?: return z.id
        if (s == 0) return "UTC"
        if (s % 3600 == 0 && s / 3600 in -12..14) return "Etc/GMT" + (if (s > 0) "-" else "+") + abs(s / 3600)
        val a = abs(s)
        val hm = String.format(Locale.ROOT, "%02d%02d", a / 3600, a / 60 % 60)
        val posix = String.format(Locale.ROOT, "%02d:%02d", a / 3600, a / 60 % 60)
        return if (s > 0) "<+$hm>-$posix" else "<-$hm>$posix"
    }
}
