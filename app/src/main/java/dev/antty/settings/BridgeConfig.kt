package dev.antty.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 和审批有关的设置（设计稿 06 权限与桥接）。纯 Kotlin，有单元测试。
 *
 * 和 [Settings] 分开存：这份只在 App 私有目录（`files/private/bridge.json`），**不绑进环境**，
 * 只能在设置界面里改。环境里的人和 Agent 都碰不到它，所以 Agent 不能自己把「全局」打开、把超时调到很长。
 *
 * - [allowGlobal]：允许把授权记成「全局」。危险项，默认关闭；关掉时已有的全局授权一起清除。
 * - [timeoutSec]：等待批准的超时，超时一律拒绝并告诉调用方。
 * - [globalGrants]：已记住的全局授权（完整命令 → 记住的时间，毫秒）。会话授权跟着会话走，不落盘。
 * - [globalPrefixes]：全局前缀规则（`adb shell pm list packages` → 记住时间和是否只读，见 [dev.antty.bridge.PrefixRule]）。
 *   和精确的分开存：同一个字符串在这里是前缀，在 [globalGrants] 里只是一条命令。
 * - [preferredSource]：特权来源「优先使用」：[AUTO]、来源 id（`shizuku`、`root`…，选了就只用它、不回退）或 [OFF]（关掉所有来源，su / adb 一律 69）。
 */
@Serializable
data class BridgeConfig(
    val allowGlobal: Boolean = false,
    val timeoutSec: Int = DEFAULT_TIMEOUT_SEC,
    val globalGrants: Map<String, Long> = emptyMap(),
    val globalPrefixes: Map<String, PrefixGrant> = emptyMap(),
    val preferredSource: String = AUTO,
) {
    /** 一条全局前缀规则：记住的时间（毫秒）、是不是从只读命令记下的（只放行只读命令）。 */
    @Serializable
    data class PrefixGrant(val at: Long = 0, val readOnly: Boolean = true)

    fun normalized(): BridgeConfig = copy(
        timeoutSec = timeoutSec.coerceIn(TIMEOUT_MIN_SEC, TIMEOUT_MAX_SEC),
        // 没开全局时不该有全局授权（比如文件被手改过）：一律丢掉
        globalGrants = if (allowGlobal) globalGrants else emptyMap(),
        globalPrefixes = if (allowGlobal) globalPrefixes else emptyMap(),
        preferredSource = preferredSource.takeIf { it.matches(SOURCE_ID) } ?: AUTO,
    )

    companion object {
        const val DEFAULT_TIMEOUT_SEC = 300
        const val TIMEOUT_MIN_SEC = 30
        const val TIMEOUT_MAX_SEC = 3600
        const val AUTO = "auto"
        const val OFF = "off"
        private val SOURCE_ID = Regex("[a-z][a-z0-9_-]{0,31}")

        /** 设置页里能选的超时（秒）。 */
        val TIMEOUT_CHOICES = listOf(60, 120, 300, 600, 1800)

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

        /** 读坏了就回到默认（全局关闭）：宁可多问，不要因为文件损坏而放宽。 */
        fun parse(text: String): BridgeConfig =
            runCatching { json.decodeFromString(serializer(), text).normalized() }.getOrDefault(BridgeConfig())

        fun encode(config: BridgeConfig): String = json.encodeToString(serializer(), config.normalized()) + "\n"
    }
}
