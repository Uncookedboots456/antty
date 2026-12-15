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

    /**
     * 执行前检查用法，不合法时返回给人看的说明。必须在发出审批请求之前调用：
     * 不让用户批准一条执行不了、或者执行出来和卡片上写的不一样的命令。
     */
    fun validate(target: String, argv: List<String>): String? = when (target) {
        "su" -> when {
            // 交互式 root shell：桥接不提供，环境里也不应该出现真 root 的长驻 shell
            argv.isEmpty() -> "Interactive su is not supported. Use su -c 'command' or antty su <command>."
            // 真 su 的 -c 只吃一个参数。多出来的参数如果拼进命令，`su -c ls '; reboot'` 就会变成 `ls ; reboot`
            argv[0] == "-c" && argv.size != 2 -> "su -c takes exactly one argument: quote the whole command, for example su -c 'id; whoami'."
            argv[0] != "-c" && argv[0].startsWith("-") -> "Only two forms are supported: su -c 'command' or su command args... (options such as ${argv[0]} are not supported)."
            else -> null
        }
        else -> null
    }

    fun run(target: String, argv: List<String>): Result = when (target) {
        "su" -> runSu(argv)
        "adb" -> Result.Unavailable(
            "The adb bridge is not implemented yet (only su is available).",
        )
        else -> Result.Unavailable("unknown bridge: $target")
    }

    private fun runSu(argv: List<String>): Result {
        validate("su", argv)?.let { return Result.Unavailable(it) }
        // -c 的参数原样交给宿主 shell；其他写法每个参数加引号，执行的就是批准卡片上显示的那条命令
        val command = if (argv[0] == "-c") argv[1] else argv.joinToString(" ") { shellQuote(it) }
        val proc = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(false).start()
        } catch (e: IOException) {
            return Result.Unavailable("No usable su on the host (the device is not rooted, or the su manager refused antty).")
        }
        proc.outputStream.close()
        var out = ""
        var err = ""
        val t1 = thread { out = readLimited(proc.inputStream) }
        val t2 = thread { err = readLimited(proc.errorStream) }
        if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            t1.join(); t2.join()
            return Result.Done(124, out, err + "\n[antty] timed out, terminated\n")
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
