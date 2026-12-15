package dev.antty.bridge

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.FileDescriptor
import kotlin.concurrent.thread

/**
 * 调用方的 0 / 1 / 2 是终端（环境里的 pts，属于 App）时，换成管道再交给宿主命令，由 App 在两头之间转发。
 *
 * 为什么：`pm`、`cmd`、`am` 这类命令会把自己的 0 / 1 / 2 经 binder 交给 system_server，
 * SELinux 不让 system_server 用 App 的 pts（`untrusted_app_all_devpts`），整个调用以「Failed transaction」失败；
 * 文件和管道都没有这个问题（真机上 `adb shell pm path android` 在终端里失败，`</dev/null` 或接管道就好）。
 * 不是终端的 fd 照旧直接交出去（流式、零拷贝）。代价：宿主命令里 isatty 为假，和 `adb shell -T` 一样。
 */
class TtyRelay : Closeable {
    private val pumps = mutableListOf<Thread>()
    /** 写一个字节唤醒读终端的线程，让它不再读（命令结束后不能吃掉用户接下来敲的字）。 */
    private val wake = ParcelFileDescriptor.createPipe()
    @Volatile private var stopped = false
    /** 交给 helper 之后自己要关掉的那一头。 */
    private val handedOver = mutableListOf<ParcelFileDescriptor>()

    /** [fd] 是终端就返回要交给宿主命令的管道一头，否则原样返回。[input] 为 true 表示它是命令的标准输入。 */
    fun wrap(fd: ParcelFileDescriptor, input: Boolean): ParcelFileDescriptor {
        if (!runCatching { Os.isatty(fd.fileDescriptor) }.getOrDefault(false)) return fd
        // 终端自己留一份：调用方的 Stdio 在命令起来后就关掉了
        val tty = fd.dup()
        val (read, write) = ParcelFileDescriptor.createPipe()
        return if (input) {
            pumps += thread(name = "antty-tty-in", isDaemon = true) { tty.use { pumpIn(it.fileDescriptor, write) } }
            handedOver += read
            read
        } else {
            pumps += thread(name = "antty-tty-out", isDaemon = true) { tty.use { pumpOut(read, it.fileDescriptor) } }
            handedOver += write
            write
        }
    }

    /** helper 已经有了自己的副本：关掉 App 这边交出去的那一头（输出管道的写端都关了，命令结束时才读得到 EOF）。 */
    fun afterSpawn() {
        handedOver.forEach { runCatching { it.close() } }
        handedOver.clear()
    }

    /** 命令结束：停掉读终端的线程，等输出转发完（最多 [drainMs]，后台还有进程拿着管道时不一直等）。 */
    fun finish(drainMs: Long = 1000) {
        stop()
        val deadline = System.currentTimeMillis() + drainMs
        for (t in pumps) t.join((deadline - System.currentTimeMillis()).coerceAtLeast(1))
    }

    private fun stop() {
        if (stopped) return
        stopped = true
        runCatching { Os.write(wake[1].fileDescriptor, byteArrayOf(1), 0, 1) }
    }

    override fun close() {
        stop()
        afterSpawn()
        // 输出线程自己读到 EOF 后关管道；唤醒管道等它们都看过之后再关
        thread(name = "antty-tty-close", isDaemon = true) {
            pumps.forEach { it.join(5000) }
            runCatching { wake[0].close() }
            runCatching { wake[1].close() }
        }
    }

    private fun pumpOut(from: ParcelFileDescriptor, to: FileDescriptor) {
        val buf = ByteArray(16 * 1024)
        from.use {
            while (true) {
                val n = try { Os.read(from.fileDescriptor, buf, 0, buf.size) } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue else break
                }
                if (n <= 0) break
                if (!writeAll(to, buf, n)) break
            }
        }
    }

    private fun pumpIn(from: FileDescriptor, to: ParcelFileDescriptor) {
        val buf = ByteArray(4096)
        to.use {
            val fds = arrayOf(
                StructPollfd().apply { fd = from; events = OsConstants.POLLIN.toShort() },
                StructPollfd().apply { fd = wake[0].fileDescriptor; events = OsConstants.POLLIN.toShort() },
            )
            while (!stopped) {
                try {
                    Os.poll(fds, -1)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR) continue else break
                }
                if (stopped || fds[1].revents.toInt() != 0) break
                val ev = fds[0].revents.toInt()
                if (ev and OsConstants.POLLIN == 0) {
                    if (ev != 0) break // POLLHUP / POLLERR：终端没了
                    continue
                }
                val n = try { Os.read(from, buf, 0, buf.size) } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EINTR || e.errno == OsConstants.EAGAIN) continue else break
                }
                // 终端上按 Ctrl-D：读到 0，关掉管道，命令看到 EOF
                if (n <= 0) break
                if (!writeAll(to.fileDescriptor, buf, n)) break
            }
        }
    }

    private fun writeAll(fd: FileDescriptor, buf: ByteArray, n: Int): Boolean {
        var off = 0
        while (off < n) {
            off += try { Os.write(fd, buf, off, n - off) } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                return false // EPIPE：对面不读了
            }
        }
        return true
    }
}
