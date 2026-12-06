package dev.antty.bridge

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 环境里的 antty 命令和 App 之间的协议：一行一个 JSON 请求，一行一个 JSON 回复。
 * 结构参考 Mika（Apache-2.0）的 BridgeProtocol，按 antty 的审批模型改写。
 *
 * 退出码约定（antty 命令照此退出，见画布 10 屏「Agent 视角」）：
 *   0..255 命令自己的退出码（status = done）
 *   75     已发出审批请求，还没有结果（EX_TEMPFAIL）
 *   77     被拒绝：用户拒绝或等待超时（EX_NOPERM）
 *   69     这个桥接不可用（EX_UNAVAILABLE）
 *   64     用法错误（EX_USAGE），在发出审批请求之前就判断
 */
object BridgeProtocol {
    const val MAX_REQUEST = 64 * 1024
    const val MAX_OUTPUT = 1 shl 20

    const val EXIT_PENDING = 75
    const val EXIT_DENIED = 77
    const val EXIT_UNAVAILABLE = 69
    const val EXIT_USAGE = 64

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    fun decode(line: String): Request? = runCatching { json.decodeFromString(Request.serializer(), line) }.getOrNull()
    fun encode(reply: Reply): String = json.encodeToString(Reply.serializer(), reply)
}

/**
 * [method]：
 * - `info`：环境和桥接状态
 * - `run`：通过桥接执行，[target] 为 `su` 或 `adb`，[argv] 为参数；[wait] 为 true 时阻塞到有结果
 * - `wait`：等待编号为 [id] 的审批请求
 */
@Serializable
data class Request(
    val token: String,
    val method: String,
    val target: String? = null,
    val argv: List<String> = emptyList(),
    val wait: Boolean = false,
    val id: Int? = null,
)

/**
 * [status]：done / pending / denied / unavailable / usage / error。
 * [risk] 是 normal / high，[riskReason] 是给人和 Agent 看的风险原因（例如「卸载应用」）。
 */
@Serializable
data class Reply(
    val status: String,
    val exit: Int? = null,
    val stdout: String? = null,
    val stderr: String? = null,
    val id: Int? = null,
    val risk: String? = null,
    val riskReason: String? = null,
    val timeoutSec: Int? = null,
    val reason: String? = null,
    val message: String? = null,
) {
    companion object {
        fun error(reason: String) = Reply(status = "error", reason = reason)
        fun unavailable(message: String) = Reply(status = "unavailable", message = message)
        fun usage(message: String) = Reply(status = "usage", message = message)
    }
}
