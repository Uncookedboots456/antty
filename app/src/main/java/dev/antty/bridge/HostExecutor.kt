package dev.antty.bridge

import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 审批通过后，在宿主（Android）一侧真正执行桥接命令。命令的 0 / 1 / 2 是调用方交来的 fd（[Stdio]），
 * 输出直接流到环境里，没有长度上限；调用方断开（Ctrl-C、被杀、Agent 的工具超时）时结束命令。
 *
 * - `su`：调用宿主的 su（Magisk / KernelSU 等），su 管理器自己还会再弹一次授权，这是第二道门。
 * - `adb`：还没有实现（见 architecture.md 第 2 节：Shizuku / root 的 PrivHelper）。
 */
class HostExecutor {

    /** 用法问题：[code] 是机器码，[message] 是给人和 Agent 看的英文。 */
    data class Problem(val code: String, val message: String)

    sealed interface Result {
        data class Done(val exit: Int) : Result
        data class Unavailable(val code: String, val message: String) : Result
    }

    /**
     * 执行前检查用法，不合法时返回问题。必须在发出审批请求之前调用：
     * 不让用户批准一条执行不了、或者执行出来和卡片上写的不一样的命令。
     */
    fun validate(target: String, argv: List<String>): Problem? = when (target) {
        "su" -> when {
            // 交互式 root shell：桥接不提供，环境里也不应该出现真 root 的长驻 shell
            argv.isEmpty() -> Problem("su_interactive", "Interactive su is not supported. Use su -c 'command' or antty su <command>.")
            // 真 su 的 -c 只吃一个参数。多出来的参数如果拼进命令，`su -c ls '; reboot'` 就会变成 `ls ; reboot`
            argv[0] == "-c" && argv.size != 2 -> Problem("su_args", "su -c takes exactly one argument: quote the whole command, for example su -c 'id; whoami'.")
            argv[0] != "-c" && argv[0].startsWith("-") -> Problem("su_option", "Only two forms are supported: su -c 'command' or su command args... (options such as ${argv[0]} are not supported).")
            else -> null
        }
        else -> null
    }

    /** 执行并等它结束。[stdio] 在这里关掉（起完进程就关，App 不再持有调用方的 fd）。 */
    suspend fun run(target: String, argv: List<String>, stdio: Stdio): Result = stdio.use {
        when (target) {
            "su" -> runSu(argv, stdio)
            "adb" -> Result.Unavailable("not_implemented", "The adb bridge is not implemented yet (only su is available).")
            else -> Result.Unavailable("unknown_target", "unknown bridge: $target")
        }
    }

    private suspend fun runSu(argv: List<String>, stdio: Stdio): Result {
        validate("su", argv)?.let { return Result.Unavailable(it.code, it.message) }
        val su = findSu() ?: return noSu()
        // -c 的参数原样交给宿主 shell；其他写法每个参数加引号，执行的就是批准卡片上显示的那条命令
        val command = if (argv[0] == "-c") argv[1] else argv.joinToString(" ") { shellQuote(it) }
        val proc = try {
            HostProcess.spawn(su, listOf("su", "-c", command), hostEnv(), "/", stdio)
        } catch (e: ErrnoException) {
            return if (e.errno == OsConstants.ENOENT || e.errno == OsConstants.EACCES) noSu()
            else Result.Unavailable("spawn_failed", "Could not start su on the host (${OsConstants.errnoName(e.errno)}).")
        }
        stdio.close()
        val exited = CompletableDeferred<Int>()
        thread(name = "antty-host-wait", isDaemon = true) { exited.complete(proc.waitFor()) }
        try {
            return Result.Done(exited.await())
        } catch (e: CancellationException) {
            // 调用方走了：结束宿主上的命令，不在这里等
            thread(name = "antty-host-stop", isDaemon = true) { stop(proc, exited, su) }
            throw e
        }
    }

    /**
     * 先 SIGTERM，2 秒后还在就 SIGKILL。KernelSU 的 su 是原地提权：我们起的进程（和它的子进程）已经是 root，
     * App 的 uid 发不了信号（EPERM），这时用宿主的 su 去结束整个进程组。组号就是我们的子进程号，
     * 在 [HostProcess.whileAlive] 里做，收尸之前这个号不会被别的进程复用。
     */
    private fun stop(proc: HostProcess, exited: CompletableDeferred<Int>, su: String) {
        for ((sig, name) in listOf(OsConstants.SIGTERM to "TERM", OsConstants.SIGKILL to "KILL")) {
            proc.whileAlive { pid ->
                if (proc.signal(sig) == OsConstants.EPERM) rootKill(su, name, pid)
            } ?: return
            if (runBlocking { withTimeoutOrNull(STOP_GRACE_MS) { exited.await() } } != null) return
        }
    }

    private fun rootKill(su: String, signal: String, pgid: Int) {
        runCatching {
            val p = ProcessBuilder(su, "-c", "kill -s $signal -- -$pgid").redirectErrorStream(true).start()
            p.outputStream.close()
            p.inputStream.use { it.readBytes() }
            if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
        }.onFailure { Log.w(TAG, "could not stop host command $pgid", it) }
    }

    private fun noSu() = Result.Unavailable(
        "no_host_su", "No usable su on the host (the device is not rooted, or the su manager refused antty).",
    )

    companion object {
        private const val TAG = "antty-bridge"
        private const val STOP_GRACE_MS = 2000L

        fun shellQuote(s: String): String =
            if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "-_./=:@%+," }) s
            else "'" + s.replace("'", "'\\''") + "'"

        /** 按 PATH 找宿主的 su（ProcessBuilder 以前就是这样找的），再看几个常见位置。 */
        private fun findSu(): String? {
            val dirs = (System.getenv("PATH") ?: "").split(':').filter { it.isNotEmpty() } +
                listOf("/system/bin", "/system/xbin", "/sbin", "/debug_ramdisk")
            return dirs.asSequence().map { File(it, "su") }.firstOrNull { it.canExecute() }?.path
        }

        private fun hostEnv(): List<String> = System.getenv().map { (k, v) -> "$k=$v" }
    }
}
