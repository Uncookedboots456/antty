package dev.antty.bridge.mcp

import dev.antty.bridge.ApprovalCenter
import dev.antty.bridge.ApprovalCenter.Decision
import dev.antty.bridge.Operation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class McpServerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val approvals = ApprovalCenter(scope, timeoutSec = 30)

    /** 假的宿主：记下执行了什么，按种类给输出。 */
    private inner class FakeHost : McpHost {
        lateinit var root: Path
        val ran = mutableListOf<Operation>()
        var stdinSeen: String? = null
        var output: Captured? = null
        var exit = 0
        var execDelayMs = 0L

        override fun envRoot(sessionId: String): Path? = if (sessionId == SESSION) root else null
        override fun sources() = "shizuku: ready (uid 2000)"
        override fun userLanguage() = "zh-Hans"

        @Volatile var execStarted = false
        @Volatile var execCancelled = false

        override suspend fun exec(op: Operation, io: ExecIo): ExecResult {
            execStarted = true
            try {
                if (execDelayMs > 0) delay(execDelayMs)
            } catch (e: kotlinx.coroutines.CancellationException) {
                execCancelled = true
                throw e
            }
            synchronized(ran) { ran += op }
            io.stdinFile?.let { stdinSeen = String(Files.readAllBytes(it)) }
            io.stdoutFile?.let { Files.write(it, "PULLED".toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW) }
            return ExecResult.Done(exit, output ?: Captured.of("out:${op.command ?: op.display}\n"), Captured.EMPTY)
        }
    }

    private val host = FakeHost()
    private val server = McpServer(approvals, host, scope, serverVersion = "test", progressMs = 200)
    private val outbox = Channel<JsonObject>(Channel.UNLIMITED)
    @Volatile private var session: String? = SESSION
    private val conn = server.connect(sessionOf = { session }, send = { outbox.trySend(Json.parseToJsonElement(it).jsonObject) })

    @After fun tearDown() = scope.cancel()

    private fun setupRoot(): Path {
        val root = tmp.newFolder("rootfs").toPath()
        Files.createDirectories(root.resolve("root"))
        Files.createDirectories(root.resolve("tmp"))
        host.root = root
        return root
    }

    private var nextId = 1

    private val modernMeta = """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientInfo":{"name":"t","version":"1"},"io.modelcontextprotocol/clientCapabilities":{}}"""
    private val taskMeta = """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{"extensions":{"io.modelcontextprotocol/tasks":{}}}}"""

    private fun send(method: String, params: String = "{$modernMeta}", id: Int = nextId++): Int {
        conn.receive("""{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}""")
        return id
    }

    private fun call(tool: String, args: String, meta: String = modernMeta, id: Int = nextId++): Int =
        send("tools/call", """{"name":"$tool","arguments":$args,$meta}""", id)

    private suspend fun next(ms: Long = 5000): JsonObject = withTimeout(ms) { outbox.receive() }

    /** 等编号 [id] 的回复（跳过进度通知）。 */
    private suspend fun response(id: Int, ms: Long = 5000): JsonObject = withTimeout(ms) {
        while (true) {
            val m = outbox.receive()
            if (m["id"]?.jsonPrimitive?.content == id.toString()) return@withTimeout m
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    private fun JsonObject.result() = this["result"]!!.jsonObject
    private fun JsonObject.structured() = result()["structuredContent"]!!.jsonObject
    private fun JsonObject.errorCode() = this["error"]!!.jsonObject["code"]!!.jsonPrimitive.int
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    // ---------- JSON-RPC 分帧与错误码 ----------

    @Test fun framingErrors() = runBlocking {
        conn.receive("{not json")
        next().let { assertEquals(-32700, it.errorCode()); assertEquals("null", it["id"].toString()) }
        conn.receive("""[{"jsonrpc":"2.0","id":1,"method":"ping"}]""")
        assertEquals(-32600, next().errorCode())
        val unknown = send("foo/bar")
        response(unknown).let { assertEquals(-32601, it.errorCode()) }
        // modern 请求缺 _meta 的版本：-32602
        val noMeta = send("tools/list", "{}")
        assertEquals(-32602, response(noMeta).errorCode())
        // 缺 clientCapabilities 也是 -32602
        val noCaps = send("tools/list", """{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28"}}""")
        assertEquals(-32602, response(noCaps).errorCode())
        // 不认识的版本：-32022，列出支持的版本
        val old = send("tools/list", """{"_meta":{"io.modelcontextprotocol/protocolVersion":"1900-01-01","io.modelcontextprotocol/clientCapabilities":{}}}""")
        response(old).let {
            assertEquals(-32022, it.errorCode())
            val supported = it["error"]!!.jsonObject["data"]!!.jsonObject["supported"]!!.jsonArray.map { v -> v.jsonPrimitive.content }
            assertTrue(supported.containsAll(listOf("2026-07-28", "2025-11-25", "2025-06-18")))
        }
        // 通知不回复
        conn.receive("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        // 客户端发来的回复也不回复
        conn.receive("""{"jsonrpc":"2.0","id":99,"result":{}}""")
        assertNull(withTimeoutOrNull(300) { outbox.receive() })
        // 会话关掉后：应用错误码，不再执行
        session = null
        val gone = send("tools/list")
        assertEquals(McpServer.SESSION_CLOSED, response(gone).errorCode())
    }

    // ---------- 两种握手 ----------

    @Test fun modernDiscover() = runBlocking {
        val id = send("server/discover")
        val r = response(id).result()
        assertEquals("complete", r.str("resultType"))
        assertEquals("2026-07-28", r["supportedVersions"]!!.jsonArray.first().jsonPrimitive.content)
        assertNotNull(r["capabilities"]!!.jsonObject["tools"])
        assertNotNull(r["capabilities"]!!.jsonObject["extensions"]!!.jsonObject[McpServer.TASKS_EXTENSION])
        assertEquals("antty", r["_meta"]!!.jsonObject[McpServer.SERVER_INFO]!!.jsonObject.str("name"))
        assertTrue(r.str("instructions")!!.contains("approval_wait"))
    }

    @Test fun legacyInitialize() = runBlocking {
        val id = send("initialize", """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"old","version":"1"}}""")
        val r = response(id).result()
        assertEquals("2025-06-18", r.str("protocolVersion"))
        assertEquals("antty", r["serverInfo"]!!.jsonObject.str("name"))
        assertNull(r["resultType"])
        conn.receive("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        // 握手之后不带 _meta 的请求按老版本处理，结果不带 resultType
        val list = send("tools/list", "{}")
        val lr = response(list).result()
        assertNull(lr["resultType"])
        assertEquals(7, lr["tools"]!!.jsonArray.size)
        // 不认识的老版本：回我们最新的老版本
        val c2 = server.connect({ SESSION }, { outbox.trySend(Json.parseToJsonElement(it).jsonObject) })
        c2.receive("""{"jsonrpc":"2.0","id":500,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{}}}""")
        assertEquals("2025-11-25", response(500).result().str("protocolVersion"))
    }

    // ---------- tools/list ----------

    @Test fun toolListShape() = runBlocking {
        val r = response(send("tools/list")).result()
        val tools = r["tools"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("android_shell", "android_root", "android_install", "android_push", "android_pull", "approval_wait", "bridge_info"),
            tools.map { it.str("name") },
        )
        for (t in tools) {
            assertEquals("object", t["inputSchema"]!!.jsonObject.str("type"))
            assertEquals("object", t["outputSchema"]!!.jsonObject.str("type"))
            assertNotNull(t["annotations"]!!.jsonObject["destructiveHint"])
            assertTrue(t.str("description")!!.isNotBlank())
        }
        val shell = tools.first { it.str("name") == "android_shell" }
        assertEquals(listOf("command"), shell["inputSchema"]!!.jsonObject["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        val wait = shell["inputSchema"]!!.jsonObject["properties"]!!.jsonObject["wait_seconds"]!!.jsonObject
        assertEquals(45, wait["default"]!!.jsonPrimitive.int)
        assertEquals(120, wait["maximum"]!!.jsonPrimitive.int)
        assertTrue(tools.first { it.str("name") == "bridge_info" }["annotations"]!!.jsonObject["readOnlyHint"]!!.jsonPrimitive.boolean)
        assertTrue(tools.first { it.str("name") == "android_root" }["annotations"]!!.jsonObject["destructiveHint"]!!.jsonPrimitive.boolean)
    }

    // ---------- tools/call：pending → approval_wait ----------

    @Test fun pendingThenApprovalWait() = runBlocking {
        val id = call("android_shell", """{"command":"id","wait_seconds":0}""")
        val pending = response(id)
        val s = pending.structured()
        assertEquals("pending", s.str("status"))
        assertEquals(75, s["exit"]!!.jsonPrimitive.int)
        assertEquals("adb shell id", s.str("action"))
        assertFalse(pending.result()["isError"]!!.jsonPrimitive.boolean)
        assertTrue(s["expires_in_seconds"]!!.jsonPrimitive.int in 1..30)
        // 同一份 JSON 文本
        assertEquals(s, Json.parseToJsonElement(pending.result()["content"]!!.jsonArray[0].jsonObject.str("text")!!))
        val rid = s["request_id"]!!.jsonPrimitive.int
        // 卡片和 CLI 的是同一条：adb shell id
        assertEquals("adb shell id", approvals.pending.value.single().display)
        approvals.decide(rid, Decision.ALLOW_ONCE)
        val done = response(call("approval_wait", """{"id":$rid,"wait_seconds":5}""")).structured()
        assertEquals("done", done.str("status"))
        assertEquals(0, done["exit"]!!.jsonPrimitive.int)
        assertEquals("out:id\n", done.str("stdout"))
        assertEquals(rid, done["request_id"]!!.jsonPrimitive.int)
        // 只能领取一次
        val again = response(call("approval_wait", """{"id":$rid,"wait_seconds":0}""")).structured()
        assertEquals("denied", again.str("status"))
        assertEquals("unknown_request", again.str("reason"))
    }

    @Test fun waitingCallSendsProgressAndRunsWhenApproved() = runBlocking {
        val id = send("tools/call", """{"name":"android_shell","arguments":{"command":"getprop ro.product.model","wait_seconds":10},"_meta":{"progressToken":"p1","io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}""")
        val progress = next()
        assertEquals("notifications/progress", progress.str("method"))
        assertEquals("p1", progress["params"]!!.jsonObject.str("progressToken"))
        val rid = approvals.pending.value.single().id
        approvals.decide(rid, Decision.ALLOW_ONCE)
        val done = response(id).structured()
        assertEquals("done", done.str("status"))
        assertEquals("out:getprop ro.product.model\n", done.str("stdout"))
    }

    @Test fun deniedIs77() = runBlocking {
        val s = response(call("android_root", """{"command":"id","wait_seconds":0}""")).structured()
        assertEquals("high", s.str("risk"))
        val rid = s["request_id"]!!.jsonPrimitive.int
        assertEquals("su -c id", approvals.pending.value.single().display)
        approvals.decide(rid, Decision.DENY)
        val r = response(call("approval_wait", """{"id":$rid}"""))
        val d = r.structured()
        assertEquals("denied", d.str("status"))
        assertEquals(77, d["exit"]!!.jsonPrimitive.int)
        assertEquals("user_denied", d.str("reason"))
        assertTrue(r.result()["isError"]!!.jsonPrimitive.boolean)
        assertTrue(host.ran.isEmpty())
    }

    @Test fun cancelledDoesNotConsumeTheRequest() = runBlocking {
        val id = call("android_shell", """{"command":"touch /sdcard/x","wait_seconds":60}""")
        delay(200)
        val rid = approvals.pending.value.single().id
        conn.receive("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":$id,"reason":"timeout"}}""")
        conn.idle()
        // 被取消的请求不回复
        assertNull(withTimeoutOrNull(300) { outbox.receive() })
        // 请求还在：卡片还在；再调一次同样的工具接回同一张卡片，不弹第二张
        assertNotNull(approvals.find(rid, SESSION))
        val again = response(call("android_shell", """{"command":"touch /sdcard/x","wait_seconds":0}""")).structured()
        assertEquals(rid, again["request_id"]!!.jsonPrimitive.int)
        assertEquals(1, approvals.pending.value.size)
        approvals.decide(rid, Decision.ALLOW_ONCE)
        assertEquals("done", response(call("approval_wait", """{"id":$rid}""")).structured().str("status"))
    }

    @Test fun doesNotReattachToTerminalRequests() = runBlocking {
        // 终端里有人在等同一条命令：MCP 另发一张卡片，不领走终端那张
        val cli = approvals.check(SESSION, (dev.antty.bridge.Facades.parse("adb", listOf("shell", "id")) as dev.antty.bridge.Parsed.Op).op)!!
        val s = response(call("android_shell", """{"command":"id","wait_seconds":0}""")).structured()
        assertTrue(s["request_id"]!!.jsonPrimitive.int != cli.id)
        assertEquals(2, approvals.pending.value.size)
    }

    @Test fun rememberedRunsImmediately() = runBlocking {
        val rid = response(call("android_shell", """{"command":"getprop ro.product.model","wait_seconds":0}""")).structured()["request_id"]!!.jsonPrimitive.int
        approvals.decide(rid, Decision.ALLOW_SESSION)
        response(call("approval_wait", """{"id":$rid}"""))
        // 记住了：同一条（和 CLI 的 adb shell getprop ro.product.model 一样）直接执行
        val s = response(call("android_shell", """{"command":"getprop ro.product.model"}""")).structured()
        assertEquals("done", s.str("status"))
        assertNull(s["request_id"])
        assertTrue(approvals.pending.value.isEmpty())
    }

    @Test fun usageErrorsNeedNoApproval() = runBlocking {
        val s = response(call("android_shell", """{"command":"   "}""")).structured()
        assertEquals("usage", s.str("status"))
        assertEquals(64, s["exit"]!!.jsonPrimitive.int)
        val missing = response(call("android_root", "{}")).structured()
        assertEquals("missing_command", missing.str("reason"))
        assertEquals(-32602, response(call("no_such_tool", "{}")).errorCode())
        assertTrue(approvals.pending.value.isEmpty())
    }

    @Test fun bridgeInfo() = runBlocking {
        val s = response(call("bridge_info", "{}")).structured()
        assertEquals("zh-Hans", s.str("user_language"))
        assertEquals(30, s["approval_timeout_seconds"]!!.jsonPrimitive.int)
        assertTrue(s.str("privilege_sources")!!.contains("shizuku"))
        assertTrue(s["remembered"]!!.jsonObject["session"] is JsonArray)
    }

    // ---------- tasks ----------

    @Test fun taskCompletes() = runBlocking {
        val created = response(call("android_shell", """{"command":"id"}""", meta = taskMeta)).result()
        assertEquals("task", created.str("resultType"))
        assertEquals("working", created.str("status"))
        assertEquals(2000, created["pollIntervalMs"]!!.jsonPrimitive.int)
        assertTrue(created["ttlMs"]!!.jsonPrimitive.content.toLong() in 1..30_000)
        val taskId = created.str("taskId")!!
        val get = """{"taskId":"$taskId",$modernMeta}"""
        assertEquals("working", response(send("tasks/get", get)).result().str("status"))
        approvals.decide(approvals.pending.value.single().id, Decision.ALLOW_ONCE)
        val final = poll(get, "completed")
        val result = final["result"]!!.jsonObject
        assertEquals("done", result["structuredContent"]!!.jsonObject.str("status"))
        assertEquals("out:id\n", result["structuredContent"]!!.jsonObject.str("stdout"))
        assertEquals("complete", final.str("resultType"))
    }

    @Test fun taskFailsWhenDenied() = runBlocking {
        val taskId = response(call("android_root", """{"command":"reboot"}""", meta = taskMeta)).result().str("taskId")!!
        approvals.decide(approvals.pending.value.single().id, Decision.DENY)
        val final = poll("""{"taskId":"$taskId",$modernMeta}""", "failed")
        val err = final["error"]!!.jsonObject
        assertEquals(McpServer.APPROVAL_DENIED, err["code"]!!.jsonPrimitive.int)
        assertEquals(77, err["data"]!!.jsonObject["exit"]!!.jsonPrimitive.int)
        assertTrue(host.ran.isEmpty())
    }

    @Test fun taskCancelWithdrawsTheCard() = runBlocking {
        val taskId = response(call("android_shell", """{"command":"id"}""", meta = taskMeta)).result().str("taskId")!!
        val rid = approvals.pending.value.single().id
        val c = response(send("tasks/cancel", """{"taskId":"$taskId",$modernMeta}""")).result()
        assertEquals("complete", c.str("resultType"))
        // 卡片消失，请求按 withdrawn 拒绝
        assertTrue(approvals.pending.value.isEmpty())
        poll("""{"taskId":"$taskId",$modernMeta}""", "cancelled")
        assertNull(approvals.find(rid, SESSION)?.takeIf { approvals.isWaiting(rid) })
        // 别的会话看不到这个任务
        val other = server.connect({ "s2" }, { outbox.trySend(Json.parseToJsonElement(it).jsonObject) })
        other.receive("""{"jsonrpc":"2.0","id":700,"method":"tasks/get","params":{"taskId":"$taskId",$modernMeta}}""")
        assertEquals(-32602, response(700).errorCode())
    }

    @Test fun noTaskWithoutTheCapability() = runBlocking {
        // 没声明 tasks 扩展：照常阻塞 / pending，不返回任务
        val r = response(call("android_shell", """{"command":"id","wait_seconds":0}""")).result()
        assertEquals("complete", r.str("resultType"))
        assertEquals("pending", r["structuredContent"]!!.jsonObject.str("status"))
    }

    private suspend fun until(what: String, cond: () -> Boolean) {
        repeat(100) {
            if (cond()) return
            delay(50)
        }
        error("never: $what")
    }

    @Test fun sessionEndStopsRunningTask() = runBlocking {
        // 审查发现：任务在 McpServer 的 scope 里跑，会话关掉后批准的命令曾一直跑下去
        host.execDelayMs = 60_000
        val taskId = response(call("android_shell", """{"command":"logcat"}""", meta = taskMeta)).result().str("taskId")!!
        approvals.decide(approvals.pending.value.single().id, Decision.ALLOW_ONCE)
        until("exec started") { host.execStarted }
        server.endSession(SESSION)
        until("exec cancelled") { host.execCancelled }
        assertTrue(host.ran.isEmpty())
        // 任务删掉了
        assertEquals(-32602, response(send("tasks/get", """{"taskId":"$taskId",$modernMeta}""")).errorCode())
    }

    @Test fun sessionEndStopsRunningCall() = runBlocking {
        host.execDelayMs = 60_000
        call("android_shell", """{"command":"logcat","wait_seconds":30}""")
        until("card") { approvals.pending.value.isNotEmpty() }
        approvals.decide(approvals.pending.value.single().id, Decision.ALLOW_ONCE)
        until("exec started") { host.execStarted }
        server.endSession(SESSION)
        until("exec cancelled") { host.execCancelled }
        conn.idle()
    }

    @Test fun taskCancelWhileRunningIsReportedByTheTask() = runBlocking {
        host.execDelayMs = 60_000
        val taskId = response(call("android_shell", """{"command":"logcat"}""", meta = taskMeta)).result().str("taskId")!!
        approvals.decide(approvals.pending.value.single().id, Decision.ALLOW_ONCE)
        until("exec started") { host.execStarted }
        response(send("tasks/cancel", """{"taskId":"$taskId",$modernMeta}"""))
        val final = poll("""{"taskId":"$taskId",$modernMeta}""", "cancelled")
        assertTrue(final.str("statusMessage")!!.contains("while running"))
        assertTrue(host.execCancelled)
    }

    @Test fun cancelledBeforeSpawnDoesNotRun() = runBlocking {
        // 审查发现：领取之后、起命令之前到达的取消，命令照样会起一下
        val op = (dev.antty.bridge.Facades.parse("adb", listOf("shell", "id")) as dev.antty.bridge.Parsed.Op).op
        val j = scope.launch {
            coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            server.tools.execute(SESSION, op, null)
        }
        j.join()
        assertTrue(j.isCancelled)
        assertFalse(host.execStarted)
    }

    private suspend fun poll(get: String, want: String): JsonObject {
        repeat(50) {
            val r = response(send("tasks/get", get)).result()
            if (r.str("status") == want) return r
            delay(100)
        }
        error("task never reached $want")
    }

    // ---------- 环境路径 ----------

    @Test fun installAndPushUseFilesInsideTheRoot() = runBlocking {
        val root = setupRoot()
        Files.write(root.resolve("root/app.apk"), "APK".toByteArray())
        val s = response(call("android_install", """{"apk_path":"~/app.apk","replace":true,"wait_seconds":0}""")).structured()
        assertEquals("pending", s.str("status"))
        assertEquals("adb install -r '~/app.apk'", s.str("action"))
        approvals.decide(s["request_id"]!!.jsonPrimitive.int, Decision.ALLOW_ONCE)
        val d = response(call("approval_wait", """{"id":${s["request_id"]!!.jsonPrimitive.int}}""")).structured()
        assertEquals("done", d.str("status"))
        assertEquals("APK", host.stdinSeen)
        assertEquals(Operation.Kind.INSTALL, host.ran.single().kind)
    }

    @Test fun pathsDoNotEscapeTheRoot() = runBlocking {
        val root = setupRoot()
        val outside = tmp.newFile("secret.txt").also { it.writeText("SECRET") }
        // 指向宿主绝对路径的链接：在根里解析，找不到
        Files.createSymbolicLink(root.resolve("root/link"), outside.toPath())
        val viaLink = response(call("android_push", """{"local_path":"/root/link","device_path":"/sdcard/x"}""")).structured()
        assertEquals("usage", viaLink.str("status"))
        assertEquals("no_such_file", viaLink.str("reason"))
        // .. 到根为止
        val dots = response(call("android_push", """{"local_path":"/../../${outside.name}","device_path":"/sdcard/x"}""")).structured()
        assertEquals("no_such_file", dots.str("reason"))
        // 相对路径、绑进来的目录都拒绝
        assertEquals("relative_path", response(call("android_push", """{"local_path":"a.txt","device_path":"/sdcard/x"}""")).structured().str("reason"))
        assertEquals("bound_path", response(call("android_push", """{"local_path":"/proc/self/environ","device_path":"/sdcard/x"}""")).structured().str("reason"))
        assertEquals("bound_path", response(call("android_pull", """{"device_path":"/sdcard/x","local_path":"/.antty/AGENTS.md"}""")).structured().str("reason"))
        // 目录不是文件
        assertEquals("not_a_file", response(call("android_push", """{"local_path":"/tmp","device_path":"/sdcard/x"}""")).structured().str("reason"))
        assertTrue(approvals.pending.value.isEmpty())
        assertEquals("SECRET", outside.readText())
    }

    @Test fun pullWritesOnlyOnSuccess() = runBlocking {
        val root = setupRoot()
        // 目标是已有目录：用设备上的文件名
        val s = response(call("android_pull", """{"device_path":"/sdcard/Download/a.png","local_path":"/root","wait_seconds":0}""")).structured()
        val rid = s["request_id"]!!.jsonPrimitive.int
        approvals.decide(rid, Decision.ALLOW_ONCE)
        val d = response(call("approval_wait", """{"id":$rid}""")).structured()
        assertEquals("done", d.str("status"))
        assertEquals("PULLED", String(Files.readAllBytes(root.resolve("root/a.png"))))
        // 失败时不留临时文件、不碰已有的目标
        Files.write(root.resolve("tmp/b.txt"), "OLD".toByteArray())
        host.exit = 1
        val s2 = response(call("android_pull", """{"device_path":"/sdcard/b.txt","local_path":"/tmp/b.txt","wait_seconds":0}""")).structured()
        approvals.decide(s2["request_id"]!!.jsonPrimitive.int, Decision.ALLOW_ONCE)
        val d2 = response(call("approval_wait", """{"id":${s2["request_id"]!!.jsonPrimitive.int}}""")).structured()
        assertEquals(1, d2["exit"]!!.jsonPrimitive.int)
        assertEquals("OLD", String(Files.readAllBytes(root.resolve("tmp/b.txt"))))
        assertEquals(listOf("b.txt"), File(root.toFile(), "tmp").list()!!.toList())
        // 目标是指向宿主的链接：改名换掉的是链接本身，宿主文件不动
        val outside = tmp.newFile("host.txt").also { it.writeText("HOST") }
        Files.createSymbolicLink(root.resolve("tmp/c.txt"), outside.toPath())
        host.exit = 0
        val s3 = response(call("android_pull", """{"device_path":"/sdcard/c.txt","local_path":"/tmp/c.txt","wait_seconds":0}""")).structured()
        approvals.decide(s3["request_id"]!!.jsonPrimitive.int, Decision.ALLOW_ONCE)
        response(call("approval_wait", """{"id":${s3["request_id"]!!.jsonPrimitive.int}}"""))
        assertEquals("HOST", outside.readText())
        assertFalse(Files.isSymbolicLink(root.resolve("tmp/c.txt")))
        assertEquals("PULLED", String(Files.readAllBytes(root.resolve("tmp/c.txt"))))
    }

    @Test fun envPathsNormalize() {
        assertEquals("/root/a", EnvPaths.normalize("~/a"))
        assertEquals("/root", EnvPaths.normalize("~"))
        assertEquals("/b", EnvPaths.normalize("/a/../../b"))
        assertEquals("/root/.config/x", EnvPaths.normalize("/root/.config/x"))
        assertTrue(runCatching { EnvPaths.normalize("/root/.config/antty/settings.json") }.isFailure)
        assertTrue(runCatching { EnvPaths.normalize("/dev/../proc/1/mem") }.isFailure)
    }

    // ---------- 64 KiB 截断 ----------

    @Test fun stdoutIsTruncatedAt64KiB() = runBlocking {
        val buf = CaptureBuffer(McpTools.OUTPUT_LIMIT)
        val chunk = ByteArray(10_000) { 'x'.code.toByte() }
        repeat(10) { buf.write(chunk, 0, chunk.size) }
        host.output = buf.result()
        assertEquals(65536, host.output!!.bytes.size)
        assertEquals(100_000L, host.output!!.total)
        val rid = response(call("android_shell", """{"command":"cat big","wait_seconds":0}""")).structured()["request_id"]!!.jsonPrimitive.int
        approvals.decide(rid, Decision.ALLOW_ONCE)
        val d = response(call("approval_wait", """{"id":$rid}""")).structured()
        assertEquals(65536, d.str("stdout")!!.length)
        assertTrue(d["stdout_truncated"]!!.jsonPrimitive.boolean)
        assertEquals(100_000, d["stdout_bytes"]!!.jsonPrimitive.int)
        assertTrue(d.str("message")!!.contains("android_pull"))
    }

    companion object {
        const val SESSION = "s1"
    }
}
