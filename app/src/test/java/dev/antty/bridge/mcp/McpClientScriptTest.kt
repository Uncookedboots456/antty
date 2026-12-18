package dev.antty.bridge.mcp

import dev.antty.bridge.ApprovalCenter
import dev.antty.bridge.Operation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 端到端：tools/mcp/mcp-client.py（以后真机上用的那个客户端）对着 JVM 里的 [McpServer] 跑一遍，
 * 一个协程扮演用户，卡片出现就点「允许一次」。桌面上没有 python3 时跳过。
 */
class McpClientScriptTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val approvals = ApprovalCenter(scope, timeoutSec = 30)

    @After fun tearDown() = scope.cancel()

    private val host = object : McpHost {
        override fun envRoot(sessionId: String): Path? = null
        override suspend fun exec(op: Operation, io: ExecIo): ExecResult =
            ExecResult.Done(0, Captured.of("ran: ${op.display}\n"), Captured.EMPTY)
    }

    private fun script(): File? = listOf(File("../tools/mcp/mcp-client.py"), File("tools/mcp/mcp-client.py")).firstOrNull { it.isFile }

    private fun run(vararg args: String): Pair<Int, List<String>> {
        val py = script()
        assumeTrue("mcp-client.py not found", py != null)
        assumeTrue("python3 not available", runCatching { ProcessBuilder("python3", "--version").start().waitFor() == 0 }.getOrDefault(false))
        val server = McpServer(approvals, host, scope, serverVersion = "test")
        val proc = ProcessBuilder(listOf("python3", py!!.path, "--stdio", "--wait", "5") + args)
            .redirectError(File("/dev/null")).start()
        val toClient = proc.outputStream.bufferedWriter()
        val conn = server.connect({ "s1" }, { line -> synchronized(toClient) { toClient.write(line); toClient.newLine(); toClient.flush() } })
        // 扮演用户：卡片一出现就允许一次
        val user = scope.launch {
            while (true) {
                approvals.pending.value.forEach { approvals.decide(it.id, ApprovalCenter.Decision.ALLOW_ONCE) }
                delay(200)
            }
        }
        val lines = mutableListOf<String>()
        val reader = thread {
            proc.inputStream.bufferedReader().forEachLine { l ->
                synchronized(lines) { lines += l }
                conn.receive(l)
            }
        }
        val finished = proc.waitFor(60, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        reader.join(5000)
        user.cancel()
        runBlocking { conn.close() }
        return (if (finished) proc.exitValue() else -1) to synchronized(lines) { lines.toList() }
    }

    private fun summary(lines: List<String>) = Json.parseToJsonElement(lines.last()).jsonObject

    @Test fun modern() {
        val (code, lines) = run("--shell", "id", "--root")
        assertEquals(0, code)
        val s = summary(lines)
        assertEquals("2026-07-28", s["supportedVersions"]!!.jsonArray.first().jsonPrimitive.content)
        assertEquals(7, s["tools"]!!.jsonArray.size)
        assertEquals("ran: adb shell id\n", s["android_shell"]!!.jsonObject["stdout"]!!.jsonPrimitive.content)
        assertEquals("ran: su -c id\n", s["android_root"]!!.jsonObject["stdout"]!!.jsonPrimitive.content)
    }

    @Test fun legacy() {
        val (code, lines) = run("--legacy")
        assertEquals(0, code)
        assertEquals("2025-11-25", summary(lines)["protocolVersion"]!!.jsonPrimitive.content)
    }

    @Test fun tasks() {
        val (code, lines) = run("--tasks", "--shell", "getprop ro.product.model")
        assertEquals(0, code)
        assertEquals("done", summary(lines)["android_shell"]!!.jsonObject["status"]!!.jsonPrimitive.content)
    }
}
