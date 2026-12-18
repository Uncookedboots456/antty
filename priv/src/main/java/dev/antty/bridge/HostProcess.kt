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
 * 原生部分是 libantty_host.so 里的 `antty_proc::Child`：fork 之后只做异步信号安全的调用，开新会话、接好 fd、
 * 需要时换身份（[Credentials]），再 exec。这个 so 很小、不带终端引擎，特权 helper 进程也加载它（见 [load]）。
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

    /** exec 之前换成的身份（root helper 把 adb 命令降到 shell）。顺序 setgroups → setresgid → setresuid，失败不 exec。 */
    data class Credentials(val uid: Int, val gid: Int, val groups: List<Int>)

    companion object {
        /** 真 adb shell 的身份：uid / gid 2000，附加组照 `adb shell id`（input、log、adb、sdcard、inet、readproc……）。 */
        val SHELL = Credentials(
            2000, 2000,
            listOf(1004, 1007, 1011, 1015, 1028, 1078, 1079, 3001, 3002, 3003, 3006, 3009, 3011, 3012),
        )

        private const val LIBRARY = "antty_host"
        @Volatile private var loaded = false

        /**
         * 加载 libantty_host.so。App 进程里不用管（第一次用时自动 loadLibrary）；特权 helper 进程是 app_process 起的，
         * 库目录不在它的搜索路径上，要先传 App 的 nativeLibraryDir 按绝对路径加载。
         */
        fun load(nativeLibraryDir: String? = null) {
            if (loaded) return
            synchronized(this) {
                if (loaded) return
                if (nativeLibraryDir != null) System.load("$nativeLibraryDir/lib$LIBRARY.so") else System.loadLibrary(LIBRARY)
                loaded = true
            }
        }

        /**
         * 起 [program]（绝对路径），[argv] 含程序名。[creds] 不为空时换成那个身份再 exec（要有权限，否则 EPERM）。
         * 失败抛 [ErrnoException]（ENOENT：没有这个程序）。
         */
        fun spawn(
            program: String, argv: List<String>, env: List<String>, cwd: String, stdio: Stdio,
            creds: Credentials? = null,
        ): HostProcess = spawn(program, argv, env, cwd, stdio.fds(), creds)

        /** 同上，0 / 1 / 2 直接给 fd（仍归调用方，起完就可以关）。特权 helper 用它接 binder 传来的 ParcelFileDescriptor。 */
        fun spawn(
            program: String, argv: List<String>, env: List<String>, cwd: String, fds: List<Int>,
            creds: Credentials? = null,
        ): HostProcess {
            require(fds.size == 3) { "need exactly three fds" }
            load()
            val (fd0, fd1, fd2) = fds
            val err = IntArray(1)
            // 句柄是带标签的堆指针，可能是负数，只有 0 表示失败
            val h = hostSpawn(
                program, argv.toTypedArray(), env.toTypedArray(), cwd, fd0, fd1, fd2,
                creds?.uid ?: -1, creds?.gid ?: -1, creds?.groups?.toIntArray(), err,
            )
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
            load()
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
            uid: Int, gid: Int, groups: IntArray?, err: IntArray,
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
        return pfds.take(3).map { it.fd }
    }

    /** 三个 fd 本身（经 binder 交给特权 helper；binder 会复制一份，这边照样要 [close]）。 */
    fun parcelFds(): List<ParcelFileDescriptor> {
        check(!closed) { "stdio already closed" }
        return pfds.take(3)
    }

    /** 跟在 0 / 1 / 2 后面交来的本地文件（`adb push` 的源文件、`adb pull` 的临时文件…）。 */
    val files: List<ParcelFileDescriptor> get() {
        check(!closed) { "stdio already closed" }
        return pfds.drop(3)
    }

    override fun close() {
        if (closed) return
        closed = true
        pfds.forEach { runCatching { it.close() } }
    }

    /**
     * 换上别处留着的本地文件：返回 0 / 1 / 2 + [extra] 的新 Stdio，这些 fd 归它管；本对象之后不再可用（也不会关它们）。
     * 用在 `antty wait`：要本地文件的请求，文件是发请求时交来、App 替它留着的。
     */
    fun withFiles(extra: List<ParcelFileDescriptor>): Stdio {
        check(!closed) { "stdio already closed" }
        closed = true
        pfds.drop(3).forEach { runCatching { it.close() } }
        return Stdio(pfds.take(3) + extra)
    }

    companion object {
        /** 最多跟几个本地文件。 */
        const val MAX_FILES = 4

        /** 用 App 自己建的 fd（MCP 执行时的管道、文件）组成 Stdio：前三个是 0 / 1 / 2，后面是本地文件；这些 fd 归它管。 */
        fun of(pfds: List<ParcelFileDescriptor>): Stdio {
            require(pfds.size in 3..3 + MAX_FILES) { "need 0/1/2 and at most $MAX_FILES files" }
            return Stdio(pfds)
        }

        /** 收到的 fd 不是 0 / 1 / 2 再加最多 [MAX_FILES] 个文件时全部关掉，返回 null。 */
        fun from(received: Array<FileDescriptor>?): Stdio? {
            if (received == null) return null
            val dups = mutableListOf<ParcelFileDescriptor>()
            try {
                if (received.size !in 3..3 + MAX_FILES) return null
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
