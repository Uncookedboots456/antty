package dev.antty.bridge

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException

/**
 * 宿主上的一个进程，它的 0 / 1 / 2 就是环境里调用方经 SCM_RIGHTS 交来的三个 fd（见 [Stdio]）。
 * 原生部分是 libantty_engine.so 里的 `antty_term::Child`：fork 之后只做异步信号安全的调用，开新会话、接好 fd 再 exec。
 *
 * 不用 ProcessBuilder 加线程搬数据：搬标准输入的线程会一直卡在调用方终端的 read 上，命令结束后还会偷走用户敲的下一行；
 * 子进程没读的输入也会被预先读走丢掉。把 fd 直接交给子进程，背压、终端语义、二进制都是原样的。
 *
 * [waitFor] 只能调一次（等完就释放原生句柄）；[signal]、[whileAlive] 可以在别的线程同时调。
 */
class HostProcess private constructor(private val handle: Long) {
    private val lock = Any()
    private var reaped = false

    val pid: Int = hostPid(handle)

    /** 阻塞到程序退出，返回退出码（被信号杀死是 128 + 信号）。 */
    fun waitFor(): Int {
        // 先只等、不收尸：收尸前 pid 不会被复用，[whileAlive] 里按 pid 发信号是安全的
        hostWaitExited(handle)
        synchronized(lock) {
            val code = hostWait(handle)
            reaped = true
            hostFree(handle)
            return code
        }
    }

    /** 给进程组和程序发信号，返回 0 或 errno（EPERM：程序换成了别的用户，例如 su 原地提权成了 root；ESRCH：已经退出）。 */
    fun signal(sig: Int): Int = synchronized(lock) {
        if (reaped) OsConstants.ESRCH else hostSignal(handle, sig)
    }

    /** 程序还没被收尸时拿着锁执行 [block]（期间 [pid] 不会被复用）；已经收尸返回 null。 */
    fun <T> whileAlive(block: (pid: Int) -> T): T? = synchronized(lock) {
        if (reaped) null else block(pid)
    }

    companion object {
        init {
            System.loadLibrary("antty_engine")
        }

        /** 起 [program]（绝对路径），[argv] 含程序名。失败抛 [ErrnoException]（ENOENT：没有这个程序）。 */
        fun spawn(program: String, argv: List<String>, env: List<String>, cwd: String, stdio: Stdio): HostProcess {
            val (fd0, fd1, fd2) = stdio.fds()
            val err = IntArray(1)
            // 句柄是带标签的堆指针，可能是负数，只有 0 表示失败
            val h = hostSpawn(program, argv.toTypedArray(), env.toTypedArray(), cwd, fd0, fd1, fd2, err)
            if (h == 0L) throw ErrnoException("spawn", err[0])
            return HostProcess(h)
        }

        /**
         * 把 App 进程设成不可 dump：同 uid 的进程（环境里的一切）不能再打开 `/proc/<App>/{fd,mem,root,…}`，
         * 不能 ptrace、process_vm_readv App，App 手里的 binder 就不会被环境拿走。
         * debug 包的 zygote 会把它设成可 dump，所以要自己关；每次起环境之前再关一次，万一被系统改回去了。
         * 关不掉时返回 false 并记日志（不阻止启动：PRoot 补丁 0014 还有一层）。
         */
        fun lockDown(): Boolean {
            if (hostGetDumpable() == 0) return true
            val err = hostSetDumpable(false)
            val ok = err == 0 && hostGetDumpable() == 0
            if (!ok) android.util.Log.w("antty", "could not make the app process non-dumpable (errno $err)")
            return ok
        }

        @JvmStatic private external fun hostSetDumpable(on: Boolean): Int
        @JvmStatic private external fun hostGetDumpable(): Int
        @JvmStatic private external fun hostSpawn(
            program: String, argv: Array<String>, env: Array<String>, cwd: String, fd0: Int, fd1: Int, fd2: Int,
            err: IntArray,
        ): Long
        @JvmStatic private external fun hostPid(h: Long): Int
        @JvmStatic private external fun hostWaitExited(h: Long): Int
        @JvmStatic private external fun hostWait(h: Long): Int
        @JvmStatic private external fun hostSignal(h: Long, sig: Int): Int
        @JvmStatic private external fun hostFree(h: Long)
    }
}

/**
 * 调用方的标准输入、输出、错误（antty 随请求用 SCM_RIGHTS 发来）。App 持有的是副本：起完宿主进程就该关掉，
 * 不然调用方的管道读端等不到 EOF（`su -c cat | wc` 会一直等）。[close] 可以调多次。
 */
class Stdio private constructor(private val pfds: List<ParcelFileDescriptor>) : Closeable {
    @Volatile private var closed = false

    fun fds(): List<Int> {
        check(!closed) { "stdio already closed" }
        return pfds.map { it.fd }
    }

    override fun close() {
        if (closed) return
        closed = true
        pfds.forEach { runCatching { it.close() } }
    }

    companion object {
        /** 收到的 fd 不是正好三个时全部关掉，返回 null。 */
        fun from(received: Array<FileDescriptor>?): Stdio? {
            if (received == null) return null
            val dups = mutableListOf<ParcelFileDescriptor>()
            try {
                if (received.size != 3) return null
                received.forEach { dups += ParcelFileDescriptor.dup(it) }
                return Stdio(dups)
            } catch (e: IOException) {
                dups.forEach { runCatching { it.close() } }
                return null
            } finally {
                // LocalSocket 收到的 FileDescriptor 没人会替我们关
                received.forEach { runCatching { Os.close(it) } }
            }
        }
    }
}
