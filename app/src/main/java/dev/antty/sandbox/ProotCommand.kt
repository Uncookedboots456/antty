package dev.antty.sandbox

import java.io.File
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs

/**
 * 拼出交互式会话的 proot 命令行和环境变量。参数组合参考 Mika（Apache-2.0）的 ProcRunner。
 *
 * 第一版只有 proot 模式：`-0` 让环境里看起来是 root，好让 apk 能装包。这是假的 root，
 * 进程实际仍是 App 的 uid，拿不到任何真权限，所以不违反「环境里没有真 root」的原则。
 * 以后加 chroot 加速时（需要真 Root），进入后必须立刻降成普通用户，见 CLAUDE.md 的「安全底线」。
 */
object ProotCommand {
    const val PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    const val HOME = "/root"
    /** 环境里看到的设置目录，和 SettingsStore.ENV_CONFIG_DIR 一致。 */
    const val CONFIG_DIR = "$HOME/.config/antty"

    /** 环境里能看到的 /dev。不绑整个 /dev：binder 和 /dev/socket 能绕过限制把数据带出去。 */
    private val DEVICE_BINDS = listOf(
        "/dev/null", "/dev/zero", "/dev/random", "/dev/urandom",
        "/dev/tty", "/dev/ptmx", "/dev/pts",
    )

    /**
     * Termux 的 TerminalSession 会直接 execvp(shellPath, args)，所以 args[0] 是进程名。
     * [shell] 是环境里的路径，比如 /bin/sh。
     */
    fun args(dirs: SandboxDirs, shell: String = "/bin/sh", exists: (String) -> Boolean = { File(it).exists() }): Array<String> =
        buildList {
            add("proot")
            addAll(listOf("--kill-on-exit", "--link2symlink", "-0", "-r", dirs.rootfs.path))
            DEVICE_BINDS.filter(exists).forEach { addAll(listOf("-b", it)) }
            addAll(listOf("-b", "/proc", "-b", "/sys"))
            // antty 命令从 nativeLibraryDir 绑进来：数据目录里的副本不能执行
            addAll(listOf("-b", "${dirs.anttyCli.path}:/usr/local/bin/antty"))
            // 普通设置（外观、终端、键盘）绑进来，人可以在终端里改；审批相关的设置在 App 私有目录，不绑
            addAll(listOf("-b", "${dirs.config.path}:$CONFIG_DIR"))
            addAll(listOf("-w", HOME))
            add(shell)
            add("-l")
        }.toTypedArray()

    /** termux 的子进程会先 clearenv() 再逐个 putenv，所以这里给出的就是完整环境。 */
    fun env(dirs: SandboxDirs, bridgeName: String, token: String, sessionId: String): Array<String> =
        linkedMapOf(
            "PROOT_LOADER" to dirs.prootLoader.path,
            "PROOT_TMP_DIR" to dirs.tmp.path,
            "HOME" to HOME,
            "PATH" to PATH,
            "LANG" to "C.UTF-8",
            "TMPDIR" to "/tmp",
            "TERM" to "xterm-256color",
            "COLORTERM" to "truecolor",
            // Alpine 的 musl 不读 Android 的系统时区，每次开会话都传进去
            "TZ" to timezone(),
            "ANTTY_BRIDGE" to bridgeName,
            "ANTTY_TOKEN" to token,
            "ANTTY_SESSION" to sessionId,
        ).map { (k, v) -> "$k=$v" }.toTypedArray()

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
