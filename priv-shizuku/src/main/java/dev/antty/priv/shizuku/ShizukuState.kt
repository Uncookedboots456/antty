package dev.antty.priv.shizuku

import dev.antty.priv.Identity
import dev.antty.priv.SourceStatus

/**
 * Shizuku 的状态怎么映射到 [SourceStatus]、能给哪些身份、用不了时怎么跟 Agent 说。纯函数，不碰 Shizuku 的类，JVM 上可测。
 *
 * 机器码（不翻译，界面按它查文字）：
 * - `shizuku_not_installed`：没装 Shizuku 管理器，也没有 Sui；
 * - `shizuku_not_running`：装了，但服务没起来（重启后要重新用无线调试 / adb / root 启动）；
 * - `shizuku_too_old`：服务端是 v11 之前的，没有 UserService；
 * - `shizuku_not_granted`：还没授权 antty（桥接不替用户弹授权，要去设置里连接）；
 * - `shizuku_denied`：用户拒绝过，Shizuku 不再弹（要在 Shizuku 里手动允许）；
 * - `shizuku_bind_failed`：授权了，但 helper 没起来。
 */
internal object ShizukuState {

    /** 从 Shizuku 读到的事实。[uid] 是 Shizuku 服务端的 uid（0 = root 启动，2000 = adb 启动，-1 不知道）。 */
    data class Facts(
        val installed: Boolean,
        val running: Boolean,
        val preV11: Boolean = false,
        val granted: Boolean = false,
        val denied: Boolean = false,
        val uid: Int = -1,
    )

    /** [helperUid] 不为 null 表示 helper 已连上。 */
    fun status(f: Facts, helperUid: Int?): SourceStatus = when {
        helperUid != null -> SourceStatus.Ready(helperUid)
        !f.running -> SourceStatus.Unavailable(if (f.installed) "shizuku_not_running" else "shizuku_not_installed")
        f.preV11 -> SourceStatus.Unavailable("shizuku_too_old")
        !f.granted -> SourceStatus.Unavailable(if (f.denied) "shizuku_denied" else "shizuku_not_granted")
        else -> SourceStatus.Available
    }

    /** 以 root 跑的 Shizuku 两种身份都能给（SHELL 由 helper 降权）；adb 启动或还不知道时只有 SHELL。 */
    fun identities(uid: Int): Set<Identity> =
        if (uid == 0) setOf(Identity.ROOT, Identity.SHELL) else setOf(Identity.SHELL)

    private const val CONNECT = "connect it in antty Settings > Permissions & bridge"

    /** 给 Agent 看的英文。[identity] 只影响开头说的是 su 还是 adb（「优先使用」只选 Shizuku 时 su 也会走到这里）。 */
    fun message(code: String, identity: Identity = Identity.SHELL): String? {
        val what = if (identity == Identity.ROOT) "su" else "adb"
        return when (code) {
            "shizuku_not_installed" ->
                "No privilege source for $what: Shizuku is not installed. Ask the user to install and start Shizuku, then $CONNECT."
            "shizuku_not_running" ->
                "No privilege source for $what: Shizuku is not running. Ask the user to start Shizuku, then $CONNECT."
            "shizuku_too_old" ->
                "The installed Shizuku is too old (antty needs Shizuku 11 or newer). Ask the user to update Shizuku."
            "shizuku_not_granted" ->
                "antty is not connected to Shizuku yet. Ask the user to $CONNECT."
            "shizuku_denied" ->
                "Shizuku access was denied for antty. Ask the user to allow antty in the Shizuku app, or $CONNECT."
            "shizuku_bind_failed" ->
                "Could not start antty's helper through Shizuku. Ask the user to restart Shizuku and $CONNECT."
            else -> null
        }
    }
}
