package dev.antty.bridge

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 环境里的 antty 命令和 App 之间的协议 v2：一行一个 JSON 请求，回复是若干行 JSON，最后一行是结果。
 * 结构参考 Mika（Apache-2.0）的 BridgeProtocol，按 antty 的审批模型改写。
 *
 * - antty 发请求时用 SCM_RIGHTS 把自己的 0 / 1 / 2 一起交过来，宿主上的命令直接读写它们
 *   （流式、二进制安全、没有长度上限），所以回复里没有输出，只有机器码和一段说明。
 * - 回复里给机器读的字段（[Reply.status]、[Reply.reason]、[Reply.riskCode]、[Reply.exit]）永远不翻译；
 *   [Reply.text] 是 App 生成的固定英文（见 [Replies]），antty 只管原样打印。
 * - 中途可能先来一行 `status = waiting`（要等人批准时，说一声在等哪个编号），antty 打印后接着读。
 * - CLI 和 App 一起发布，不兼容旧版本；[Request.v] 留着方便排查。
 *
 * 退出码（[Reply.exit] 就是 antty 该用的退出码，见画布 10 屏「Agent 视角」）：
 *   0..255 命令自己的退出码（status = done）
 *   75     已发出审批请求，还没有结果（EX_TEMPFAIL）
 *   77     被拒绝：用户拒绝或等待超时（EX_NOPERM）
 *   69     这个桥接不可用（EX_UNAVAILABLE），协议错误也用它
 *   64     用法错误（EX_USAGE），在发出审批请求之前就判断
 */
object BridgeProtocol {
    const val VERSION = 2
    const val MAX_REQUEST = 64 * 1024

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
 * - `run`：通过桥接执行，[target] 为 `su` 或 `adb`，[argv] 为参数；[wait] 为 true 时阻塞到有结果。
 *   [files] 是 antty 在环境里打开、跟在 0 / 1 / 2 后面一起交来的本地文件（`adb install / push / pull`），
 *   每项写明是 argv 里的哪个参数、读还是写；App 按自己的解析核对，对不上就拒绝
 * - `wait`：等待编号为 [id] 的审批请求，批准后在这次连接交来的 fd 上执行
 * - `doctor`：检查调用方所在的环境（只读，不要审批），结果在 [Reply.checks]
 */
@Serializable
data class Request(
    val v: Int = 1,
    val token: String,
    val method: String,
    val target: String? = null,
    val argv: List<String> = emptyList(),
    val wait: Boolean = false,
    val id: Int? = null,
    val files: List<FileArg> = emptyList(),
)

/**
 * 随请求交来的一个本地文件。`adb pull` 的文件是 antty 建的临时文件 [temp]（环境里的绝对路径），成功后改名成 [dest]：
 * 两个路径 App 只是记下，放进最后的回复（[Reply.tempFile]、[Reply.destFile]），好让之后的 `antty wait` 也能收尾。
 */
@Serializable
data class FileArg(val arg: Int, val mode: String, val temp: String? = null, val dest: String? = null)

/**
 * [status]：done / waiting（中途，不是结果）/ pending / denied / unavailable / usage / error。
 * [reason] 是机器码：denied 时 user_denied / timeout / session_ended / unknown_request，
 * unavailable、usage、error 时说明是哪一种（例如 no_host_su、su_args、bad_token）。
 * [risk] 是 read / normal / high，[riskCode] 见 [RiskRules]。
 */
@Serializable
data class Reply(
    val v: Int = BridgeProtocol.VERSION,
    val status: String,
    val exit: Int? = null,
    val id: Int? = null,
    val reason: String? = null,
    val risk: String? = null,
    val riskCode: String? = null,
    val timeoutSec: Int? = null,
    val text: String? = null,
    /**
     * `adb pull` 的收尾：status 是 done 且 exit 是 0 时 antty 把 [tempFile] 改名成 [destFile]，
     * 是别的结果（pending 除外）时删掉 [tempFile]。
     */
    val tempFile: String? = null,
    val destFile: String? = null,
    /** `doctor` 的逐项结果。 */
    val checks: List<dev.antty.sandbox.Doctor.Result>? = null,
)

/**
 * 生成回复和给终端、Agent 看的说明。说明固定英文，不跟 App 语言（见 CLAUDE.md「给 Agent 看的文字固定英文」）。
 * status 是 done 的说明 antty 打到标准输出，其余打到标准错误。
 */
object Replies {
    fun done(exit: Int, text: String? = null) = Reply(status = "done", exit = exit, text = text)

    fun info(text: String) = Reply(status = "done", exit = 0, text = text)

    fun doctor(text: String, checks: List<dev.antty.sandbox.Doctor.Result>) =
        Reply(status = "done", exit = dev.antty.sandbox.Doctor.exitCode(checks), text = text, checks = checks)

    /** 要等人批准时先发的一行（只在调用方会等的时候发）。 */
    fun waiting(p: ApprovalCenter.Pending) = Reply(
        status = "waiting", id = p.id,
        text = "[bridge] Waiting for your approval in antty (request #${p.id}, ${p.timeoutSec} s)...\n",
    )

    fun pending(p: ApprovalCenter.Pending): Reply {
        val risk = riskName(p.risk)
        val why = p.assessment.reason?.let { " ($it)" } ?: ""
        return Reply(
            status = "pending", exit = BridgeProtocol.EXIT_PENDING, id = p.id,
            risk = risk, riskCode = p.assessment.code, timeoutSec = p.timeoutSec,
            text = """
                |[bridge] User approval required · request #${p.id}
                |  Action: ${p.display}
                |  Risk:   $risk$why
                |  Status: user notified; denied automatically if not answered within ${p.timeoutSec} s
                |  Next:   antty wait ${p.id}   (or carry on with other work)
                |""".trimMargin(),
        )
    }

    fun denied(id: Int, reason: String): Reply {
        val text = when (reason) {
            "timeout" -> "[bridge] #$id denied: timed out waiting. You can request again once the user is back.\n"
            "user_denied" -> "[bridge] #$id denied: the user denied it. Do not retry the same action in another form.\n"
            "session_ended" -> "[bridge] #$id denied: the session that made the request has ended.\n"
            "unknown_request" -> "[bridge] #$id cannot be claimed: unknown number, already claimed, expired, or issued by another session.\n"
            "withdrawn" -> "[bridge] #$id was withdrawn by the caller before the user answered.\n"
            else -> "[bridge] #$id denied: $reason\n"
        }
        return Reply(status = "denied", exit = BridgeProtocol.EXIT_DENIED, id = id, reason = reason, text = text)
    }

    fun riskName(r: ApprovalCenter.Risk) = when (r) {
        ApprovalCenter.Risk.READ -> "read"
        ApprovalCenter.Risk.NORMAL -> "normal"
        ApprovalCenter.Risk.HIGH -> "high"
    }

    fun usage(code: String, message: String) =
        Reply(status = "usage", exit = BridgeProtocol.EXIT_USAGE, reason = code, text = "antty: $message\n")

    fun unavailable(code: String, message: String) =
        Reply(status = "unavailable", exit = BridgeProtocol.EXIT_UNAVAILABLE, reason = code, text = "[bridge] unavailable: $message\n")

    fun error(code: String): Reply {
        val what = when (code) {
            "bad_request" -> "malformed request"
            "bad_version" -> "protocol version mismatch between antty and the app (reinstall or restart the app)"
            "bad_token" -> "this session's bridge token is not valid (the session may have been closed)"
            "no_stdio" -> "standard input/output were not passed to the app"
            "file_mismatch" -> "antty and the app disagree about which local file this command uses (reinstall or restart the app)"
            else -> code.replace('_', ' ')
        }
        return Reply(status = "error", exit = BridgeProtocol.EXIT_UNAVAILABLE, reason = code, text = "[bridge] error: $what\n")
    }
}
