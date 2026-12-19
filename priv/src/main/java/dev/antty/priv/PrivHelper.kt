package dev.antty.priv

import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import dev.antty.bridge.HostProcess
import kotlin.concurrent.thread

/**
 * helper 本体：在特权进程里（root 的 RootService、Shizuku 的 UserService）执行命令。
 * 各个来源只负责把这个进程起来、把 [PrivHelper] 当 binder 交给 App；执行、降权、结束命令都在这里，所有来源一样。
 *
 * - 只接受 App 主进程的调用（[CallerCheck]）：root 来源绑定时经 Intent 告诉我们主进程的 pid；Shizuku 的 UserService
 *   拿不到额外参数，就认第一个 uid 对、进程名是包名的调用方，之后只认它。环境里的进程拿不到这个 binder（PRoot 补丁 0014），这是第二层。
 * - 命令的 0 / 1 / 2 是 App 经 binder 传来的 fd，直接接给子进程（[HostProcess]），流式、二进制安全。
 * - App 没了（回调的 binder 死了）或者 helper 要退出（[killAll]）时，结束还在跑的命令的整个进程组。
 */
open class PrivHelper(
    callerPid: Int,
    callerUid: Int,
    nativeLibraryDir: String,
    /** App 主进程的进程名（包名）；[callerPid] 未知（-1）时按它认调用方。 */
    callerProcess: String? = null,
    /** pid → 进程名。默认读 /proc；读不到 /proc 的来源（见 ShizukuHelperService）换成别的查法。 */
    processName: (Int) -> String? = CallerCheck::readProcessName,
) : IPrivHelper.Stub() {

    private val running = mutableMapOf<Int, HostProcess>()
    protected val caller = CallerCheck(callerPid, callerUid, callerProcess, processName)

    init {
        // helper 是 app_process 起的，库目录不在 loadLibrary 的搜索路径上
        HostProcess.load(nativeLibraryDir)
    }

    protected fun checkCaller() {
        val pid = Binder.getCallingPid()
        val uid = Binder.getCallingUid()
        if (!caller.allows(pid, uid)) {
            Log.w(TAG, "rejected call from pid $pid uid $uid")
            throw SecurityException("antty privileged helper only serves the antty app process")
        }
    }

    override fun uid(): Int {
        checkCaller()
        return android.os.Process.myUid()
    }

    override fun exec(
        argv: Array<String>, asShell: Boolean,
        stdin: ParcelFileDescriptor, stdout: ParcelFileDescriptor, stderr: ParcelFileDescriptor,
        onExit: IExitCallback,
        errno: IntArray,
    ): IPrivProcess? {
        checkCaller()
        val pfds = listOf(stdin, stdout, stderr)
        try {
            require(argv.isNotEmpty() && argv[0].startsWith("/")) { "argv[0] must be an absolute path" }
            // 本来就是 shell（Shizuku adb 模式）时不用换；root 时降到 shell
            val creds = if (asShell && android.os.Process.myUid() != HostProcess.SHELL.uid) HostProcess.SHELL else null
            val proc = try {
                HostProcess.spawn(argv[0], argv.toList(), childEnv(asShell), "/", pfds.map { it.fd }, creds)
            } catch (e: ErrnoException) {
                if (errno.isNotEmpty()) errno[0] = e.errno
                return null
            }
            synchronized(running) { running[proc.pid] = proc }
            watch(proc, onExit)
            return Running(proc)
        } finally {
            // 子进程有了自己的副本，这边的关掉（binder 传来的 fd 归我们）
            pfds.forEach { runCatching { it.close() } }
        }
    }

    private fun watch(proc: HostProcess, onExit: IExitCallback) {
        // App 死了：结束整个进程组（子进程开了新会话，helper 自己退出不会带走它们）
        val death = IBinder.DeathRecipient { proc.signal(OsConstants.SIGKILL) }
        runCatching { onExit.asBinder().linkToDeath(death, 0) }.onFailure { proc.signal(OsConstants.SIGKILL) }
        thread(name = "antty-priv-wait-${proc.pid}", isDaemon = true) {
            val pid = proc.pid
            val code = proc.waitFor()
            synchronized(running) { running.remove(pid) }
            runCatching { onExit.asBinder().unlinkToDeath(death, 0) }
            // helper 正在退出（来源停掉）：不报退出码，App 那边看到 helper 的 binder 断开，告诉调用方「来源断开」（69）
            if (closing) return@thread
            try {
                onExit.exited(code)
            } catch (_: RemoteException) {
                // App 已经走了
            }
        }
    }

    @Volatile private var closing = false

    /** helper 要退出了（App 解绑、App 死掉、来源停掉）：结束所有还在跑的命令，之后不再报它们的退出码。 */
    fun killAll() {
        closing = true
        val procs = synchronized(running) { running.values.toList() }
        procs.forEach { it.signal(OsConstants.SIGKILL) }
    }

    private inner class Running(private val proc: HostProcess) : IPrivProcess.Stub() {
        override fun pid(): Int {
            checkCaller()
            return proc.pid
        }

        override fun signal(sig: Int): Int {
            checkCaller()
            return proc.signal(sig)
        }
    }

    /**
     * 认 App 主进程：[pid] 已知就只认它；未知（-1）时认第一个 uid 对、`/proc/<pid>/cmdline` 是 [process] 的调用方，之后只认它。
     * 认下的进程没了（App 重启而 helper 还在）时，再认一个新的主进程。[processName] 可替换，方便测试。
     */
    class CallerCheck(
        pid: Int,
        private val uid: Int,
        private val process: String?,
        private val processName: (Int) -> String? = ::readProcessName,
    ) {
        private val fixed = pid >= 0
        @Volatile var pinned: Int = pid
            private set

        @Synchronized
        fun allows(callingPid: Int, callingUid: Int): Boolean {
            if (callingUid != uid) return false
            if (callingPid == pinned) return true
            if (fixed || process == null) return false
            // 还没认过，或者认过的进程已经不是 App 主进程（退出了，pid 可能被别人复用）
            if (pinned >= 0 && processName(pinned) == process) return false
            if (processName(callingPid) != process) return false
            pinned = callingPid
            return true
        }

        companion object {
            /** /proc/<pid>/cmdline 的第一段（进程名）；读不到返回 null。 */
            fun readProcessName(pid: Int): String? = runCatching {
                java.io.File("/proc/$pid/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
            }.getOrNull()
        }
    }

    companion object {
        private const val TAG = "antty-priv"

        /**
         * 子进程的环境：helper 自己的（app_process 的 PATH、ANDROID_* 等，`pm`、`am` 要用），去掉启动 helper 用的
         * CLASSPATH 和 libsu 的变量；HOME、TMPDIR 照 adb shell。
         */
        internal fun childEnv(asShell: Boolean, base: Map<String, String> = System.getenv()): List<String> {
            val env = base.filterKeys { it != "CLASSPATH" && !it.startsWith("LIBSU_") && it != "LD_PRELOAD" }.toMutableMap()
            val path = env["PATH"].orEmpty().split(':').filter { it.isNotEmpty() }
            env["PATH"] = (path + listOf("/system/bin", "/system/xbin")).distinct().joinToString(":")
            env["HOME"] = "/"
            env["TMPDIR"] = "/data/local/tmp"
            if (asShell) {
                env["USER"] = "shell"
                env["LOGNAME"] = "shell"
            }
            return env.map { (k, v) -> "$k=$v" }.sorted()
        }
    }
}
