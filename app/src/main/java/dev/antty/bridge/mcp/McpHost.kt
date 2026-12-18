package dev.antty.bridge.mcp

import dev.antty.bridge.AdbFacade
import dev.antty.bridge.Operation
import dev.antty.sandbox.RootPath
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * MCP 服务器要 App 提供的东西。协议和工具逻辑（[McpServer]、[McpTools]）只认这个接口，不碰 Android 的类，
 * 所以 JVM 单元测试能用假的实现跑通整条链路；App 里的实现是 [AndroidMcpHost]。
 */
interface McpHost {
    /** 会话 [sessionId] 所在环境的根文件系统（宿主路径）；会话或环境找不到时 null。 */
    fun envRoot(sessionId: String): Path?

    /** `adb devices -l` 里的型号信息（门面解析要用）。 */
    val device: AdbFacade.Device get() = AdbFacade.Device()

    /** `bridge_info` 里特权来源那一段（和 `antty info` 同一句）。 */
    fun sources(): String = "none"

    /** 用户界面语言（en / zh-Hans / zh-Hant），和 ANTTY_USER_LANG 一样。 */
    fun userLanguage(): String = "en"

    /**
     * 在宿主上执行审批过的 [op]。MCP 走的是 JSON，没有调用方的 fd：标准输出、标准错误用管道收，
     * 各留前 [ExecIo.captureLimit] 字节（其余读掉丢弃，命令不会因为管道满了卡住）。
     * 取消（MCP 的 notifications/cancelled、连接断开）时结束宿主上的命令。
     */
    suspend fun exec(op: Operation, io: ExecIo): ExecResult
}

/**
 * [stdinFile]：install / push 的本地文件（已在环境根里解析好的宿主路径），作为命令的标准输入；没有就是 /dev/null。
 * [stdoutFile]：pull 的临时文件，App 新建（已存在就失败）并作为命令的标准输出。
 * 两个路径打开时最后一段都不跟随链接；[root] 是环境根，打开后再核对 fd 的真实路径仍在根里
 * （环境里的进程可能在解析和打开之间把中间的目录换成链接）。
 */
data class ExecIo(
    val root: Path? = null,
    val stdinFile: Path? = null,
    val stdoutFile: Path? = null,
    val captureLimit: Int = McpTools.OUTPUT_LIMIT,
)

sealed interface ExecResult {
    /** [note] 是 push / pull 成功时像真 adb 那样的一行说明。 */
    data class Done(val exit: Int, val stdout: Captured, val stderr: Captured, val note: String? = null) : ExecResult
    data class Unavailable(val code: String, val message: String) : ExecResult
}

/** 收到的输出：[bytes] 是前面留下的部分，[total] 是命令一共写了多少字节。 */
class Captured(val bytes: ByteArray, val total: Long) {
    val truncated: Boolean get() = total > bytes.size

    /** 按 UTF-8 解码；截断处切开的多字节字符变成替换字符。 */
    fun text(): String = String(bytes, Charsets.UTF_8)

    companion object {
        val EMPTY = Captured(ByteArray(0), 0)
        fun of(s: String) = s.toByteArray().let { Captured(it, it.size.toLong()) }
    }
}

/**
 * 有上限的收集器：前 [limit] 字节留下，后面的只计数。读管道的线程往里写。
 */
class CaptureBuffer(private val limit: Int) {
    private val out = java.io.ByteArrayOutputStream()
    private var total = 0L

    @Synchronized
    fun write(b: ByteArray, off: Int, len: Int) {
        val keep = minOf(len.toLong(), (limit - out.size()).toLong().coerceAtLeast(0)).toInt()
        if (keep > 0) out.write(b, off, keep)
        total += len
    }

    @Synchronized
    fun result(): Captured = Captured(out.toByteArray(), total)
}

/**
 * MCP 工具里的环境路径（`local_path`、`apk_path`）：只在会话所在环境的根文件系统里解析（[RootPath]，链接在根里跟随，
 * 不会跑到宿主别处）。绑进来的目录（/proc、/sys、/dev、/.antty、~/.config/antty）不在根文件系统里，直接拒绝。
 */
object EnvPaths {
    const val HOME = "/root"

    /** 绑进环境的目录：它们在宿主上不在根文件系统里，按根解析会指到别的（空）目录。 */
    private val BOUND = listOf("/proc", "/sys", "/dev", "/.antty", "$HOME/.config/antty")

    class BadPath(val code: String, message: String) : IOException(message)

    /** `~` / `~/x` 换成主目录；必须是绝对路径；去掉 `.` 和多余的 `/`（`..` 交给 [RootPath] 在根里处理）。 */
    fun normalize(path: String): String {
        val p = when {
            path == "~" -> HOME
            path.startsWith("~/") -> HOME + path.substring(1)
            else -> path
        }
        if (!p.startsWith("/")) throw BadPath("relative_path", "'$path' is not an absolute path. Use an absolute path inside the environment (or one starting with ~/).")
        if ('\u0000' in p) throw BadPath("bad_path", "the path contains a NUL byte")
        val parts = ArrayList<String>()
        for (c in p.split('/')) {
            when (c) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts += c
            }
        }
        val n = "/" + parts.joinToString("/")
        if (BOUND.any { n == it || n.startsWith("$it/") }) {
            throw BadPath("bound_path", "'$path' is not in the environment's own file system (it is mounted from the app); use a path under ~/ or /tmp.")
        }
        return n
    }

    /** 要读的普通文件（install 的 APK、push 的源文件）：最后一段的链接也在根里跟随。 */
    fun readable(root: Path, path: String): Path {
        val p = RootPath.resolve(root, normalize(path), followLast = true)
        if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) {
            throw BadPath(
                if (Files.isDirectory(p, NOFOLLOW_LINKS)) "not_a_file" else "no_such_file",
                if (Files.isDirectory(p, NOFOLLOW_LINKS)) "'$path' is a directory; only single files are supported."
                else "'$path' does not exist in the environment (or is not a regular file).",
            )
        }
        return p
    }

    /**
     * pull 的目标：[path] 是已有目录时放进去、用设备上的文件名 [remoteName]；否则就是这个文件（它的目录要已经存在）。
     * 返回目标的宿主路径（最后一段不跟随链接：rename 会换掉链接本身，不会写到它指的地方）。
     */
    fun pullTarget(root: Path, path: String, remoteName: String): Path {
        val n = normalize(path)
        val followed = RootPath.resolve(root, n, followLast = true)
        if (Files.isDirectory(followed, NOFOLLOW_LINKS)) {
            if (remoteName.isEmpty() || remoteName == "." || remoteName == ".." || '/' in remoteName) {
                throw BadPath("bad_path", "cannot tell the file name to create in '$path'; give a file path.")
            }
            return followed.resolve(remoteName)
        }
        val target = RootPath.resolve(root, n, followLast = false)
        if (target == root) throw BadPath("bad_path", "'$path' is not a file path")
        val parent = target.parent
        if (parent == null || !Files.isDirectory(parent, NOFOLLOW_LINKS)) {
            throw BadPath("no_such_dir", "the directory of '$path' does not exist in the environment.")
        }
        return target
    }

    /** 设备路径的最后一段（pull 到目录时用作文件名）。 */
    fun baseName(devicePath: String): String = devicePath.trimEnd('/').substringAfterLast('/')
}
