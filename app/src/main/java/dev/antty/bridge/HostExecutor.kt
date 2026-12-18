package dev.antty.bridge

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.antty.priv.HostRouter
import dev.antty.priv.IExitCallback
import dev.antty.priv.IPrivProcess
import dev.antty.priv.Identity
import dev.antty.priv.SourceUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.concurrent.thread

/**
 * 审批通过后，在宿主（Android）一侧真正执行桥接命令。命令的 0 / 1 / 2 是调用方交来的 fd（[Stdio]），
 * 输出直接流到环境里，没有长度上限；调用方断开（Ctrl-C、被杀、Agent 的工具超时）时结束命令。
 *
 * 执行交给特权来源的 helper（[HostRouter] 按 [Operation.identity] 挑：su → ROOT，adb → SHELL；
 * 只有 root 来源时 helper 降到 shell 再执行）。这里不知道来源是 root 还是 Shizuku。
 *
 * - SU / SHELL / EXEC_OUT：宿主 `sh -c 命令`。
 * - INSTALL：`pm install -S <大小>`，标准输入是交来的 APK。
 * - PUSH：标准输入是交来的本地文件；PULL：标准输出是交来的临时文件（antty 成功后才改名）。
 * - 其余：[Operation.hostArgv] 直接 exec，不经 shell。
 */
class HostExecutor(private val router: HostRouter) {

    sealed interface Result {
        /** [text] 是给 Agent 看的结果说明（push / pull 像真 adb 一样报一行），打到标准输出。 */
        data class Done(val exit: Int, val text: String? = null) : Result
        data class Unavailable(val code: String, val message: String) : Result
    }

    /** 执行并等它结束。[stdio] 在这里关掉（交给 helper 之后 App 不再持有调用方的 fd）。 */
    suspend fun run(op: Operation, stdio: Stdio): Result = stdio.use {
        val (in0, out1, err2) = stdio.parcelFds()
        val file = op.file?.let { stdio.files.singleOrNull() ?: return Result.Unavailable("no_file", "The local file was not passed to the app.") }
        when (op.kind) {
            Operation.Kind.SU -> runOnHost(op.identity, listOf(SH, "-c", op.command!!), in0, out1, err2, stdio)
            Operation.Kind.SHELL, Operation.Kind.EXEC_OUT -> {
                val devNull = if (op.noStdin) ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_ONLY) else null
                try {
                    runOnHost(op.identity, listOf(SH, "-c", op.command!!), devNull ?: in0, out1, err2, stdio)
                } finally {
                    devNull?.close()
                }
            }
            Operation.Kind.INSTALL -> {
                val size = fileSize(file!!) ?: return Result.Unavailable("bad_file", "${op.label} is not a regular file.")
                // pm install -S <大小> 从标准输入读 APK；选项放在 -S 后面
                val argv = op.hostArgv.take(2) + listOf("-S", size.toString()) + op.hostArgv.drop(2)
                runOnHost(op.identity, argv, file, out1, err2, stdio)
            }
            Operation.Kind.PUSH -> {
                val size = fileSize(file!!) ?: return Result.Unavailable("bad_file", "${op.label} is not a regular file.")
                when (val r = runOnHost(op.identity, op.hostArgv, file, out1, err2, stdio)) {
                    is Result.Done -> if (r.exit == 0) r.copy(text = "${op.label}: 1 file pushed, $size bytes.\n") else r
                    else -> r
                }
            }
            Operation.Kind.PULL -> {
                // 命令结束后再看临时文件写了多少：先留一份，stdio 交给 helper 后会关掉
                val keep = file!!.dup()
                try {
                    when (val r = runOnHost(op.identity, op.hostArgv, in0, file, err2, stdio)) {
                        is Result.Done -> if (r.exit == 0) r.copy(text = "${op.label}: 1 file pulled, ${fileSize(keep) ?: 0} bytes.\n") else r
                        else -> r
                    }
                } finally {
                    keep.close()
                }
            }
            else -> runOnHost(op.identity, op.hostArgv, in0, out1, err2, stdio)
        }
    }

    private fun fileSize(pfd: ParcelFileDescriptor): Long? = runCatching {
        Os.fstat(pfd.fileDescriptor).takeIf { OsConstants.S_ISREG(it.st_mode) }?.st_size
    }.getOrNull()

    /** 在 helper 里起 [argv]，0 / 1 / 2 接 [fd0] / [fd1] / [fd2]。起来之后关掉 [stdio]（helper 有了自己的副本）。 */
    private suspend fun runOnHost(
        identity: Identity, argv: List<String>,
        fd0: ParcelFileDescriptor, fd1: ParcelFileDescriptor, fd2: ParcelFileDescriptor, stdio: Stdio,
    ): Result {
        // 取消（Ctrl-C、MCP 的 cancelled / tasks/cancel、会话结束）可能落在领取之后、起命令之前：起之前再看一次
        currentCoroutineContext().ensureActive()
        val route = try {
            router.open(identity)
        } catch (e: SourceUnavailable) {
            return Result.Unavailable(e.code, e.message.orEmpty())
        }
        // router.open 拿锁走快路径时不检查取消
        currentCoroutineContext().ensureActive()
        // 终端换成管道再交出去（见 TtyRelay）
        val relay = TtyRelay()
        try {
            return spawnAndWait(route, argv, relay.wrap(fd0, input = true), relay.wrap(fd1, false), relay.wrap(fd2, false), stdio, relay)
        } finally {
            relay.close()
        }
    }

    private suspend fun spawnAndWait(
        route: HostRouter.Route, argv: List<String>,
        fd0: ParcelFileDescriptor, fd1: ParcelFileDescriptor, fd2: ParcelFileDescriptor, stdio: Stdio, relay: TtyRelay,
    ): Result {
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
        relay.afterSpawn()
        try {
            return Result.Done(exited.await()).also { relay.finish() }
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
