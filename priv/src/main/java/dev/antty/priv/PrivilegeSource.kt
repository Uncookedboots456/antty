package dev.antty.priv

import android.content.Context
import kotlinx.coroutines.flow.StateFlow

/** 命令在宿主上以什么身份执行。su → ROOT，adb → SHELL。 */
enum class Identity { ROOT, SHELL }

/** 特权来源的状态。机器码（[Unavailable.code]）不翻译，界面按它查文字。 */
sealed interface SourceStatus {
    /** 用不了：没装、没 root、被拒绝……[code] 例如 `no_root`、`root_denied`。 */
    data class Unavailable(val code: String) : SourceStatus

    /** 可以连，连的时候可能要用户在 su 管理器 / Shizuku 里授权一次。 */
    data object Available : SourceStatus

    data object Connecting : SourceStatus

    /** 已连上：helper 进程的 uid 是 [uid]（0 或 2000）。 */
    data class Ready(val uid: Int) : SourceStatus
}

/** 来源用不了，[code] 是机器码，message 是给 Agent 看的英文。 */
class SourceUnavailable(val code: String, message: String) : Exception(message)

/**
 * 一个特权来源（architecture.md 2.4）：能在某个身份下起一个跑 [PrivHelper] 的进程，把它的 binder 交给 App。
 * 上层（审批、门面、协议）只认这个接口；Shizuku、libsu 只出现在各自的模块里，App 经 [java.util.ServiceLoader] 找到 [Factory]。
 */
interface PrivilegeSource {
    /** 稳定的英文 id：`root`、`shizuku`……（设置、日志、AGENTS.md 用） */
    val id: String

    val status: StateFlow<SourceStatus>

    /** 连上以后能提供的身份（root 来源：ROOT 和降权得到的 SHELL）。没连上时按来源的能力估计。 */
    fun identities(): Set<Identity>

    /** 重新探测状态（不弹授权、不连）。 */
    fun probe()

    /**
     * 连上并返回 helper；已经连上就直接返回。用不了抛 [SourceUnavailable]。
     *
     * [interactive] 为 true（设置页的「连接」）时可以弹来源自己的授权（Shizuku 的授权对话框），可能等很久；
     * [HostRouter] 执行命令时传 false：桥接请求不替用户去点开授权，没授权就返回 69，让人去设置里连接。
     * root 来源的 su 管理器提示不受它管（su 管理器的授权就是 root 来源本身，第一次起 helper 时问一次）。
     */
    suspend fun connect(interactive: Boolean = true): IPrivHelper

    /**
     * 给人看的来源名（产品名，不翻译）：`Shizuku`、`KernelSU`、`Magisk`……认不出具体是哪家时返回 null，界面用自己的叫法。
     * 批准卡片的身份行用它（「root · KernelSU」）。
     */
    fun label(): String? = null

    /**
     * 连上以后 helper 会是什么 uid（0 或 2000）；还不知道时返回 null。批准卡片在执行之前用它预告「经 root 降权」。
     * 默认只在已连上时知道。
     */
    fun expectedUid(): Int? = (status.value as? SourceStatus.Ready)?.uid

    /** 来源用不了时给 Agent 看的英文（[code] 是这个来源 [status] 里的机器码）。 */
    fun unavailableMessage(code: String, identity: Identity): String = HostRouter.unavailableMessage(code, identity)

    /** 有序：数字小的优先（同样能给出某个身份时）。 */
    interface Factory {
        val order: Int
        fun create(context: Context): PrivilegeSource
    }
}

/** 找到编进 APK 的所有来源（各来源模块在 META-INF/services 里登记 [PrivilegeSource.Factory]），按 order 排好。 */
object PrivilegeSources {
    fun load(context: Context): List<PrivilegeSource> {
        val type = PrivilegeSource.Factory::class.java
        return java.util.ServiceLoader.load(type, type.classLoader).toList()
            .sortedBy { it.order }
            .map { it.create(context.applicationContext) }
    }
}
