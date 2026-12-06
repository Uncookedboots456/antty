package dev.antty.bridge

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 审批通过后，在宿主（Android）一侧真正执行桥接命令。
 *
 * - `su`：调用宿主的 su（Magisk / KernelSU 等），su 管理器自己还会再弹一次授权，这是第二道门。
 * - `adb`：第一版还没有实现。计划参考 Mika 的 cap/phone/shell/adb（内置 adb 客户端 + 无线调试配对），
 *   用 shell 身份跑一个助手进程，再通过它执行。
 */
class HostExecutor(private val timeoutSec: Long = 600) {

    sealed interface Result {
        data class Done(val exit: Int, val stdout: String, val stderr: String) : Result
        data class Unavailable(val message: String) : Result
    }

    fun run(target: String, argv: List<String>): Result = when (target) {
        "su" -> runSu(argv)
        "adb" -> Result.Unavailable(
            "adb 桥接还没有实现（第一版只有 su 桥接）。下一步：无线调试配对 + shell 身份的助手进程。",
        )
        else -> Result.Unavailable("unknown bridge: $target")
    }

    private fun runSu(argv: List<String>): Result {
        // `su` 不带参数是想开交互式 root shell：桥接不提供这个，环境里也不应该出现真 root 的长驻 shell
        if (argv.isEmpty()) return Result.Unavailable("不支持交互式 su。请用 su -c '命令' 或 antty su <命令>。")
        val command = if (argv.first() == "-c") argv.drop(1).joinToString(" ") else argv.joinToString(" ") { shellQuote(it) }
        val proc = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(false).start()
        } catch (e: IOException) {
            return Result.Unavailable("宿主上没有可用的 su（设备未 Root，或 su 管理器拒绝了 antty）。")
        }
        proc.outputStream.close()
        var out = ""
        var err = ""
        val t1 = thread { out = readLimited(proc.inputStream) }
        val t2 = thread { err = readLimited(proc.errorStream) }
        if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            t1.join(); t2.join()
            return Result.Done(124, out, err + "\n[antty] 超时，已终止\n")
        }
        t1.join(); t2.join()
        return Result.Done(proc.exitValue(), out, err)
    }

    /** 最多保留 [BridgeProtocol.MAX_OUTPUT] 字节；超出的部分照样读掉丢弃，避免子进程卡在写管道上。 */
    private fun readLimited(input: InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            val keep = minOf(n, BridgeProtocol.MAX_OUTPUT - out.size())
            if (keep > 0) out.write(chunk, 0, keep)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        fun shellQuote(s: String): String =
            if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "-_./=:@%+," }) s
            else "'" + s.replace("'", "'\\''") + "'"
    }
}
