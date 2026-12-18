package dev.antty.bridge.mcp

import dev.antty.bridge.AdbFacade
import dev.antty.bridge.ApprovalCenter
import dev.antty.bridge.BridgeProtocol
import dev.antty.bridge.Facades
import dev.antty.bridge.Operation
import dev.antty.bridge.Parsed
import dev.antty.bridge.Replies
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * MCP 的工具（architecture.md 4.2）：定义、参数检查、和 CLI 走同一套门面 → 审批 → 执行。
 *
 * - 工具参数先拼成 CLI 的 argv 交给 [Facades.parse]：`android_shell` 和 `adb shell …`、`android_root` 和 `su -c '…'`
 *   解析出同一个 [Operation]，记住的授权、风险分级、批准卡片都一样。
 * - 环境路径（apk_path、local_path）只在会话所在环境的根文件系统里解析（[EnvPaths]）。
 * - 结果是 structuredContent（字段见 [OUTPUT_SCHEMA]）加一份同样的 JSON 文本；文字固定英文，机器码不翻译。
 * - 不用 elicitation 做批准：批准只能在 antty 的界面上点。
 */
class McpTools(
    private val approvals: ApprovalCenter,
    private val host: McpHost,
    private val now: () -> Long = System::currentTimeMillis,
    /** 等审批时多久发一次 notifications/progress（测试里调短）。 */
    private val progressMs: Long = PROGRESS_MS,
) {
    /** 工具调用的结果：[structured] 放进 structuredContent，[isError] 是 CallToolResult.isError。 */
    data class ToolResult(val structured: JsonObject, val isError: Boolean) {
        /** CallToolResult：structuredContent + 同一份 JSON 文本。 */
        fun toJson(): JsonObject = buildJsonObject {
            putJsonArray("content") {
                add(buildJsonObject { put("type", "text"); put("text", structured.toString()) })
            }
            put("structuredContent", structured)
            put("isError", isError)
        }

        val status: String get() = (structured["status"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    }

    /** 解析一次调用的结果。 */
    sealed interface Prepared {
        /** 不用审批、不用执行就有答案（用法错误、bridge_info、adb devices…）。 */
        data class Immediate(val result: ToolResult) : Prepared

        /** 已经记住的授权：直接执行。 */
        data class Ready(val op: Operation, val files: LocalFiles?) : Prepared

        /** 发出了审批请求（或 approval_wait 要等的请求）：等结果，批准了再执行。[waitMs] 是最多阻塞多久。 */
        data class Held(val id: Int, val waitMs: Long) : Prepared
    }

    /** 工具里的环境文件（环境路径，执行时再解析）：[input] 是 install / push 的源文件，[pullTo] 是 pull 的目标。 */
    data class LocalFiles(val input: String? = null, val pullTo: String? = null)

    /** 要审批的请求用到的环境文件，批准后执行时取（approval_wait、任务）。 */
    private class Job(val files: LocalFiles, val at: Long)

    private val jobs = ConcurrentHashMap<Int, Job>()

    /** MCP 发出的请求编号（接回同一张卡片时只认这些）。 */
    private val issued: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    fun list(): JsonArray = TOOLS

    /** 解析工具调用 [name]（参数 [args]），发出审批请求。未知工具抛 [UnknownTool]。 */
    fun prepare(sessionId: String, name: String, args: JsonObject): Prepared {
        val wait = waitMs(args)
        return when (name) {
            "bridge_info" -> Prepared.Immediate(info(sessionId))
            "approval_wait" -> {
                val id = intArg(args, "id") ?: return usage("missing_id", "approval_wait needs the integer id (the request_id of a pending result).")
                val p = approvals.find(id, sessionId) ?: return Prepared.Immediate(denied(id, "unknown_request"))
                // 用 antty 命令发出的 install / push / pull：本地文件在那条连接上，MCP 这边执行不了。在领取之前就说，不消耗请求
                if (p.op.file != null && !jobs.containsKey(id)) {
                    return Prepared.Immediate(
                        unavailable("file_elsewhere", "Request #$id was made with the antty command and its local file is held there. Run `antty wait $id` in a shell instead.", id),
                    )
                }
                Prepared.Held(id, wait)
            }
            "android_shell" -> {
                val cmd = strArg(args, "command") ?: return usage("missing_command", "android_shell needs command (a shell command line).")
                request(sessionId, "adb", listOf("shell", cmd), null, wait)
            }
            "android_root" -> {
                val cmd = strArg(args, "command") ?: return usage("missing_command", "android_root needs command (a shell command line).")
                request(sessionId, "su", listOf("-c", cmd), null, wait)
            }
            "android_install" -> {
                val apk = strArg(args, "apk_path") ?: return usage("missing_apk_path", "android_install needs apk_path (a file inside the environment).")
                val argv = listOf("install") + listOfNotNull("-r".takeIf { boolArg(args, "replace") }, "-g".takeIf { boolArg(args, "grant_all") }) + apk
                request(sessionId, "adb", argv, LocalFiles(input = apk), wait)
            }
            "android_push" -> {
                val local = strArg(args, "local_path") ?: return usage("missing_local_path", "android_push needs local_path (a file inside the environment).")
                val device = strArg(args, "device_path") ?: return usage("missing_device_path", "android_push needs device_path (where to put the file on the phone).")
                request(sessionId, "adb", listOf("push", local, device), LocalFiles(input = local), wait)
            }
            "android_pull" -> {
                val device = strArg(args, "device_path") ?: return usage("missing_device_path", "android_pull needs device_path (a file on the phone).")
                val local = strArg(args, "local_path") ?: return usage("missing_local_path", "android_pull needs local_path (where to put the file inside the environment).")
                request(sessionId, "adb", listOf("pull", device, local), LocalFiles(pullTo = local), wait)
            }
            else -> throw UnknownTool(name)
        }
    }

    class UnknownTool(val name: String) : Exception("unknown tool: $name")

    private fun request(sessionId: String, target: String, argv: List<String>, files: LocalFiles?, waitMs: Long): Prepared {
        val op = when (val parsed = Facades.parse(target, argv, host.device)) {
            is Parsed.Usage -> return usage(parsed.code, parsed.message)
            is Parsed.Local -> return Prepared.Immediate(done(parsed.exit, Captured.of(parsed.text), Captured.EMPTY))
            is Parsed.Op -> parsed.op
        }
        // 环境文件先检查一遍：不存在、是目录、在绑进来的目录里……在发出审批请求之前就是用法错误
        var size: Long? = null
        if (files != null) {
            val root = host.envRoot(sessionId) ?: return Prepared.Immediate(unavailable("no_environment", "This session's environment could not be found."))
            try {
                files.input?.let { size = Files.size(EnvPaths.readable(root, it)) }
                files.pullTo?.let { EnvPaths.pullTarget(root, it, EnvPaths.baseName(op.remote.orEmpty())) }
            } catch (e: EnvPaths.BadPath) {
                return usage(e.code, e.message.orEmpty())
            } catch (e: java.io.IOException) {
                return usage("bad_path", e.message ?: "cannot use this path")
            }
        }
        // 同一会话里一模一样的请求还在等（客户端超时取消后又调了一次）：接回那张卡片，不弹第二张
        // 只接 MCP 自己发出的：终端里有人正阻塞等着的同一条命令不能被 MCP 领走
        approvals.waitingFor(sessionId, op)?.let { p ->
            if (p.id in issued && (files == null || jobs[p.id]?.files == files)) return Prepared.Held(p.id, waitMs)
        }
        val pending = approvals.check(sessionId, op, size) ?: return Prepared.Ready(op, files)
        issued += pending.id
        if (issued.size > 512) issued.removeIf { approvals.find(it, sessionId) == null && !approvals.isWaiting(it) }
        if (files != null) park(pending.id, files)
        return Prepared.Held(pending.id, waitMs)
    }

    private fun park(id: Int, files: LocalFiles) {
        val t = now()
        val stale = (approvals.timeoutSec + 600) * 1000L
        jobs.entries.removeIf { t - it.value.at > stale }
        jobs[id] = Job(files, t)
    }

    /**
     * 等会话 [sessionId] 的请求 [id] 的结果，最多 [waitMs]。等不完返回 null（请求不消耗，之后还能 approval_wait）。
     * [tick] 每 10 秒调一次（发 notifications/progress），参数是已经等了多少秒。
     * 取消（notifications/cancelled）时也不消耗请求。
     */
    suspend fun awaitClaim(sessionId: String, id: Int, waitMs: Long, tick: (suspend (Int) -> Unit)? = null): ApprovalCenter.Claim? = coroutineScope {
        // claim 放在单独的协程里：withTimeoutOrNull 可能在 claim 刚拿到结果、还没返回时超时，结果就丢了。
        // 这样做，超时后先取消再看有没有拿到：claim 只有拿到结果的那一刻才领取，拿到了就一定记在 holder 里
        val holder = AtomicReference<ApprovalCenter.Claim?>()
        val claim = launch { holder.set(approvals.claim(id, sessionId)) }
        val ticker = tick?.let { t ->
            launch {
                var waited = 0
                while (true) {
                    delay(progressMs)
                    waited += (progressMs / 1000).toInt().coerceAtLeast(1)
                    t(waited)
                }
            }
        }
        withTimeoutOrNull(waitMs.coerceAtLeast(1)) { claim.join() }
        ticker?.cancel()
        if (holder.get() == null) {
            claim.cancel()
            claim.join()
        }
        holder.get()
    }

    /** 请求 [id] 还没有结果时的回复（让 Agent 调 approval_wait）。 */
    fun pendingResult(sessionId: String, id: Int): ToolResult {
        val p = approvals.find(id, sessionId) ?: return denied(id, "unknown_request")
        val left = ((p.createdAt + p.timeoutSec * 1000L - now()) / 1000).coerceAtLeast(0)
        return ToolResult(
            buildJsonObject {
                put("status", "pending")
                put("exit", BridgeProtocol.EXIT_PENDING)
                put("request_id", id)
                put("action", p.display)
                put("risk", Replies.riskName(p.risk))
                p.assessment.code?.let { put("risk_code", it) }
                p.assessment.reason?.let { put("risk_reason", it) }
                put("expires_in_seconds", left)
                put(
                    "message",
                    "User approval required (request #$id). The user has been notified and must approve it in the antty app; " +
                        "it is denied automatically if not answered within $left s. Call approval_wait with id=$id to get the result, or carry on with other work.",
                )
            },
            isError = false,
        )
    }

    /** 领取的结果：批准了就执行，拒绝了就回复原因。 */
    suspend fun finish(sessionId: String, id: Int, claim: ApprovalCenter.Claim): ToolResult = when (claim) {
        is ApprovalCenter.Claim.Denied -> denied(id, claim.reason).also { jobs.remove(id) }
        is ApprovalCenter.Claim.Run -> {
            val op = claim.request.op
            val files = jobs.remove(id)?.files
            if (op.file != null && files == null) {
                // 用 antty 命令发出的 install / push / pull：本地文件在那条连接上，MCP 这边拿不到
                unavailable("file_gone", "Request #$id was approved, but it was made with the antty command and its local file is held there. Run `antty wait $id` in a shell, or call the tool again.", id)
            } else {
                execute(sessionId, op, files, id)
            }
        }
    }

    /** 在宿主上执行 [op]（已批准或已记住）。 */
    suspend fun execute(sessionId: String, op: Operation, files: LocalFiles?, requestId: Int? = null): ToolResult {
        // 被取消了就不再起命令（宿主执行那边还会再查一次）
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (op.file == null) return fromExec(host.exec(op, ExecIo()), requestId)
        val root = host.envRoot(sessionId) ?: return unavailable("no_environment", "This session's environment could not be found.", requestId)
        return try {
            when (op.kind) {
                Operation.Kind.PULL -> pull(root, op, files?.pullTo ?: return unavailable("file_gone", "No local path recorded for this pull.", requestId), requestId)
                else -> {
                    val input = EnvPaths.readable(root, files?.input ?: return unavailable("file_gone", "No local file recorded for this request.", requestId))
                    fromExec(host.exec(op, ExecIo(root = root, stdinFile = input)), requestId)
                }
            }
        } catch (e: EnvPaths.BadPath) {
            unavailable(e.code, e.message.orEmpty(), requestId)
        } catch (e: java.io.IOException) {
            unavailable("file_error", e.message ?: "file error", requestId)
        }
    }

    /** pull：先写到目标旁边的隐藏临时文件，命令成功（退出码 0）才改名成目标，否则删掉；批准前不碰已有文件。 */
    private suspend fun pull(root: java.nio.file.Path, op: Operation, local: String, requestId: Int?): ToolResult {
        val target = EnvPaths.pullTarget(root, local, EnvPaths.baseName(op.remote.orEmpty()))
        val temp = target.resolveSibling(".${target.fileName}.antty-pull-mcp-${requestId ?: (now() % 1_000_000)}")
        try {
            val r = host.exec(op, ExecIo(root = root, stdoutFile = temp))
            if (r is ExecResult.Done && r.exit == 0) {
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (e: java.io.IOException) {
                    return done(1, Captured.EMPTY, Captured.of("cannot move the pulled file to $local: ${e.message}\n"), requestId)
                }
                return fromExec(r.copy(note = r.note?.let { "$it Saved to $local." }), requestId)
            }
            return fromExec(r, requestId)
        } finally {
            runCatching { if (Files.exists(temp, NOFOLLOW_LINKS)) Files.delete(temp) }
        }
    }

    private fun fromExec(r: ExecResult, requestId: Int?): ToolResult = when (r) {
        is ExecResult.Done -> done(r.exit, r.stdout, r.stderr, requestId, r.note)
        is ExecResult.Unavailable -> unavailable(r.code, r.message, requestId)
    }

    // ---------- 结果 ----------

    private fun done(exit: Int, stdout: Captured, stderr: Captured, requestId: Int? = null, note: String? = null): ToolResult {
        val notes = buildList {
            note?.let { add(it) }
            if (stdout.truncated) add("stdout was truncated to the first ${stdout.bytes.size} of ${stdout.total} bytes; redirect large output to a file on the phone (for example > /data/local/tmp/out.txt) and fetch it with android_pull.")
            if (stderr.truncated) add("stderr was truncated to the first ${stderr.bytes.size} of ${stderr.total} bytes.")
        }
        return ToolResult(
            buildJsonObject {
                put("status", "done")
                put("exit", exit)
                put("stdout", stdout.text())
                put("stderr", stderr.text())
                requestId?.let { put("request_id", it) }
                if (stdout.truncated) {
                    put("stdout_truncated", true)
                    put("stdout_bytes", stdout.total)
                }
                if (stderr.truncated) {
                    put("stderr_truncated", true)
                    put("stderr_bytes", stderr.total)
                }
                if (notes.isNotEmpty()) put("message", notes.joinToString(" "))
            },
            isError = false,
        )
    }

    fun denied(id: Int, reason: String): ToolResult = ToolResult(
        buildJsonObject {
            put("status", "denied")
            put("exit", BridgeProtocol.EXIT_DENIED)
            put("request_id", id)
            put("reason", reason)
            put("message", Replies.denied(id, reason).text.orEmpty().removePrefix("[bridge] ").trim())
        },
        isError = true,
    )

    fun unavailable(code: String, message: String, requestId: Int? = null): ToolResult = ToolResult(
        buildJsonObject {
            put("status", "unavailable")
            put("exit", BridgeProtocol.EXIT_UNAVAILABLE)
            requestId?.let { put("request_id", it) }
            put("reason", code)
            put("message", message)
        },
        isError = true,
    )

    private fun usage(code: String, message: String) = Prepared.Immediate(
        ToolResult(
            buildJsonObject {
                put("status", "usage")
                put("exit", BridgeProtocol.EXIT_USAGE)
                put("reason", code)
                put("message", message)
            },
            isError = true,
        ),
    )

    private fun info(sessionId: String): ToolResult {
        val r = approvals.remembered.value
        return ToolResult(
            buildJsonObject {
                put("status", "done")
                put("exit", 0)
                put("session", sessionId)
                put("privilege_sources", host.sources())
                putJsonObject("identities") {
                    put("android_root", "root (uid 0), high risk: asked every time")
                    put("android_shell", "shell (uid 2000); android_install, android_push and android_pull run as shell too")
                }
                put("approval_timeout_seconds", approvals.timeoutSec)
                put("global_grants_allowed", approvals.allowGlobal)
                put("user_language", host.userLanguage())
                putJsonObject("remembered") {
                    putJsonArray("session") { r.sessions[sessionId].orEmpty().sorted().forEach { add(JsonPrimitive(it)) } }
                    putJsonArray("session_prefixes") { r.sessionPrefixes[sessionId].orEmpty().sortedBy { it.key }.forEach { add(JsonPrimitive(it.display)) } }
                    putJsonArray("global") { r.global.sorted().forEach { add(JsonPrimitive(it)) } }
                    putJsonArray("global_prefixes") { r.globalPrefixes.sortedBy { it.key }.forEach { add(JsonPrimitive(it.display)) } }
                }
                put(
                    "message",
                    "Every call needs the user's approval in the antty app unless it matches a remembered grant. " +
                        "High-risk calls (android_root, android_install) cannot be remembered. Approval happens only in the antty app.",
                )
            },
            isError = false,
        )
    }

    // ---------- 参数 ----------

    private fun strArg(args: JsonObject, key: String): String? = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun intArg(args: JsonObject, key: String): Int? =
        (args[key] as? JsonPrimitive)?.let { p -> p.intOrNull ?: p.contentOrNull?.toIntOrNull() }

    private fun boolArg(args: JsonObject, key: String): Boolean = (args[key] as? JsonPrimitive)?.booleanOrNull ?: false

    /** wait_seconds：0–120，默认 45；超出范围夹到范围里。 */
    private fun waitMs(args: JsonObject): Long {
        val s = (args["wait_seconds"] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toDoubleOrNull()?.toLong() } ?: DEFAULT_WAIT_SEC
        return s.coerceIn(0, MAX_WAIT_SEC) * 1000
    }

    companion object {
        /** stdout、stderr 各留这么多字节。 */
        const val OUTPUT_LIMIT = 64 * 1024
        const val DEFAULT_WAIT_SEC = 45L
        const val MAX_WAIT_SEC = 120L
        const val PROGRESS_MS = 10_000L

        private fun schema(required: List<String>, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties", build)
            putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
            put("additionalProperties", false)
        }

        private fun kotlinx.serialization.json.JsonObjectBuilder.str(name: String, description: String) =
            putJsonObject(name) { put("type", "string"); put("description", description) }

        private fun kotlinx.serialization.json.JsonObjectBuilder.bool(name: String, description: String) =
            putJsonObject(name) { put("type", "boolean"); put("default", false); put("description", description) }

        private fun kotlinx.serialization.json.JsonObjectBuilder.waitSeconds() = putJsonObject("wait_seconds") {
            put("type", "integer")
            put("minimum", 0)
            put("maximum", MAX_WAIT_SEC)
            put("default", DEFAULT_WAIT_SEC)
            put("description", "How long to wait for the user's approval before returning status \"pending\" (0-120 s, default 45). Keep it below your client's tool timeout.")
        }

        /** 结果的结构（outputSchema）：所有工具共用。 */
        val OUTPUT_SCHEMA: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("status") {
                    put("type", "string")
                    putJsonArray("enum") { listOf("done", "pending", "denied", "unavailable", "usage").forEach { add(JsonPrimitive(it)) } }
                    put("description", "done: finished (see exit); pending: waiting for the user, call approval_wait; denied: the user denied it or it timed out; unavailable: no privilege source or the file is gone; usage: bad arguments, no approval was requested")
                }
                putJsonObject("exit") { put("type", "integer"); put("description", "The command's own exit code when done; 75 pending, 77 denied, 69 unavailable, 64 usage (same as the antty command)") }
                str("stdout", "Standard output (UTF-8, at most 64 KiB)")
                str("stderr", "Standard error (UTF-8, at most 64 KiB)")
                putJsonObject("stdout_truncated") { put("type", "boolean") }
                putJsonObject("stdout_bytes") { put("type", "integer"); put("description", "Total size of stdout when it was truncated") }
                putJsonObject("stderr_truncated") { put("type", "boolean") }
                putJsonObject("stderr_bytes") { put("type", "integer") }
                putJsonObject("request_id") { put("type", "integer"); put("description", "Approval request number; pass it to approval_wait") }
                str("action", "The normalized command shown to the user on the approval card")
                putJsonObject("risk") { put("type", "string"); putJsonArray("enum") { listOf("read", "normal", "high").forEach { add(JsonPrimitive(it)) } } }
                str("risk_code", "Stable machine code for the risk")
                str("risk_reason", "Why it is high risk, in English")
                putJsonObject("expires_in_seconds") { put("type", "integer"); put("description", "Seconds until a pending request is denied automatically") }
                str("reason", "Stable machine code: user_denied, timeout, session_ended, unknown_request, withdrawn, no_environment, file_gone, ...")
                str("message", "Explanation in English")
            }
            putJsonArray("required") { add(JsonPrimitive("status")); add(JsonPrimitive("exit")) }
        }

        private fun tool(
            name: String, title: String, description: String, input: JsonObject,
            readOnly: Boolean, destructive: Boolean, idempotent: Boolean, openWorld: Boolean,
        ): JsonElement = buildJsonObject {
            put("name", name)
            put("title", title)
            put("description", description)
            put("inputSchema", input)
            put("outputSchema", OUTPUT_SCHEMA)
            putJsonObject("annotations") {
                put("title", title)
                put("readOnlyHint", readOnly)
                put("destructiveHint", destructive)
                put("idempotentHint", idempotent)
                put("openWorldHint", openWorld)
            }
        }

        private const val APPROVAL = "Needs the user's approval in the antty app unless it matches a remembered grant; " +
            "if the user has not answered within wait_seconds the result has status \"pending\" and a request_id: call approval_wait with it. " +
            "If the user denies it (status \"denied\", exit 77), do not retry the same action in another form."

        /** 工具列表（名字、说明、输入输出照 architecture.md 4.2；注解照实写，只是提示）。 */
        val TOOLS: JsonArray = buildJsonArray {
            add(
                tool(
                    "android_shell", "Run a shell command on the phone",
                    "Run a command line with /system/bin/sh on this Android phone as the shell user (uid 2000), like `adb shell <command>`. $APPROVAL",
                    schema(listOf("command")) {
                        str("command", "Shell command line, for example `pm list packages -3` or `getprop ro.product.model`")
                        waitSeconds()
                    },
                    readOnly = false, destructive = true, idempotent = false, openWorld = true,
                ),
            )
            add(
                tool(
                    "android_root", "Run a command as root",
                    "Run a command line as root on this phone (`su -c '<command>'`; needs a rooted device or Shizuku running as root). High risk: the user is asked every time and it cannot be remembered. $APPROVAL",
                    schema(listOf("command")) {
                        str("command", "Shell command line run by the host's sh as root")
                        waitSeconds()
                    },
                    readOnly = false, destructive = true, idempotent = false, openWorld = true,
                ),
            )
            add(
                tool(
                    "android_install", "Install an APK",
                    "Install an APK file from the environment on this phone (like `adb install`). High risk: asked every time. $APPROVAL",
                    schema(listOf("apk_path")) {
                        str("apk_path", "Absolute path of the APK inside the environment (or starting with ~/)")
                        bool("replace", "Replace an installed app (-r)")
                        bool("grant_all", "Grant all runtime permissions listed in the manifest (-g)")
                        waitSeconds()
                    },
                    readOnly = false, destructive = true, idempotent = false, openWorld = false,
                ),
            )
            add(
                tool(
                    "android_push", "Copy a file to the phone",
                    "Copy one file from the environment to the phone as the shell user (like `adb push`). Single files only. $APPROVAL",
                    schema(listOf("local_path", "device_path")) {
                        str("local_path", "Absolute path of the file inside the environment (or starting with ~/)")
                        str("device_path", "Destination on the phone, for example /sdcard/Download/ or /data/local/tmp/x")
                        waitSeconds()
                    },
                    readOnly = false, destructive = true, idempotent = true, openWorld = false,
                ),
            )
            add(
                tool(
                    "android_pull", "Copy a file from the phone",
                    "Copy one file from the phone into the environment as the shell user (like `adb pull`). The local file appears only when the copy succeeds. $APPROVAL",
                    schema(listOf("device_path", "local_path")) {
                        str("device_path", "File on the phone")
                        str("local_path", "Absolute destination inside the environment (an existing directory or a file path; or starting with ~/)")
                        waitSeconds()
                    },
                    readOnly = false, destructive = true, idempotent = true, openWorld = false,
                ),
            )
            add(
                tool(
                    "approval_wait", "Wait for an approval",
                    "Wait for the result of a pending request (the request_id of a \"pending\" result), like `antty wait`. " +
                        "When the user approves, the command runs and its result is returned. If it is still pending after wait_seconds, " +
                        "status is \"pending\" again and you can call approval_wait once more; an interrupted wait does not use up the request. " +
                        "The approval itself happens only in the antty app.",
                    schema(listOf("id")) {
                        putJsonObject("id") { put("type", "integer"); put("description", "request_id from a pending result") }
                        waitSeconds()
                    },
                    readOnly = false, destructive = true, idempotent = false, openWorld = true,
                ),
            )
            add(
                tool(
                    "bridge_info", "Bridge status",
                    "Show the privilege sources and identities available, the approval timeout, the grants remembered for this session and globally, and the user's language. No approval needed.",
                    schema(emptyList()) {},
                    readOnly = true, destructive = false, idempotent = true, openWorld = false,
                ),
            )
        }
    }
}
