package dev.antty.bridge.mcp

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import dev.antty.bridge.AdbFacade
import dev.antty.bridge.HostExecutor
import dev.antty.bridge.Operation
import dev.antty.bridge.Stdio
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.file.Path
import kotlin.concurrent.thread

/**
 * [McpHost] 的 App 实现：执行交给同一个 [HostExecutor]（特权来源、降权、Ctrl-C 结束命令都一样），
 * 只是 0 / 1 / 2 换成 App 自己建的管道和文件（MCP 走 JSON，没有调用方的 fd）。
 */
class AndroidMcpHost(
    private val executor: HostExecutor,
    private val roots: (sessionId: String) -> Path?,
    override val device: AdbFacade.Device,
    private val sourcesLine: () -> String,
    private val language: () -> String,
) : McpHost {
    override fun envRoot(sessionId: String): Path? = roots(sessionId)
    override fun sources(): String = sourcesLine()
    override fun userLanguage(): String = language()

    override suspend fun exec(op: Operation, io: ExecIo): ExecResult {
        val opened = mutableListOf<ParcelFileDescriptor>()
        val readers = mutableListOf<Reader>()
        try {
            val file = when {
                io.stdinFile != null -> openInRoot(io.root, io.stdinFile, write = false)
                io.stdoutFile != null -> openInRoot(io.root, io.stdoutFile, write = true)
                else -> null
            }?.also { opened += it }
            val devNull = ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_ONLY).also { opened += it }
            val (outR, outW) = ParcelFileDescriptor.createPipe()
            val (errR, errW) = ParcelFileDescriptor.createPipe()
            readers += Reader("antty-mcp-out", outR, io.captureLimit)
            readers += Reader("antty-mcp-err", errR, io.captureLimit)
            // install / push 的文件作为命令的标准输入、pull 的临时文件作为标准输出，是 HostExecutor 按 Operation 接的；
            // 这里的 0 一律是 /dev/null（Agent 没有标准输入可给）。Stdio 拿走这几个 fd，执行后由它关掉
            val stdio = Stdio.of(listOf(devNull.dup(), outW, errW) + listOfNotNull(file?.dup()))
            val r = executor.run(op, stdio)
            return when (r) {
                is HostExecutor.Result.Done -> {
                    val (out, err) = readers.map { it.finish() }
                    ExecResult.Done(r.exit, out, err, r.text?.trim())
                }
                is HostExecutor.Result.Unavailable -> ExecResult.Unavailable(r.code, r.message)
            }
        } catch (e: IOException) {
            return ExecResult.Unavailable("file_error", e.message ?: "cannot open the file")
        } finally {
            readers.forEach { it.stop() }
            opened.forEach { runCatching { it.close() } }
        }
    }

    /**
     * 打开环境里的文件，最后一段不跟随链接；写的时候新建（已存在就失败）。
     * 打开后看 fd 的真实路径：解析和打开之间，环境里的进程可能把中间的目录换成指向别处的链接，
     * 不在环境根里就关掉并报错（pull 新建出来的文件也删掉）。
     */
    private fun openInRoot(root: Path?, path: Path, write: Boolean): ParcelFileDescriptor {
        val flags = OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or
            if (write) OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL else OsConstants.O_RDONLY
        val fd = try {
            Os.open(path.toString(), flags, 0x1A4 /* 0644 */)
        } catch (e: ErrnoException) {
            throw IOException("cannot open ${path.fileName}: ${OsConstants.errnoName(e.errno) ?: e.errno}")
        }
        val pfd = try {
            ParcelFileDescriptor.dup(fd)
        } finally {
            runCatching { Os.close(fd) }
        }
        if (root != null) {
            val real = runCatching { Os.readlink("/proc/self/fd/${pfd.fd}") }.getOrNull()
            val base = runCatching { root.toRealPath().toString() }.getOrNull()
            if (real == null || base == null || !(real == base || real.startsWith("$base/"))) {
                runCatching { pfd.close() }
                if (write && real != null) runCatching { Os.remove(real) }
                throw IOException("the path changed while it was being opened; it now leads outside the environment")
            }
        }
        if (!write) {
            val st = Os.fstat(pfd.fileDescriptor)
            if (!OsConstants.S_ISREG(st.st_mode)) {
                runCatching { pfd.close() }
                throw IOException("${path.fileName} is not a regular file")
            }
        }
        return pfd
    }

    /** 读一个管道：前 [limit] 字节留下，其余读掉丢弃（命令不会因为管道满了卡住）。 */
    private class Reader(name: String, private val pfd: ParcelFileDescriptor, limit: Int) {
        private val buf = CaptureBuffer(limit)
        @Volatile private var stopAt = Long.MAX_VALUE
        private val t = thread(name = name, isDaemon = true) { pump() }

        private fun pump() {
            val fd: FileDescriptor = pfd.fileDescriptor
            val chunk = ByteArray(16 * 1024)
            try {
                while (System.currentTimeMillis() < stopAt) {
                    val pfds = arrayOf(StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() })
                    val n = try {
                        Os.poll(pfds, 200)
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EINTR) continue else break
                    }
                    if (n == 0) continue
                    val r = try {
                        Os.read(fd, chunk, 0, chunk.size)
                    } catch (e: ErrnoException) {
                        if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) continue else break
                    }
                    if (r <= 0) break
                    buf.write(chunk, 0, r)
                }
            } finally {
                runCatching { pfd.close() }
            }
        }

        /** 命令结束后：再读最多 [drainMs]（后台还有进程拿着管道时不一直等），返回收到的。 */
        fun finish(drainMs: Long = 1000): Captured {
            stopAt = System.currentTimeMillis() + drainMs
            t.join(drainMs + 500)
            return buf.result()
        }

        fun stop() {
            stopAt = 0
        }
    }
}
