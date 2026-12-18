package dev.antty.bridge.mcp

import dev.antty.bridge.ApprovalCenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/**
 * antty 自己的 MCP 服务器（architecture.md 4.1–4.3）。环境里的 `antty mcp` 只是 stdio ↔ 桥接的管道，
 * JSON-RPC 在这里实现（kotlinx.serialization，不用官方 SDK）。进来以后和 CLI 走同一个门面 → [ApprovalCenter] → 特权来源。
 *
 * 版本：
 * - 2026-07-28（modern）：没有握手，每个请求的 `_meta` 带 `io.modelcontextprotocol/protocolVersion` 和
 *   `io.modelcontextprotocol/clientCapabilities`，服务器实现 `server/discover`；结果带 `resultType`。
 * - 2025-11-25、2025-06-18（legacy）：`initialize` 握手，版本记在这条连接上。
 * 会话就是桥接令牌，协议本身不需要状态，两种都好接。
 *
 * 要等人批准时：工具调用最多阻塞 `wait_seconds`（有 progressToken 就每 10 秒发 notifications/progress），
 * 到点还没批就返回 pending + request_id，让 Agent 调 approval_wait（和 CLI 的 75 一个意思）。
 * 客户端在这次请求里声明了 tasks 扩展（`io.modelcontextprotocol/tasks`）时直接返回任务。
 * notifications/cancelled 和 `antty wait` 被打断一样，不消耗请求。**不用 elicitation 做批准**。
 *
 * 一个 App 一个 [McpServer]（任务跨连接保留：客户端重连后还能 tasks/get），每条 `antty mcp` 连接一个 [Connection]。
 */
class McpServer(
    private val approvals: ApprovalCenter,
    private val host: McpHost,
    /** 任务在这里跑（不跟着连接走）。 */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val now: () -> Long = System::currentTimeMillis,
    private val serverVersion: String = "0",
    progressMs: Long = McpTools.PROGRESS_MS,
) {
    val tools = McpTools(approvals, host, now, progressMs)

    /** 任务：MCP 的任务编号 → 任务。只有发出它的会话看得到。 */
    private val tasks = ConcurrentHashMap<String, Task>()

    /** 所有连接上进行中的 tools/call → 所属会话。会话结束时一并取消（见 [endSession]）。 */
    private val calls = ConcurrentHashMap<Job, String>()

    /**
     * 会话结束（关标签、令牌作废）：取消这个会话所有没结束的任务和调用。已经在跑的宿主命令经 HostExecutor 的取消路径结束
     * （SIGTERM / SIGKILL），不会以 shell / root 身份一直跑下去；任务也直接删掉（令牌没了，客户端再也取不到）。
     * 由 [dev.antty.bridge.BridgeServer.closeSession] 调用。
     */
    fun endSession(sessionId: String) {
        calls.entries.filter { it.value == sessionId }.forEach { it.key.cancel() }
        val mine = tasks.values.filter { it.sessionId == sessionId }
        for (t in mine) {
            t.job?.cancel()
            finishTask(t, "cancelled", "The antty session ended")
            tasks.remove(t.id)
        }
    }

    private class Task(
        val id: String,
        val sessionId: String,
        val requestId: Int,
        val createdAt: Long,
        @Volatile var ttlMs: Long,
    ) {
        @Volatile var status = "working"
        @Volatile var message: String? = null
        @Volatile var updatedAt = createdAt
        @Volatile var result: JsonObject? = null
        @Volatile var error: JsonObject? = null
        @Volatile var executing = false
        @Volatile var job: Job? = null
        val terminal: Boolean get() = status != "working"
    }

    /** 新连接。[sessionOf] 每个请求都查一次（会话关掉、令牌作废后返回 null）；[send] 写一行 JSON 给客户端。 */
    fun connect(sessionOf: () -> String?, send: (String) -> Unit): Connection = Connection(sessionOf, send)

    inner class Connection internal constructor(private val sessionOf: () -> String?, private val send: (String) -> Unit) {
        /** legacy 客户端 initialize 时协商的版本；modern 客户端用不上。 */
        @Volatile var legacyVersion: String? = null
            private set

        private val connScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val inflight = ConcurrentHashMap<String, Job>()

        /** 收到一行（一条 JSON-RPC 消息）。快的请求就地回答；tools/call 另起协程。 */
        fun receive(line: String) {
            if (line.isBlank()) return
            val msg = try {
                Json.parseToJsonElement(line)
            } catch (e: Exception) {
                return reply(error(JsonNull, PARSE_ERROR, "Parse error"))
            }
            if (msg is JsonArray) return reply(error(JsonNull, INVALID_REQUEST, "JSON-RPC batches are not supported"))
            if (msg !is JsonObject) return reply(error(JsonNull, INVALID_REQUEST, "Invalid request"))
            val method = (msg["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val id = msg["id"]
            if (method == null) {
                // 客户端发来的回复（我们不发请求，不会有）或者乱七八糟的东西
                if (id == null || msg.containsKey("result") || msg.containsKey("error")) return
                return reply(error(id, INVALID_REQUEST, "Invalid request: missing method"))
            }
            val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
            if (id == null) return notification(method, params)
            if (id is JsonNull || (id as? JsonPrimitive)?.let { it.isString || it.contentOrNull?.toLongOrNull() != null } != true) {
                return reply(error(JsonNull, INVALID_REQUEST, "Invalid request id"))
            }
            request(id, method, params)
        }

        /** 读到 EOF（客户端关了标准输入）：取消还在等的调用（不消耗请求；已经在跑的宿主命令会被结束），等它们收尾。 */
        suspend fun close() {
            val jobs = inflight.values.toList()
            jobs.forEach { it.cancel() }
            jobs.joinAll()
            connScope.cancel()
        }

        /** 测试用：等所有进行中的调用结束。 */
        internal suspend fun idle() {
            while (true) {
                val jobs = inflight.values.toList()
                if (jobs.isEmpty()) return
                jobs.joinAll()
            }
        }

        private fun reply(o: JsonObject) {
            runCatching { send(o.toString()) }
        }

        private fun notification(method: String, params: JsonObject) {
            when (method) {
                "notifications/cancelled" -> {
                    val rid = params["requestId"] ?: return
                    inflight[key(rid)]?.cancel()
                }
                // notifications/initialized 之类：没有要做的
                else -> {}
            }
        }

        private fun request(id: JsonElement, method: String, params: JsonObject) {
            if (method == "initialize") return reply(initialize(id, params))
            if (method == "ping") return reply(ok(id, JsonObject(emptyMap()), modern = (meta(params)?.get(PROTOCOL_VERSION) != null)))
            val era = when (val e = era(id, params)) {
                is Era.Error -> return reply(e.response)
                else -> e
            }
            val modern = era is Era.Modern
            if (method == "server/discover") return reply(ok(id, discover(), modern))
            val session = sessionOf() ?: return reply(error(id, SESSION_CLOSED, "This antty session has ended; its bridge token is no longer valid. Start the MCP server again from an open antty session."))
            when (method) {
                "tools/list" -> reply(ok(id, buildJsonObject { put("tools", tools.list()) }, modern))
                "tools/call" -> {
                    val name = (params["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: return reply(error(id, INVALID_PARAMS, "tools/call needs a tool name"))
                    val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                    val prepared = try {
                        tools.prepare(session, name, args)
                    } catch (e: McpTools.UnknownTool) {
                        return reply(error(id, INVALID_PARAMS, "Unknown tool: $name"))
                    }
                    val progress = meta(params)?.get("progressToken")?.takeIf { it is JsonPrimitive }
                    val wantsTask = (era as? Era.Modern)?.tasks == true
                    val k = key(id)
                    if (inflight.containsKey(k)) return reply(error(id, INVALID_REQUEST, "Request id $k is already in use"))
                    val job = connScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        try {
                            val result = call(session, prepared, progress, wantsTask)
                            if (coroutineContext.isActive) reply(ok(id, result, modern))
                        } finally {
                            inflight.remove(k)
                            calls.remove(coroutineContext[Job])
                        }
                    }
                    inflight[k] = job
                    calls[job] = session
                    // 会话可能在 prepare 之后就结束了：这时不再起调用
                    if (sessionOf() != session) {
                        job.cancel()
                        inflight.remove(k)
                        calls.remove(job)
                        return reply(error(id, SESSION_CLOSED, "This antty session has ended; its bridge token is no longer valid. Start the MCP server again from an open antty session."))
                    }
                    job.start()
                }
                "tasks/get" -> reply(
                    taskOf(session, params)?.let { ok(id, taskJson(it, detailed = true), modern) }
                        ?: error(id, INVALID_PARAMS, "Unknown task"),
                )
                "tasks/cancel" -> {
                    val t = taskOf(session, params) ?: return reply(error(id, INVALID_PARAMS, "Unknown task"))
                    cancelTask(t)
                    reply(ok(id, JsonObject(emptyMap()), modern))
                }
                else -> reply(error(id, METHOD_NOT_FOUND, "Method not found: $method"))
            }
        }

        /** tools/call 的主体：立即回答、直接执行、或者等审批（等不完 pending / 返回任务）。 */
        private suspend fun call(session: String, prepared: McpTools.Prepared, progress: JsonElement?, wantsTask: Boolean): JsonObject =
            when (prepared) {
                is McpTools.Prepared.Immediate -> prepared.result.toJson()
                is McpTools.Prepared.Ready -> tools.execute(session, prepared.op, prepared.files).toJson()
                is McpTools.Prepared.Held ->
                    if (wantsTask) {
                        startTask(session, prepared.id)
                    } else {
                        val tick: (suspend (Int) -> Unit)? = progress?.let { token ->
                            { waited ->
                                reply(
                                    buildJsonObject {
                                        put("jsonrpc", "2.0")
                                        put("method", "notifications/progress")
                                        putJsonObject("params") {
                                            put("progressToken", token)
                                            put("progress", waited)
                                            put("message", "Waiting for the user's approval in antty (request #${prepared.id}, ${waited} s)")
                                        }
                                    },
                                )
                            }
                        }
                        when (val claim = tools.awaitClaim(session, prepared.id, prepared.waitMs, tick)) {
                            null -> tools.pendingResult(session, prepared.id).toJson()
                            else -> tools.finish(session, prepared.id, claim).toJson()
                        }
                    }
            }

        private fun era(id: JsonElement, params: JsonObject): Era {
            val m = meta(params)
            val version = (m?.get(PROTOCOL_VERSION) as? JsonPrimitive)?.contentOrNull
            if (version != null) {
                if (version !in MODERN_VERSIONS) {
                    return Era.Error(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            putJsonObject("error") {
                                put("code", UNSUPPORTED_VERSION)
                                put("message", "Unsupported protocol version")
                                putJsonObject("data") {
                                    put("supported", buildJsonArray { SUPPORTED_VERSIONS.forEach { add(JsonPrimitive(it)) } })
                                    put("requested", version)
                                }
                            }
                        },
                    )
                }
                val caps = m[CLIENT_CAPABILITIES] as? JsonObject
                    ?: return Era.Error(error(id, INVALID_PARAMS, "Missing _meta[\"$CLIENT_CAPABILITIES\"]"))
                val ext = caps["extensions"] as? JsonObject
                return Era.Modern(version, ext?.containsKey(TASKS_EXTENSION) == true)
            }
            legacyVersion?.let { return Era.Legacy(it) }
            return Era.Error(
                error(
                    id, INVALID_PARAMS,
                    "Missing _meta[\"$PROTOCOL_VERSION\"]. Supported versions: ${SUPPORTED_VERSIONS.joinToString(", ")} (older clients: send initialize first).",
                ),
            )
        }

        private fun initialize(id: JsonElement, params: JsonObject): JsonObject {
            val asked = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
            // 老规矩：支持就照用，不支持就回我们最新的老版本，由客户端决定要不要断开
            val version = asked?.takeIf { it in LEGACY_VERSIONS } ?: LEGACY_VERSIONS.first()
            legacyVersion = version
            return ok(
                id,
                buildJsonObject {
                    put("protocolVersion", version)
                    putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
                    put("serverInfo", serverInfo())
                    put("instructions", INSTRUCTIONS)
                },
                modern = false,
            )
        }
    }

    private sealed interface Era {
        data class Modern(val version: String, val tasks: Boolean) : Era
        data class Legacy(val version: String) : Era
        data class Error(val response: JsonObject) : Era
    }

    // ---------- 任务（io.modelcontextprotocol/tasks） ----------

    private fun startTask(session: String, requestId: Int): JsonObject {
        cleanupTasks()
        val p = approvals.find(requestId, session)
        val ttl = p?.let { it.createdAt + it.timeoutSec * 1000L - now() }?.coerceAtLeast(0) ?: 0
        val t = Task(randomId(), session, requestId, now(), ttl)
        t.message = "Waiting for the user's approval in antty (request #$requestId)"
        tasks[t.id] = t
        t.job = scope.launch {
            // 不设上限地领取：审批中心的超时会给出拒绝
            val claim = try {
                approvals.claim(requestId, session)
            } catch (e: kotlinx.coroutines.CancellationException) {
                finishTask(t, "cancelled", "Cancelled before the user answered")
                throw e
            }
            when (claim) {
                is ApprovalCenter.Claim.Denied -> {
                    if (claim.reason == "withdrawn") {
                        finishTask(t, "cancelled", "Withdrawn before the user answered")
                    } else {
                        val r = tools.denied(requestId, claim.reason)
                        t.error = buildJsonObject {
                            put("code", APPROVAL_DENIED)
                            put("message", (r.structured["message"] as? JsonPrimitive)?.contentOrNull ?: "denied")
                            put("data", r.structured)
                        }
                        finishTask(t, "failed", "Denied (${claim.reason})")
                    }
                }
                is ApprovalCenter.Claim.Run -> {
                    try {
                        // 领取和取消可能同时发生：取消先到就不起命令（请求已经领走，算作取消）
                        coroutineContext.ensureActive()
                        t.executing = true
                        t.message = "Approved; running on the device"
                        t.updatedAt = now()
                        val r = tools.finish(session, requestId, claim)
                        t.result = r.toJson()
                        finishTask(t, "completed", if (r.isError) "Finished with an error (${r.status})" else "Finished")
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        finishTask(
                            t, "cancelled",
                            if (t.executing) "Cancelled while running; the command on the device was stopped" else "Cancelled before the command started",
                        )
                        throw e
                    }
                }
            }
        }
        return taskJson(t, detailed = false) + ("resultType" to JsonPrimitive("task"))
    }

    private fun finishTask(t: Task, status: String, message: String) {
        if (t.terminal) return
        t.message = message
        t.updatedAt = now()
        // 结束后再留 RETAIN_MS 给客户端来取（ttlMs 从创建时算起，可以变）
        t.ttlMs = t.updatedAt - t.createdAt + RETAIN_MS
        t.status = status
    }

    private fun cancelTask(t: Task) {
        if (t.terminal) return
        // 还在等人批准：撤回请求（卡片消失），任务协程会收到 withdrawn；已经在跑：结束宿主上的命令
        if (!t.executing && approvals.withdraw(t.requestId, t.sessionId)) return
        // 已经领取（可能正要起命令）或在跑：取消协程，最终状态由协程自己定（没起来 / 跑到一半被结束），不抢先报 cancelled
        val job = t.job
        if (job == null || job.isCompleted) finishTask(t, "cancelled", "Cancelled") else job.cancel()
    }

    private fun taskOf(session: String, params: JsonObject): Task? {
        cleanupTasks()
        val id = (params["taskId"] as? JsonPrimitive)?.contentOrNull ?: return null
        return tasks[id]?.takeIf { it.sessionId == session }
    }

    private fun cleanupTasks() {
        val t = now()
        tasks.values.removeIf { it.terminal && t - it.createdAt > it.ttlMs }
    }

    private fun taskJson(t: Task, detailed: Boolean): JsonObject = buildJsonObject {
        put("taskId", t.id)
        put("status", t.status)
        t.message?.let { put("statusMessage", it) }
        put("createdAt", Instant.ofEpochMilli(t.createdAt).toString())
        put("lastUpdatedAt", Instant.ofEpochMilli(t.updatedAt).toString())
        put("ttlMs", t.ttlMs)
        put("pollIntervalMs", POLL_INTERVAL_MS)
        if (detailed) {
            if (t.status == "completed") t.result?.let { put("result", it) }
            if (t.status == "failed") t.error?.let { put("error", it) }
        }
    }

    // ---------- 公共部分 ----------

    private fun discover(): JsonObject = buildJsonObject {
        put("supportedVersions", buildJsonArray { SUPPORTED_VERSIONS.forEach { add(JsonPrimitive(it)) } })
        putJsonObject("capabilities") {
            putJsonObject("tools") { put("listChanged", false) }
            putJsonObject("extensions") { putJsonObject(TASKS_EXTENSION) {} }
        }
        put("instructions", INSTRUCTIONS)
    }

    private fun serverInfo(): JsonObject = buildJsonObject {
        put("name", "antty")
        put("title", "antty bridge")
        put("version", serverVersion)
    }

    /** 成功的回复。modern 的结果带 resultType 和 serverInfo。 */
    private fun ok(id: JsonElement, result: JsonObject, modern: Boolean): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "result",
            if (!modern) result
            else JsonObject(
                result + buildMap {
                    if (!result.containsKey("resultType")) put("resultType", JsonPrimitive("complete"))
                    put("_meta", JsonObject((result["_meta"] as? JsonObject).orEmpty() + (SERVER_INFO to serverInfo())))
                },
            ),
        )
    }

    private operator fun JsonObject.plus(pair: Pair<String, JsonElement>): JsonObject = JsonObject(this.toMap() + pair)

    companion object {
        const val PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion"
        const val CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
        const val SERVER_INFO = "io.modelcontextprotocol/serverInfo"
        const val TASKS_EXTENSION = "io.modelcontextprotocol/tasks"

        val MODERN_VERSIONS = listOf("2026-07-28")
        /** 第一个是 initialize 时遇到不认识的版本回的那个。 */
        val LEGACY_VERSIONS = listOf("2025-11-25", "2025-06-18")
        val SUPPORTED_VERSIONS = MODERN_VERSIONS + LEGACY_VERSIONS

        const val PARSE_ERROR = -32700
        const val INVALID_REQUEST = -32600
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val UNSUPPORTED_VERSION = -32022
        /** 应用自己的错误码（在 JSON-RPC 保留段 -32768..-32000 之外）。 */
        const val SESSION_CLOSED = -31001
        const val APPROVAL_DENIED = -31077

        const val POLL_INTERVAL_MS = 2000L
        /** 任务结束后留多久。 */
        const val RETAIN_MS = 10 * 60 * 1000L

        const val INSTRUCTIONS =
            "Tools for this Android phone through antty's approval bridge: run shell commands as the shell user, root commands, install APKs, copy files. " +
                "Every privileged call needs the user's approval in the antty app (unless it matches a remembered grant). " +
                "When a result has status \"pending\", call approval_wait with its request_id; approval happens only in the antty app, never through this client. " +
                "After a denial (exit 77) do not retry the same action in another form. See ~/AGENTS.md for the environment guide."

        private val random = SecureRandom()

        private fun randomId(): String {
            val b = ByteArray(12).also(random::nextBytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        }

        private fun meta(params: JsonObject): JsonObject? = params["_meta"] as? JsonObject

        /** 请求编号的键：字符串和数字分开（"1" 和 1 是两个编号）。 */
        private fun key(id: JsonElement): String = (id as? JsonPrimitive)?.let { if (it.isString) "s:${it.content}" else "n:${it.content}" } ?: id.toString()

        fun error(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }
    }
}
