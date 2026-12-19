package dev.antty.bridge

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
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
    /** `adb devices -l` 里的型号信息。 */
    private val device: AdbFacade.Device = AdbFacade.Device(),
    /** `antty info` 里特权来源那一行（例如 `root: ready (uid 0)`）。 */
    private val sources: () -> String = { "none" },
    /** 会话所在环境的根（宿主路径），删没人领的 pull 临时文件用（[PullTemp]）；不知道时 null。 */
    private val roots: (sessionId: String) -> java.nio.file.Path? = { null },
) : Closeable {
    /** `antty mcp` 的 MCP 服务器（[dev.antty.bridge.mcp.McpServer]）；null 时 method=mcp 回 unavailable。由 SessionManager 设置。 */
    @Volatile var mcp: dev.antty.bridge.mcp.McpServer? = null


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
        // 这个会话替调用方留着的文件没人会来领了
        parked.entries.removeIf { (_, p) -> (p.sessionId == sessionId).also { if (it) drop(p) } }
        // MCP 的任务和调用不跟连接走，要在这里结束（否则批准后的宿主命令在会话关掉后还会一直跑）
        mcp?.endSession(sessionId)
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
                // antty mcp：这条连接之后是 JSON-RPC 的双向字节流，交给 MCP 服务器
                val first = BridgeProtocol.decode(line)
                if (first?.method == "mcp") {
                    fds?.close()
                    stdio = null
                    serveMcp(s, first)
                    return
                }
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
     * `antty mcp` 的连接：令牌和普通请求一样核对（之后每个 MCP 请求再查一次，会话关掉就失效），
     * 然后一行一条 JSON-RPC 消息，直到客户端关掉写端（EOF）。
     */
    private fun serveMcp(s: LocalSocket, req: Request) {
        val out = s.outputStream
        val send = { line: String ->
            synchronized(out) {
                out.write((line + "\n").toByteArray())
                out.flush()
            }
        }
        val server = mcp
        if (req.v != BridgeProtocol.VERSION || tokens[req.token] == null || server == null) {
            // 还没进入 JSON-RPC：直接关连接，antty 在标准错误上说明（标准输出只能有 JSON-RPC）
            return
        }
        val token = req.token
        val conn = server.connect(sessionOf = { tokens[token] }, send = send)
        try {
            val input = java.io.BufferedInputStream(s.inputStream)
            val line = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) break
                if (b == '\n'.code) {
                    conn.receive(line.toString(Charsets.UTF_8.name()))
                    line.reset()
                    continue
                }
                // 一行太长：丢掉这一行（回一个解析错误），不让内存涨上去
                if (line.size() >= MCP_MAX_LINE) {
                    conn.receive("\u0000")
                    while (true) {
                        val c = input.read()
                        if (c < 0 || c == '\n'.code) break
                    }
                    line.reset()
                    continue
                }
                line.write(b)
            }
            if (line.size() > 0) conn.receive(line.toString(Charsets.UTF_8.name()))
        } catch (e: IOException) {
            // 连接断了：照 EOF 处理
        } finally {
            runBlocking { conn.close() }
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
                "session=$sessionId\nbridges: su (as root) and adb (as shell, uid 2000), each command needs approval\n" +
                    "privilege sources: ${sources()}\ntimeout=${approvals.timeoutSec}s\nchecks: antty doctor\n",
            )
            "run" -> run(sessionId, req, stdio, progress)
            // 只读检查，不碰宿主权限，不要审批
            "doctor" -> doctor(sessionId) ?: Replies.unavailable("no_environment", "This session's environment could not be found.")
            "wait" -> {
                val id = req.id ?: return Replies.error("missing_id")
                if (stdio == null) return Replies.error("no_stdio")
                // MCP 发出的 install / push / pull：本地文件不在这条连接上，在领取之前就说（不消耗请求）
                approvals.find(id, sessionId)?.let { p ->
                    if (p.op.file != null && !parked.containsKey(id)) {
                        return Replies.unavailable("file_elsewhere", "Request #$id needs a local file this connection does not hold (it was made through MCP, or the app no longer holds the file). Call the approval_wait MCP tool, or run the original command again.")
                    }
                }
                finish(id, approvals.claim(id, sessionId), stdio)
            }
            else -> Replies.error("unknown_method")
        }
    }

    private suspend fun run(sessionId: String, req: Request, stdio: Stdio?, progress: (Reply) -> Unit): Reply {
        val target = req.target ?: return Replies.error("missing_target")
        if (target !in setOf("su", "adb")) return Replies.error("unknown_target")
        if (stdio == null) return Replies.error("no_stdio")
        // 用法错误在发出审批请求之前就返回：不让用户批准一条执行不了、或者执行出来和卡片上写的不一样的命令
        val op = when (val parsed = Facades.parse(target, req.argv, device)) {
            is Parsed.Usage -> return Replies.usage(parsed.code, parsed.message)
            // adb devices、version 这类：App 直接回答，不碰宿主权限
            is Parsed.Local -> return Replies.done(parsed.exit, parsed.text)
            is Parsed.Op -> parsed.op
        }
        // 交来的本地文件要和 App 自己的解析一致：是哪个参数、读还是写
        val expected = listOfNotNull(op.file?.let { it.arg to it.mode })
        if (req.files.map { it.arg to it.mode } != expected || stdio.files.size != expected.size) return Replies.error("file_mismatch")
        val pull = req.files.firstOrNull()?.takeIf { op.kind == Operation.Kind.PULL }?.let { PullFiles(it.temp, it.dest) }
        // install / push 的文件大小给卡片的操作摘要用（「安装 app.apk · 12.3 MB」）
        val size = if (op.file?.mode == "r") stdio.files.firstOrNull()?.let { fileSize(it) } else null
        val pending = approvals.check(sessionId, op, size) ?: return execute(op, stdio).withPull(pull)
        // 本地文件替调用方留一份：Agent 不等（75），或者等到一半被打断，之后 antty wait 批准了就用它们执行
        if (op.file != null) park(pending.id, sessionId, stdio, pull)
        if (!req.wait) return Replies.pending(pending)
        progress(Replies.waiting(pending))
        return finish(pending.id, approvals.claim(pending.id, sessionId), stdio, pull)
    }

    private fun fileSize(pfd: ParcelFileDescriptor): Long? = runCatching {
        android.system.Os.fstat(pfd.fileDescriptor).takeIf { android.system.OsConstants.S_ISREG(it.st_mode) }?.st_size
    }.getOrNull()

    /** `adb pull` 的临时文件和目标（环境里的路径），原样放回最后的回复，由 antty 收尾。 */
    private data class PullFiles(val temp: String?, val dest: String?)

    private fun Reply.withPull(p: PullFiles?) = if (p == null) this else copy(tempFile = p.temp, destFile = p.dest)

    /** 要审批的请求替调用方留着的本地文件（领取结果时取走）。 */
    private class Parked(val files: List<ParcelFileDescriptor>, val pull: PullFiles?, val at: Long, val sessionId: String, val root: java.nio.file.Path?)

    private val parked = ConcurrentHashMap<Int, Parked>()

    private fun park(id: Int, sessionId: String, stdio: Stdio, pull: PullFiles?) {
        val now = System.currentTimeMillis()
        // 没人来领的（Agent 一直没 antty wait）过了等待时间再加 10 分钟就关掉
        val stale = (approvals.timeoutSec + 600) * 1000L
        parked.entries.removeIf { (_, p) -> (now - p.at > stale).also { old -> if (old) drop(p) } }
        // 环境的根在会话还开着时就记下（会话关掉之后就查不到了）
        parked[id] = Parked(stdio.files.map { it.dup() }, pull, now, sessionId, roots(sessionId))
    }

    /**
     * 丢掉没人领的文件。`adb pull` 的临时文件是 antty 建的空文件，请求一直没被领取（Agent 拿到 75 之后没 antty wait）
     * 就没人删它：这里按 App 手里的 fd 核对是同一个文件后删掉（[PullTemp]）。
     */
    private fun drop(p: Parked) {
        val temp = p.pull?.temp
        val fd = p.files.firstOrNull()
        if (temp != null && p.root != null && fd != null) {
            PullTemp.remove(p.root, temp) { host ->
                runCatching {
                    val a = android.system.Os.fstat(fd.fileDescriptor)
                    val b = android.system.Os.lstat(host.toString())
                    a.st_dev == b.st_dev && a.st_ino == b.st_ino
                }.getOrDefault(false)
            }
        }
        p.files.forEach { runCatching { it.close() } }
    }

    /**
     * 领取结果之后：批准了就执行，拒绝了就回复原因。[pull] 是这次请求里的 pull 信息；
     * 从 `antty wait` 来的没有，用发请求时留下的。
     */
    private suspend fun finish(id: Int, claim: ApprovalCenter.Claim, stdio: Stdio, pull: PullFiles? = null): Reply {
        // 不是这个会话的、不存在的编号：什么都不动（不透露、也不碰别人留着的文件）
        if (claim is ApprovalCenter.Claim.Denied && claim.reason == "unknown_request") return Replies.denied(id, claim.reason)
        val park = parked.remove(id)
        val p = pull ?: park?.pull
        var handedOver = false
        try {
            return when (claim) {
                is ApprovalCenter.Claim.Run -> {
                    val op = claim.request.op
                    val full = when {
                        op.file == null || stdio.files.isNotEmpty() -> stdio
                        park != null -> stdio.withFiles(park.files).also { handedOver = true }
                        else -> return Replies.unavailable(
                            "file_gone", "Request #$id was approved, but its local file is no longer held by the app. Run the command again.",
                        ).withPull(p)
                    }
                    execute(op, full).copy(id = id).withPull(p)
                }
                is ApprovalCenter.Claim.Denied -> Replies.denied(id, claim.reason).withPull(p)
            }
        } finally {
            if (!handedOver) park?.files?.forEach { runCatching { it.close() } }
        }
    }

    private suspend fun execute(op: Operation, stdio: Stdio): Reply =
        when (val r = executor.run(op, stdio)) {
            is HostExecutor.Result.Done -> Replies.done(r.exit, r.text)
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
        /** MCP 一行（一条 JSON-RPC 消息）最长多少字节。 */
        private const val MCP_MAX_LINE = 4 * 1024 * 1024
        private val random = SecureRandom()

        fun randomString(bytes: Int): String {
            val b = ByteArray(bytes).also(random::nextBytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        }
    }
}
