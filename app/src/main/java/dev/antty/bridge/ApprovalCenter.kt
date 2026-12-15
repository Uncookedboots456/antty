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
 * - 第一版按**完整命令**记住，不做通配：批准一条只放行这一条，不会批准一个、放行一类。
 *   高风险操作（su、卸载等）永远不能记住，每次都问。规则组和通配留到以后。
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
            if (!value && globalGrants.isNotEmpty()) {
                globalGrants.clear()
                publishRemembered()
            }
        }

    enum class Decision { ALLOW_ONCE, ALLOW_SESSION, ALLOW_GLOBAL, DENY }

    sealed interface Outcome {
        data object Allowed : Outcome
        data class Denied(val reason: String) : Outcome
    }

    enum class Risk { NORMAL, HIGH }

    /**
     * 风险等级和原因。[reason] 是给 Agent 看的固定英文短语（例如 "Uninstall app"）；
     * [code] 是机器码（run_as_root、uninstall_app、delete_files、reboot_device、wipe_data、format、
     * raw_device_write、set_system_property、change_system_settings、manage_packages），界面按它查资源显示本地化的原因。
     */
    data class Assessment(val risk: Risk, val reason: String? = null, val code: String? = null) {
        /** 高风险不能记住，批准卡片上不出现「允许并记住」。 */
        val rememberable: Boolean get() = risk != Risk.HIGH
    }

    data class Pending(
        val id: Int,
        val sessionId: String,
        val target: String,
        val argv: List<String>,
        val assessment: Assessment,
        val createdAt: Long,
        val timeoutSec: Int,
    ) {
        val risk: Risk get() = assessment.risk
        val display: String get() = commandLine(target, argv)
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

    private val _pending = MutableStateFlow<List<Pending>>(emptyList())
    /** 界面订阅它来显示批准卡片（画布 01 屏）。 */
    val pending: StateFlow<List<Pending>> = _pending.asStateFlow()

    private val _remembered = MutableStateFlow(Remembered())
    /** 已记住的授权。变化时重写 ~/AGENTS.md，设置页的撤销列表也用它。 */
    val remembered: StateFlow<Remembered> = _remembered.asStateFlow()

    /** 已记住的授权快照：会话编号 → 命令；[global] 是全局记住的命令。 */
    data class Remembered(
        val sessions: Map<String, Set<String>> = emptyMap(),
        val global: Set<String> = emptySet(),
    )

    /** 已经记住的授权直接放行（返回 null）；否则发出一个新请求，返回它（还没有结果）。 */
    @Synchronized
    fun check(sessionId: String, target: String, argv: List<String>): Pending? {
        val assessment = classify(target, argv)
        val key = grantKey(target, argv)
        // 高风险永远不查记住的授权：就算以前记过（比如规则变严之前），也要重新问
        val global = allowGlobal && key in globalGrants
        if (assessment.rememberable && (global || sessionGrants[sessionId]?.contains(key) == true)) return null
        val p = Pending(nextId.getAndIncrement(), sessionId, target, argv, assessment, now(), timeoutSec)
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

    /** 界面上点了按钮。 */
    @Synchronized
    fun decide(id: Int, decision: Decision) {
        val p = _pending.value.firstOrNull { it.id == id } ?: return
        if (decision == Decision.DENY) {
            resolve(id, Outcome.Denied("user_denied"))
            return
        }
        // 高风险只能允许一次，界面不给「记住」按钮；这里再兜一次底
        if (p.assessment.rememberable) {
            val key = grantKey(p.target, p.argv)
            when (decision) {
                Decision.ALLOW_SESSION -> sessionGrants.getOrPut(p.sessionId) { mutableSetOf() } += key
                // 设置里没打开全局时，按「仅本会话」处理，不会悄悄变成全局
                Decision.ALLOW_GLOBAL ->
                    if (allowGlobal) globalGrants += key else sessionGrants.getOrPut(p.sessionId) { mutableSetOf() } += key
                else -> Unit
            }
            publishRemembered()
        }
        resolve(id, Outcome.Allowed)
    }

    /** 会话结束：它记住的授权一起作废，它还在等的请求按拒绝处理，没领取的结果丢掉。 */
    @Synchronized
    fun endSession(sessionId: String) {
        sessionGrants.remove(sessionId)
        publishRemembered()
        _pending.value.filter { it.sessionId == sessionId }.forEach { resolve(it.id, Outcome.Denied("session_ended")) }
        unclaimed.values.removeAll { it.sessionId == sessionId }
    }

    /** App 启动时恢复落盘的全局授权（[dev.antty.settings.BridgeConfig.globalGrants]）。没开全局时什么也不做。 */
    @Synchronized
    fun restoreGlobal(keys: Collection<String>) {
        if (!allowGlobal) return
        globalGrants += keys
        publishRemembered()
    }

    @Synchronized
    fun revoke(sessionId: String?, key: String) {
        if (sessionId == null) globalGrants -= key else sessionGrants[sessionId]?.remove(key)
        publishRemembered()
    }

    private fun publishRemembered() {
        _remembered.value = Remembered(
            sessions = sessionGrants.filterValues { it.isNotEmpty() }.mapValues { it.value.toSet() },
            global = globalGrants.toSet(),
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

        /** 把命令拼回一行，每个参数按 shell 规则加引号：`["a b"]` 和 `["a", "b"]` 不会拼成同一行。 */
        fun commandLine(target: String, argv: List<String>): String =
            (listOf(target) + argv).joinToString(" ") { HostExecutor.shellQuote(it) }

        /** 第一版的记住规则：完整命令，不做通配。 */
        fun grantKey(target: String, argv: List<String>): String = commandLine(target, argv)

        /** 高风险的原因：机器码 + 给 Agent 看的英文短语。 */
        private data class Why(val code: String, val reason: String)

        /** 出现这些词就算高风险。 */
        private val HIGH_RISK_WORDS = linkedMapOf(
            "uninstall" to Why("uninstall_app", "Uninstall app"),
            "rm" to Why("delete_files", "Delete files"),
            "reboot" to Why("reboot_device", "Reboot device"),
            "wipe" to Why("wipe_data", "Wipe data"),
            "format" to Why("format", "Format storage"),
            "dd" to Why("raw_device_write", "Write directly to a device"),
            "setprop" to Why("set_system_property", "Change system properties"),
            "settings" to Why("change_system_settings", "Change system settings"),
            "pm" to Why("manage_packages", "Manage packages"),
        )

        /**
         * 风险分级。这只是给批准卡片和 Agent 看的标签，以及「能不能记住」的依据，不是拦截：
         * 不管分成哪级，都要经过批准。所以这里宁可多标高风险。
         * 参数先按非单词字符切开：`adb shell "pm uninstall x"` 里的 pm 和 uninstall 也要认出来。
         */
        fun classify(target: String, argv: List<String>): Assessment {
            if (target == "su") return Assessment(Risk.HIGH, "Run as root", "run_as_root")
            val words = argv.flatMap { it.split(WORD_SEPARATOR) }.toSet()
            val hit = HIGH_RISK_WORDS.entries.firstOrNull { it.key in words }
            return if (hit != null) Assessment(Risk.HIGH, hit.value.reason, hit.value.code) else Assessment(Risk.NORMAL)
        }

        private val WORD_SEPARATOR = Regex("[^A-Za-z0-9_.-]+")
    }
}
