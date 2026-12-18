package dev.antty.bridge

import dev.antty.bridge.ApprovalCenter.Risk

/**
 * 前缀规则（architecture.md 2.7，2026-12-14 定）：「所有 `adb shell pm list packages …`」。
 *
 * 只开放在能证明安全的地方：
 * - 只限 `adb shell` / `adb exec-out` 的**简单命令**（[RiskRules.simpleWords]：每段只含 shellQuote 的免引号字符、第一段不含 `=`），
 *   出现 `;` `|` `$` 引号等任何元字符就只能精确记住；
 * - 前缀至少到子命令（[RiskRules.prefixDepth]：pm 2 段、cmd 3 段…），不在命令表里的命令和 sh / env / toybox 这类外壳不能记成前缀；
 * - 只有普通或只读风险能记；高风险永远不能记住，匹配时也重新分级，高风险照样每次都问；
 * - 从只读命令记下的前缀（[readOnly]）只放行同样是只读的命令：`wm size` 记成前缀不会顺带放行 `wm size 100x100`。
 *
 * 匹配用解析后的 [Operation]（`adb shell a b` 和 `adb shell "a b"` 是同一条），不用原始 argv。
 * [key] 是不带省略号的规范写法，例如 `adb shell pm list packages`；界面和 AGENTS.md 显示 [display]。
 */
data class PrefixRule(val key: String, val readOnly: Boolean) {
    /** `adb shell` 或 `adb exec-out`。 */
    val head: String get() = key.split(' ').take(2).joinToString(" ")

    /** 前缀的各段（不含 `adb shell`）。 */
    val words: List<String> get() = key.split(' ').drop(2)

    val display: String get() = "$key …"

    /** [op] 落在这条规则里吗（[risk] 是 [op] 自己的分级）。 */
    fun matches(op: Operation, risk: Risk): Boolean {
        if (risk == Risk.HIGH || (readOnly && risk != Risk.READ)) return false
        val h = head(op) ?: return false
        if (h != head) return false
        val w = RiskRules.simpleWords(op.command.orEmpty()) ?: return false
        val p = words
        return w.size >= p.size && w.subList(0, p.size) == p
    }

    companion object {
        /** 前缀里能用的段：像子命令名的词（不以 `-` 开头，不含路径、`=`、`.` 等）。 */
        private val SUBCOMMAND_WORD = Regex("[A-Za-z0-9_][A-Za-z0-9_-]*")

        private fun head(op: Operation): String? = when (op.kind) {
            Operation.Kind.SHELL -> "adb shell"
            Operation.Kind.EXEC_OUT -> "adb exec-out"
            else -> null
        }

        /**
         * 卡片上给 [op] 提供的前缀；不满足条件时返回 null（卡片上只出现「只这一条」）。
         * 取开头连续的子命令样的词，最多到「最少段数 + 1」：`pm list packages -3` → `pm list packages`，
         * `getprop ro.product.model` → `getprop`，`settings get global x` → `settings get global`。
         */
        fun offer(op: Operation, assessment: ApprovalCenter.Assessment): PrefixRule? {
            if (!assessment.rememberable) return null
            val h = head(op) ?: return null
            val w = RiskRules.simpleWords(op.command.orEmpty()) ?: return null
            val depth = RiskRules.prefixDepth(w[0]) ?: return null
            val run = w.takeWhile { SUBCOMMAND_WORD.matches(it) }.take(depth + 1)
            if (run.size < depth) return null
            return PrefixRule("$h ${run.joinToString(" ")}", readOnly = assessment.risk == Risk.READ)
        }

        /** 从落盘的 key 读回规则；不合规则的（文件被改过、规则变严）返回 null，丢掉。 */
        fun parse(key: String, readOnly: Boolean): PrefixRule? {
            val parts = key.split(' ')
            if (parts.size < 3 || parts[0] != "adb" || parts[1] !in setOf("shell", "exec-out")) return null
            val w = parts.drop(2)
            if (RiskRules.simpleWords(w.joinToString(" ")) != w || w.any { !SUBCOMMAND_WORD.matches(it) }) return null
            val depth = RiskRules.prefixDepth(w[0]) ?: return null
            if (w.size < depth) return null
            return PrefixRule(key, readOnly)
        }
    }
}
