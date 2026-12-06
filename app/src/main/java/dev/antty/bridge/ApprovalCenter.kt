package dev.antty.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 审批中心。规则都是这轮设计里定下的：
 *
 * - 像 sudo 一样一视同仁：桥接分不清命令是用户敲的还是 Agent 调的，也不去分，一律要批准。
 * - 「允许并记住」默认只记在当前会话里，会话结束就作废。
 * - 记住为「全局」是危险项，[allowGlobal] 默认关闭，只能在设置里手动打开。
 * - 等待超时一律拒绝，并把原因告诉调用方（画布 06 屏）。
 * - 第一版按「调用了哪个桥接 + 命令的前两个词」粗分，以后细化成规则组和单条规则。
 */
class ApprovalCenter(
    private val scope: CoroutineScope,
    var timeoutSec: Int = DEFAULT_TIMEOUT_SEC,
    var allowGlobal: Boolean = false,
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class Decision { ALLOW_ONCE, ALLOW_SESSION, ALLOW_GLOBAL, DENY }

    sealed interface Outcome {
        data object Allowed : Outcome
        data class Denied(val reason: String) : Outcome
    }

    data class Pending(
        val id: Int,
        val sessionId: String,
        val target: String,
        val argv: List<String>,
        val risk: Risk,
        val createdAt: Long,
        val timeoutSec: Int,
    ) {
        val display: String get() = (listOf(target) + argv).joinToString(" ")
    }

    enum class Risk { NORMAL, HIGH }

    private val nextId = AtomicInteger(1)
    private val waiters = mutableMapOf<Int, CompletableDeferred<Outcome>>()
    private val timeouts = mutableMapOf<Int, Job>()
    private val sessionGrants = mutableMapOf<String, MutableSet<String>>()
    private val globalGrants = mutableSetOf<String>()
    /** 已处理完的结果，留着给晚来的 `antty wait`；只保留最近 [KEEP_RESULTS] 个。 */
    private val results = object : LinkedHashMap<Int, Outcome>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Outcome>?) = size > KEEP_RESULTS
    }

    private val _pending = MutableStateFlow<List<Pending>>(emptyList())
    /** 界面订阅它来显示批准卡片（画布 01 屏）。 */
    val pending: StateFlow<List<Pending>> = _pending.asStateFlow()

    /** 已经记住的授权直接放行；否则发出一个新请求，返回它（还没有结果）。 */
    @Synchronized
    fun check(sessionId: String, target: String, argv: List<String>): Pending? {
        val key = grantKey(target, argv)
        if (key in globalGrants || sessionGrants[sessionId]?.contains(key) == true) return null
        val p = Pending(nextId.getAndIncrement(), sessionId, target, argv, classify(target, argv), now(), timeoutSec)
        waiters[p.id] = CompletableDeferred()
        _pending.update { it + p }
        timeouts[p.id] = scope.launch {
            delay(p.timeoutSec * 1000L)
            resolve(p.id, Outcome.Denied("timeout"))
        }
        return p
    }

    /**
     * 等待请求 [id] 的结果。已经有结果的直接返回：Agent 先拿到「待批准」，用户在它调用 `antty wait` 之前
     * 就点了允许，结果不能丢。编号不存在（错误编号，或结果太旧已被清掉）时视为拒绝。
     */
    suspend fun await(id: Int): Outcome {
        val w = synchronized(this) { waiters[id] ?: results[id]?.let { return it } } ?: return Outcome.Denied("unknown_request")
        return w.await()
    }

    /** 界面上点了按钮。 */
    @Synchronized
    fun decide(id: Int, decision: Decision) {
        val p = _pending.value.firstOrNull { it.id == id } ?: return
        val key = grantKey(p.target, p.argv)
        when (decision) {
            Decision.ALLOW_ONCE -> Unit
            Decision.ALLOW_SESSION -> sessionGrants.getOrPut(p.sessionId) { mutableSetOf() } += key
            // 设置里没打开全局时，按「仅本会话」处理，不会悄悄变成全局
            Decision.ALLOW_GLOBAL ->
                if (allowGlobal) globalGrants += key else sessionGrants.getOrPut(p.sessionId) { mutableSetOf() } += key
            Decision.DENY -> {
                resolve(id, Outcome.Denied("user_denied"))
                return
            }
        }
        resolve(id, Outcome.Allowed)
    }

    /** 会话结束：它记住的授权一起作废，它还在等的请求按拒绝处理。 */
    @Synchronized
    fun endSession(sessionId: String) {
        sessionGrants.remove(sessionId)
        _pending.value.filter { it.sessionId == sessionId }.forEach { resolve(it.id, Outcome.Denied("session_ended")) }
    }

    /** 已记住的授权，给设置页的撤销列表用。 */
    @Synchronized
    fun grants(): Map<String, Set<String>> = sessionGrants.mapValues { it.value.toSet() } + ("*global*" to globalGrants.toSet())

    @Synchronized
    fun revoke(sessionId: String?, key: String) {
        if (sessionId == null) globalGrants -= key else sessionGrants[sessionId]?.remove(key)
    }

    @Synchronized
    private fun resolve(id: Int, outcome: Outcome) {
        timeouts.remove(id)?.cancel()
        _pending.update { list -> list.filterNot { it.id == id } }
        val w = waiters.remove(id) ?: return
        results[id] = outcome
        w.complete(outcome)
    }

    companion object {
        const val DEFAULT_TIMEOUT_SEC = 300
        const val KEEP_RESULTS = 256

        /** 第一版的粗规则：桥接名 + 前两个参数。`adb shell pm list packages` 记成 `adb shell pm`。 */
        fun grantKey(target: String, argv: List<String>): String = (listOf(target) + argv.take(2)).joinToString(" ")

        private val HIGH_RISK_WORDS = listOf("uninstall", "rm", "reboot", "settings", "wipe", "format", "dd", "setprop", "pm")

        fun classify(target: String, argv: List<String>): Risk = when {
            target == "su" -> Risk.HIGH
            argv.any { a -> HIGH_RISK_WORDS.any { a == it } } -> Risk.HIGH
            else -> Risk.NORMAL
        }
    }
}
