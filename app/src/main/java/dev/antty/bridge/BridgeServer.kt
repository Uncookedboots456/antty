package dev.antty.bridge

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.Closeable
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * 环境里的 antty 命令回调 App 的桥。
 *
 * - 整个 App 开一个抽象命名空间的 Unix 套接字，名字随机（抽象套接字不经过 proot 的路径转换，环境里能直接连）。
 * - 令牌跟着终端会话走：开会话时发一个，会话结束就作废（照桌面端 sudo 的思路，不是每条命令一个令牌）。
 * - 只接受与 App 同一 uid 的连接。
 * 这几条做法参考 Mika（Apache-2.0）的 SandboxBridge。
 */
class BridgeServer(
    private val approvals: ApprovalCenter,
    private val executor: HostExecutor,
    /** `antty doctor`：检查会话所在的环境，返回回复；环境找不到时返回 null。 */
    private val doctor: suspend (sessionId: String) -> Reply? = { null },
) : Closeable {

    val name: String = "antty-" + randomString(16)
    private val server = LocalServerSocket(name)
    private val tokens = ConcurrentHashMap<String, String>() // token -> sessionId
    @Volatile private var closed = false

    init {
        thread(name = "antty-bridge", isDaemon = true) { acceptLoop() }
    }

    /** 开会话时调用，返回这个会话的令牌。 */
    fun openSession(sessionId: String): String {
        val token = randomString(32)
        tokens[token] = sessionId
        return token
    }

    fun closeSession(sessionId: String) {
        tokens.entries.removeIf { it.value == sessionId }
        approvals.endSession(sessionId)
    }

    private fun acceptLoop() {
        while (!closed) {
            val client = try { server.accept() } catch (e: IOException) { if (closed) return else continue }
            thread(name = "antty-bridge-client", isDaemon = true) { serve(client) }
        }
    }

    private fun serve(client: LocalSocket) {
        client.use { s ->
            var stdio: Stdio? = null
            try {
                if (s.peerCredentials.uid != Process.myUid()) return
                val (line, fds) = readRequest(s) ?: return
                stdio = fds
                val out = s.outputStream
                val send = { r: Reply ->
                    synchronized(out) {
                        out.write((BridgeProtocol.encode(r) + "\n").toByteArray())
                        out.flush()
                    }
                }
                val reply = runBlocking {
                    val work = async(Dispatchers.IO) { handle(line, fds) { runCatching { send(it) } } }
                    // 调用方只发一行就开始等回复。再读到 EOF 说明它走了（Ctrl-C、Agent 的工具超时）：
                    // 取消等待（请求不会被消耗，之后还能 antty wait）；命令已经在跑的话由 HostExecutor 结束它
                    thread(name = "antty-bridge-watch", isDaemon = true) {
                        val gone = runCatching { s.inputStream.read() < 0 }.getOrDefault(true)
                        if (gone) work.cancel()
                    }
                    try { work.await() } catch (e: CancellationException) { null }
                } ?: return
                send(reply)
            } catch (e: Exception) {
                // 工作线程里漏出来的异常会让整个 App 崩掉，一个请求出错只影响这个请求
                Log.w(TAG, "bridge client failed", e)
            } finally {
                stdio?.close()
            }
        }
    }

    /**
     * 处理一行请求。[stdio] 是调用方随请求交来的 0 / 1 / 2（执行时用，执行后关掉）；
     * [progress] 发中途的回复（status = waiting）。
     */
    internal suspend fun handle(line: String, stdio: Stdio?, progress: (Reply) -> Unit = {}): Reply {
        val req = BridgeProtocol.decode(line) ?: return Replies.error("bad_request")
        if (req.v != BridgeProtocol.VERSION) return Replies.error("bad_version")
        val sessionId = tokens[req.token] ?: return Replies.error("bad_token")
        return when (req.method) {
            "info" -> Replies.info(
                "session=$sessionId\nbridges: su=needs approval adb=not implemented\ntimeout=${approvals.timeoutSec}s\nchecks: antty doctor\n",
            )
            "run" -> run(sessionId, req, stdio, progress)
            // 只读检查，不碰宿主权限，不要审批
            "doctor" -> doctor(sessionId) ?: Replies.unavailable("no_environment", "This session's environment could not be found.")
            "wait" -> {
                val id = req.id ?: return Replies.error("missing_id")
                if (stdio == null) return Replies.error("no_stdio")
                finish(id, approvals.claim(id, sessionId), stdio)
            }
            else -> Replies.error("unknown_method")
        }
    }

    private suspend fun run(sessionId: String, req: Request, stdio: Stdio?, progress: (Reply) -> Unit): Reply {
        val target = req.target ?: return Replies.error("missing_target")
        if (target !in setOf("su", "adb")) return Replies.error("unknown_target")
        if (stdio == null) return Replies.error("no_stdio")
        executor.validate(target, req.argv)?.let { return Replies.usage(it.code, it.message) }
        val pending = approvals.check(sessionId, target, req.argv)
            ?: return execute(target, req.argv, stdio)
        if (!req.wait) return Replies.pending(pending)
        progress(Replies.waiting(pending))
        return finish(pending.id, approvals.claim(pending.id, sessionId), stdio)
    }

    private suspend fun finish(id: Int, claim: ApprovalCenter.Claim, stdio: Stdio): Reply = when (claim) {
        is ApprovalCenter.Claim.Run -> execute(claim.request.target, claim.request.argv, stdio).copy(id = id)
        is ApprovalCenter.Claim.Denied -> Replies.denied(id, claim.reason)
    }

    private suspend fun execute(target: String, argv: List<String>, stdio: Stdio): Reply =
        when (val r = executor.run(target, argv, stdio)) {
            is HostExecutor.Result.Done -> Replies.done(r.exit)
            is HostExecutor.Result.Unavailable -> Replies.unavailable(r.code, r.message)
        }

    override fun close() {
        closed = true
        runCatching { server.close() }
    }

    /**
     * 读一行请求和随它来的 fd。antty 用 sendmsg 把 0 / 1 / 2 挂在请求的第一个字节上，
     * LocalSocket 读到那个字节之后 [LocalSocket.getAncillaryFileDescriptors] 才拿得到（拿一次就清空）。
     */
    private fun readRequest(s: LocalSocket): Pair<String, Stdio?>? {
        val input = s.inputStream
        val buf = java.io.ByteArrayOutputStream()
        var stdio: Stdio? = null
        try {
            while (true) {
                val b = input.read()
                if (b < 0) return null.also { stdio?.close() }
                if (buf.size() == 0 && stdio == null) stdio = Stdio.from(s.ancillaryFileDescriptors)
                if (b == '\n'.code) return buf.toString(Charsets.UTF_8.name()) to stdio
                if (buf.size() >= BridgeProtocol.MAX_REQUEST) return null.also { stdio?.close() }
                buf.write(b)
            }
        } catch (e: IOException) {
            stdio?.close()
            throw e
        }
    }

    companion object {
        private const val TAG = "antty-bridge"
        private val random = SecureRandom()

        fun randomString(bytes: Int): String {
            val b = ByteArray(bytes).also(random::nextBytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        }
    }
}
