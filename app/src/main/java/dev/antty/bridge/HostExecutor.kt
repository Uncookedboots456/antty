package dev.antty.bridge

import android.os.IBinder
import android.os.RemoteException
import android.system.OsConstants
import android.util.Log
import dev.antty.priv.HostRouter
import dev.antty.priv.IExitCallback
import dev.antty.priv.IPrivProcess
import dev.antty.priv.Identity
import dev.antty.priv.SourceUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.thread

/**
 * 审批通过后，在宿主（Android）一侧真正执行桥接命令。命令的 0 / 1 / 2 是调用方交来的 fd（[Stdio]），
 * 输出直接流到环境里，没有长度上限；调用方断开（Ctrl-C、被杀、Agent 的工具超时）时结束命令。
 *
 * 执行交给特权来源的 helper（[HostRouter] 按身份挑：su → ROOT）。这里不知道来源是 root 还是 Shizuku，
 * 也不再自己起宿主的 su：su 管理器只在 helper 第一次起来时问一次，每条命令由 antty 的审批把关。
 *
 * - `su`：以 root 跑 `sh -c 命令`。
 * - `adb`：还没有实现（D4：adb 门面，降到 shell 身份执行）。
 */
class HostExecutor(private val router: HostRouter) {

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

    /** 执行并等它结束。[stdio] 在这里关掉（交给 helper 之后 App 不再持有调用方的 fd）。 */
    suspend fun run(target: String, argv: List<String>, stdio: Stdio): Result = stdio.use {
        when (target) {
            "su" -> {
                validate("su", argv)?.let { return Result.Unavailable(it.code, it.message) }
                // -c 的参数原样交给宿主 shell；其他写法每个参数加引号，执行的就是批准卡片上显示的那条命令
                val command = if (argv[0] == "-c") argv[1] else argv.joinToString(" ") { shellQuote(it) }
                runOnHost(Identity.ROOT, listOf(SH, "-c", command), stdio)
            }
            "adb" -> Result.Unavailable("not_implemented", "The adb bridge is not implemented yet (only su is available).")
            else -> Result.Unavailable("unknown_target", "unknown bridge: $target")
        }
    }

    private suspend fun runOnHost(identity: Identity, argv: List<String>, stdio: Stdio): Result {
        val route = try {
            router.open(identity)
        } catch (e: SourceUnavailable) {
            return Result.Unavailable(e.code, e.message.orEmpty())
        }
        val exited = CompletableDeferred<Int>()
        val callback = object : IExitCallback.Stub() {
            override fun exited(code: Int) {
                exited.complete(code)
            }
        }
        // helper 进程没了（来源断开）：命令跟着没了，不再等
        val death = IBinder.DeathRecipient { exited.completeExceptionally(RemoteException("privileged helper died")) }
        val binder = route.helper.asBinder()
        val err = IntArray(1)
        val (fd0, fd1, fd2) = stdio.parcelFds()
        val proc: IPrivProcess = try {
            binder.linkToDeath(death, 0)
            route.helper.exec(argv.toTypedArray(), route.asShell, fd0, fd1, fd2, callback, err)
                ?: return Result.Unavailable(
                    "spawn_failed", "Could not start the command on the host (${OsConstants.errnoName(err[0]) ?: err[0]}).",
                ).also { binder.unlinkToDeath(death, 0) }
        } catch (e: RemoteException) {
            return disconnected(route.source.id)
        }
        // helper 有了自己的副本
        stdio.close()
        try {
            return Result.Done(exited.await())
        } catch (e: RemoteException) {
            return disconnected(route.source.id)
        } catch (e: CancellationException) {
            // 调用方走了：结束宿主上的命令，不在这里等
            thread(name = "antty-host-stop", isDaemon = true) { stop(proc, exited) }
            throw e
        } finally {
            runCatching { binder.unlinkToDeath(death, 0) }
        }
    }

    private fun disconnected(source: String) =
        Result.Unavailable("source_disconnected", "The privilege source ($source) disconnected while running the command.")

    /** 先 SIGTERM，2 秒后还在就 SIGKILL。helper 和命令同一个身份（或更高），能直接给整个进程组发信号。 */
    private fun stop(proc: IPrivProcess, exited: CompletableDeferred<Int>) {
        for (sig in listOf(OsConstants.SIGTERM, OsConstants.SIGKILL)) {
            val r = try {
                proc.signal(sig)
            } catch (e: RemoteException) {
                return
            }
            if (r == OsConstants.ESRCH) return
            if (runBlocking { withTimeoutOrNull(STOP_GRACE_MS) { runCatching { exited.await() } } } != null) return
        }
        Log.w(TAG, "host command did not exit after SIGKILL")
    }

    companion object {
        private const val TAG = "antty-bridge"
        private const val STOP_GRACE_MS = 2000L
        private const val SH = "/system/bin/sh"

        fun shellQuote(s: String): String =
            if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "-_./=:@%+," }) s
            else "'" + s.replace("'", "'\\''") + "'"
    }
}
