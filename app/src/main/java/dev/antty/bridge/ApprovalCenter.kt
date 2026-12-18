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
 * 审批中心。规则都是设计讨论里定下的：
 *
 * - 像 sudo 一样一视同仁：桥接分不清命令是用户敲的还是 Agent 调的，也不去分，一律要批准。
 * - 「允许并记住」默认只记在当前会话里，会话结束就作废。
 * - 记住为「全局」是危险项，[allowGlobal] 默认关闭，只能在设置里手动打开。
 * - 等待超时一律拒绝，并把原因告诉调用方（画布 06 屏）。
 * - 默认按**完整命令**记住：批准一条只放行这一条。「完整命令」是解析后的 [Operation.display]：
 *   `adb shell a b` 和 `adb shell "a b"` 是同一条。
 * - 前缀规则（[PrefixRule]，architecture.md 2.7）：只限简单的 adb shell 命令、普通或只读风险、前缀至少到子命令；
 *   卡片上满足条件时才出现「所有 … 」。
 * - 高风险操作（su、卸载等）永远不能记住，每次都问；记过的规则也不放行高风险命令。
 *
 * 一个请求从发出到执行：[check] 发出 → 界面 [decide] → 调用方 [claim] 领取结果。
 * 批准后的命令只能被领取一次（「允许一次」就是一次），也只能由发出它的会话领取。
 */
class ApprovalCenter(
    private val scope: CoroutineScope,
    /** 新请求的等待超时；改了只影响之后发出的请求。由设置页（[dev.antty.settings.BridgeConfig]）设置。 */
    @Volatile var timeoutSec: Int = DEFAULT_TIMEOUT_SEC,
    allowGlobal: Boolean = false,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /**
     * 允许记成「全局」。危险项，默认关闭，只能在设置里打开。
     * 关掉时已有的全局授权一起作废：不能关了开关、授权却还在生效。
     */
    var allowGlobal: Boolean = allowGlobal
        @Synchronized get
        @Synchronized set(value) {
            field = value
            if (!value && (globalGrants.isNotEmpty() || globalPrefixes.isNotEmpty())) {
                globalGrants.clear()
                globalPrefixes.clear()
                publishRemembered()
            }
        }

    enum class Decision { ALLOW_ONCE, ALLOW_SESSION, ALLOW_GLOBAL, DENY }

    sealed interface Outcome {
        data object Allowed : Outcome
        data class Denied(val reason: String) : Outcome
    }

    /** READ：只读（查表认出来的，例如 `pm list`、`settings get`）；只是标签，照样要批准。 */
    enum class Risk { READ, NORMAL, HIGH }

    /**
     * 风险等级和原因。[reason] 是给 Agent 看的固定英文短语（例如 "Uninstall app"）；
     * [code] 是机器码（见 [RiskRules]），界面按 `approval_risk_<code>` 查资源显示本地化的原因。
     */
    data class Assessment(val risk: Risk, val reason: String? = null, val code: String? = null) {
        /** 高风险不能记住，批准卡片上不出现「允许并记住」。 */
        val rememberable: Boolean get() = risk != Risk.HIGH
    }

    data class Pending(
        val id: Int,
        val sessionId: String,
        val op: Operation,
        val assessment: Assessment,
        val createdAt: Long,
        val timeoutSec: Int,
        /** 卡片上能提供的前缀规则；null 表示只能精确记住（或者根本不能记住）。 */
        val prefix: PrefixRule? = null,
        /** install / push 交来的本地文件大小（字节），卡片的操作摘要用。 */
        val fileSize: Long? = null,
    ) {
        val risk: Risk get() = assessment.risk
        val target: String get() = op.target
        val display: String get() = op.display
    }

    /** [claim] 的结果：可以执行 [request]，或者被拒绝。 */
    sealed interface Claim {
        data class Run(val request: Pending) : Claim
        data class Denied(val reason: String) : Claim
    }

    private val nextId = AtomicInteger(1)
    private val waiters = mutableMapOf<Int, CompletableDeferred<Outcome>>()
    private val timeouts = mutableMapOf<Int, Job>()

    /**
     * 还没被领取的请求（等待中或已有结果）。领取后移除，所以同一个批准不会执行两次。
     * 一直没人领取的旧请求按先后淘汰，只留最近 [KEEP_RESULTS] 个；被淘汰的再来领取按拒绝处理。
     */
    private val unclaimed = object : LinkedHashMap<Int, Pending>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Pending>?) = size > KEEP_RESULTS
    }
    /** 已处理完的结果，留着给晚来的 `antty wait`；和 [unclaimed] 一样只留最近的。 */
    private val results = object : LinkedHashMap<Int, Outcome>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Outcome>?) = size > KEEP_RESULTS
    }

    private val sessionGrants = mutableMapOf<String, MutableSet<String>>()
    private val globalGrants = mutableSetOf<String>()
    private val sessionPrefixes = mutableMapOf<String, MutableSet<PrefixRule>>()
    private val globalPrefixes = mutableSetOf<PrefixRule>()

    private val _pending = MutableStateFlow<List<Pending>>(emptyList())
    /** 界面订阅它来显示批准卡片（画布 01 屏）。 */
    val pending: StateFlow<List<Pending>> = _pending.asStateFlow()

    private val _remembered = MutableStateFlow(Remembered())
    /** 已记住的授权。变化时重写 ~/AGENTS.md，设置页的撤销列表也用它。 */
    val remembered: StateFlow<Remembered> = _remembered.asStateFlow()

    /**
     * 已记住的授权快照：会话编号 → 命令；[global] 是全局记住的命令。
     * 前缀规则单独两份（[sessionPrefixes]、[globalPrefixes]），和精确的分开存，不会把一条精确命令误读成前缀。
     */
    data class Remembered(
        val sessions: Map<String, Set<String>> = emptyMap(),
        val global: Set<String> = emptySet(),
        val sessionPrefixes: Map<String, Set<PrefixRule>> = emptyMap(),
        val globalPrefixes: Set<PrefixRule> = emptySet(),
    )

    /** 已经记住的授权直接放行（返回 null）；否则发出一个新请求，返回它（还没有结果）。 */
    @Synchronized
    fun check(sessionId: String, op: Operation, fileSize: Long? = null): Pending? {
        val assessment = RiskRules.classify(op)
        // 高风险永远不查记住的授权：就算以前记过（比如规则变严之前），也要重新问
        if (assessment.rememberable && isRemembered(sessionId, op, assessment)) return null
        val p = Pending(
            nextId.getAndIncrement(), sessionId, op, assessment, now(), timeoutSec,
            prefix = PrefixRule.offer(op, assessment), fileSize = fileSize,
        )
        waiters[p.id] = CompletableDeferred()
        unclaimed[p.id] = p
        _pending.update { it + p }
        timeouts[p.id] = scope.launch {
            delay(p.timeoutSec * 1000L)
            resolve(p.id, Outcome.Denied("timeout"))
        }
        return p
    }

    /**
     * 会话 [sessionId] 领取请求 [id] 的结果，还没有结果就等。
     *
     * - 已经有结果的直接返回：Agent 先拿到「待批准」，用户在它调用 `antty wait` 之前就点了允许，结果不能丢。
     * - 不是这个会话发出的请求、已经领取过的、编号不存在或太旧被清掉的，一律当作不存在（不透露别的会话的请求）。
     * - 等待可以取消（调用方断开、被 Ctrl-C、Agent 的工具超时），取消不会消耗请求，之后还能再 `antty wait`。
     *   只有拿到结果的那一刻才领取，两个调用方同时等同一个请求时只有一个能领到。
     */
    suspend fun claim(id: Int, sessionId: String): Claim {
        val waiter = synchronized(this) {
            val p = unclaimed[id]
            if (p == null || p.sessionId != sessionId) return Claim.Denied("unknown_request")
            waiters[id] // 已经有结果时为 null
        }
        waiter?.await()
        synchronized(this) {
            val p = unclaimed[id]
            if (p == null || p.sessionId != sessionId) return Claim.Denied("unknown_request")
            val outcome = results[id] ?: return Claim.Denied("unknown_request")
            unclaimed.remove(id)
            return when (outcome) {
                Outcome.Allowed -> Claim.Run(p)
                is Outcome.Denied -> Claim.Denied(outcome.reason)
            }
        }
    }

    /**
     * 会话 [sessionId] 的请求 [id]，还没被领取（等待中或已有结果）时返回它，否则 null。
     * 不消耗请求，MCP 的 `approval_wait` 等不完时用它算剩余时间。
     */
    @Synchronized
    fun find(id: Int, sessionId: String): Pending? = unclaimed[id]?.takeIf { it.sessionId == sessionId }

    /**
     * 会话 [sessionId] 还在等人批准的、和 [op] 完全相同的请求（MCP 用：客户端超时取消后再调一次同样的工具，
     * 接回原来那张卡片，不再弹第二张）。
     */
    @Synchronized
    fun waitingFor(sessionId: String, op: Operation): Pending? =
        _pending.value.firstOrNull { it.sessionId == sessionId && it.op == op && waiters.containsKey(it.id) }

    /** 请求 [id] 还在等人批准（卡片还在）。 */
    @Synchronized
    fun isWaiting(id: Int): Boolean = waiters.containsKey(id)

    /**
     * 发出请求的会话撤回还在等的请求（MCP 的 `tasks/cancel`）：卡片消失，按拒绝处理（reason = withdrawn）。
     * 已经有结果的不动，返回 false。
     */
    @Synchronized
    fun withdraw(id: Int, sessionId: String): Boolean {
        val p = unclaimed[id] ?: return false
        if (p.sessionId != sessionId || !waiters.containsKey(id)) return false
        resolve(id, Outcome.Denied("withdrawn"))
        return true
    }

    private fun isRemembered(sessionId: String, op: Operation, assessment: Assessment): Boolean {
        val key = grantKey(op)
        if (allowGlobal && key in globalGrants) return true
        if (sessionGrants[sessionId]?.contains(key) == true) return true
        val prefixes = sessionPrefixes[sessionId].orEmpty() + if (allowGlobal) globalPrefixes else emptySet()
        return prefixes.any { it.matches(op, assessment.risk) }
    }

    /**
     * 界面上点了按钮。[prefix] 为 true 时记住卡片上提供的前缀规则（[Pending.prefix]）；
     * 这个请求没有提供前缀时按精确命令记住，不会自己造一条前缀。
     */
    @Synchronized
    fun decide(id: Int, decision: Decision, prefix: Boolean = false) {
        val p = _pending.value.firstOrNull { it.id == id } ?: return
        if (decision == Decision.DENY) {
            resolve(id, Outcome.Denied("user_denied"))
            return
        }
        // 高风险只能允许一次，界面不给「记住」按钮；这里再兜一次底
        if (p.assessment.rememberable && decision != Decision.ALLOW_ONCE) {
            // 设置里没打开全局时，按「仅本会话」处理，不会悄悄变成全局
            val global = decision == Decision.ALLOW_GLOBAL && allowGlobal
            val rule = p.prefix?.takeIf { prefix }
            when {
                rule != null && global -> addRule(globalPrefixes, rule)
                rule != null -> addRule(sessionPrefixes.getOrPut(p.sessionId) { mutableSetOf() }, rule)
                global -> globalGrants += grantKey(p.op)
                else -> sessionGrants.getOrPut(p.sessionId) { mutableSetOf() } += grantKey(p.op)
            }
            publishRemembered()
        }
        resolve(id, Outcome.Allowed)
    }

    /** 同一个前缀只留一条：已有不限只读的就不再加只读的，加不限只读的时换掉只读的。 */
    private fun addRule(set: MutableSet<PrefixRule>, rule: PrefixRule) {
        val same = set.filter { it.key == rule.key }
        if (same.any { !it.readOnly }) return
        set -= same.toSet()
        set += rule
    }

    /** 会话结束：它记住的授权一起作废，它还在等的请求按拒绝处理，没领取的结果丢掉。 */
    @Synchronized
    fun endSession(sessionId: String) {
        sessionGrants.remove(sessionId)
        sessionPrefixes.remove(sessionId)
        publishRemembered()
        _pending.value.filter { it.sessionId == sessionId }.forEach { resolve(it.id, Outcome.Denied("session_ended")) }
        unclaimed.values.removeAll { it.sessionId == sessionId }
    }

    /** App 启动时恢复落盘的全局授权（[dev.antty.settings.BridgeConfig.globalGrants]）。没开全局时什么也不做。 */
    @Synchronized
    fun restoreGlobal(keys: Collection<String>, prefixes: Collection<PrefixRule> = emptyList()) {
        if (!allowGlobal) return
        globalGrants += keys
        prefixes.forEach { addRule(globalPrefixes, it) }
        publishRemembered()
    }

    @Synchronized
    fun revoke(sessionId: String?, key: String) {
        if (sessionId == null) globalGrants -= key else sessionGrants[sessionId]?.remove(key)
        publishRemembered()
    }

    /** 撤销一条前缀规则（[sessionId] 为 null 是全局的）。 */
    @Synchronized
    fun revokePrefix(sessionId: String?, rule: PrefixRule) {
        if (sessionId == null) globalPrefixes.removeAll { it.key == rule.key } else sessionPrefixes[sessionId]?.removeAll { it.key == rule.key }
        publishRemembered()
    }

    private fun publishRemembered() {
        _remembered.value = Remembered(
            sessions = sessionGrants.filterValues { it.isNotEmpty() }.mapValues { it.value.toSet() },
            global = globalGrants.toSet(),
            sessionPrefixes = sessionPrefixes.filterValues { it.isNotEmpty() }.mapValues { it.value.toSet() },
            globalPrefixes = globalPrefixes.toSet(),
        )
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

        /** 记住规则：解析后的完整命令（精确匹配）。 */
        fun grantKey(op: Operation): String = op.display
    }
}
