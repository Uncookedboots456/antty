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
import java.io.InputStream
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
            try {
                if (s.peerCredentials.uid != Process.myUid()) return
                val line = readLine(s.inputStream) ?: return
                val reply = runBlocking {
                    val work = async(Dispatchers.IO) { handle(line) }
                    // 调用方只发一行就开始等回复。再读到 EOF 说明它走了（Ctrl-C、Agent 的工具超时）：
                    // 取消等待，请求不会被消耗，之后还能 antty wait
                    thread(name = "antty-bridge-watch", isDaemon = true) {
                        val gone = runCatching { s.inputStream.read() < 0 }.getOrDefault(true)
                        if (gone) work.cancel()
                    }
                    try { work.await() } catch (e: CancellationException) { null }
                } ?: return
                s.outputStream.write((BridgeProtocol.encode(reply) + "\n").toByteArray())
                s.outputStream.flush()
            } catch (e: Exception) {
                // 工作线程里漏出来的异常会让整个 App 崩掉，一个请求出错只影响这个请求
                Log.w(TAG, "bridge client failed", e)
            }
        }
    }

    /** 处理一行请求。拆出来便于单元测试。 */
    internal suspend fun handle(line: String): Reply {
        val req = BridgeProtocol.decode(line) ?: return Reply.error("bad_request")
        val sessionId = tokens[req.token] ?: return Reply.error("bad_token")
        return when (req.method) {
            "info" -> Reply(
                status = "done", exit = 0,
                stdout = "session=$sessionId\nbridges: su=needs approval adb=not implemented\ntimeout=${approvals.timeoutSec}s\n",
            )
            "run" -> run(sessionId, req)
            "wait" -> {
                val id = req.id ?: return Reply.error("missing_id")
                finish(id, approvals.claim(id, sessionId))
            }
            else -> Reply.error("unknown_method")
        }
    }

    private suspend fun run(sessionId: String, req: Request): Reply {
        val target = req.target ?: return Reply.error("missing_target")
        if (target !in setOf("su", "adb")) return Reply.error("unknown_target")
        executor.validate(target, req.argv)?.let { return Reply.usage(it) }
        val pending = approvals.check(sessionId, target, req.argv)
            ?: return execute(target, req.argv)
        if (!req.wait) {
            return Reply(
                status = "pending", id = pending.id,
                risk = pending.risk.name.lowercase(), riskReason = pending.assessment.reason,
                timeoutSec = pending.timeoutSec,
            )
        }
        return finish(pending.id, approvals.claim(pending.id, sessionId))
    }

    private fun finish(id: Int, claim: ApprovalCenter.Claim): Reply = when (claim) {
        is ApprovalCenter.Claim.Run -> execute(claim.request.target, claim.request.argv).copy(id = id)
        is ApprovalCenter.Claim.Denied -> Reply(status = "denied", id = id, reason = claim.reason)
    }

    private fun execute(target: String, argv: List<String>): Reply = when (val r = executor.run(target, argv)) {
        is HostExecutor.Result.Done -> Reply(status = "done", exit = r.exit, stdout = r.stdout, stderr = r.stderr)
        is HostExecutor.Result.Unavailable -> Reply.unavailable(r.message)
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
    }

    private fun readLine(input: InputStream): String? {
        val buf = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) return buf.toString(Charsets.UTF_8.name())
            if (buf.size() >= BridgeProtocol.MAX_REQUEST) return null
            buf.write(b)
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
