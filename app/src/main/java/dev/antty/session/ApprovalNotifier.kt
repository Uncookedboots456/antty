package dev.antty.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.antty.MainActivity
import dev.antty.R
import dev.antty.bridge.ApprovalCenter
import dev.antty.bridge.ApprovalCenter.Decision
import dev.antty.ui.ApprovalCard
import dev.antty.ui.AppLocale
import dev.antty.ui.Palette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * 审批通知：人不在 App 里时，每个待批准请求推一条通知，点按钮直接处理（画布 01 屏便签「人不在时推送通知」）。
 *
 * - 界面在前台时不发通知，由批准卡片处理；回到前台时撤掉已发的通知。
 * - 请求被处理、超时或会话结束后，通知跟着撤掉。
 * - 「允许」类按钮要求先解锁（Android 12 起）；锁屏上只显示「有请求等待批准」，不露出命令。
 * - 高风险请求不出现「允许并记住」，和批准卡片一致；[ApprovalCenter.decide] 里还有一道兜底。
 * - 通知只是另一个按钮入口，决定照样走 [ApprovalCenter.decide]，不是新的绕过路径。
 */
class ApprovalNotifier(
    private val context: Context,
    approvals: ApprovalCenter,
    visible: StateFlow<Boolean>,
    scope: CoroutineScope,
    private val language: () -> String,
) {
    private val nm = context.getSystemService(NotificationManager::class.java)
    private val shown = mutableSetOf<Int>()

    init {
        val localized = AppLocale.localized(context, language())
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, localized.getString(R.string.approval_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                description = localized.getString(R.string.approval_channel_desc)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
        scope.launch {
            combine(approvals.pending, visible) { pending, inFront -> if (inFront) emptyList() else pending }
                .collect { sync(it) }
        }
    }

    @Synchronized
    private fun sync(pending: List<ApprovalCenter.Pending>) {
        val ids = pending.map { it.id }.toSet()
        (shown - ids).forEach { nm.cancel(TAG, it) }
        pending.filter { it.id !in shown }.forEach { post(it) }
        shown.clear()
        shown += ids
    }

    private fun post(p: ApprovalCenter.Pending) {
        val c = AppLocale.localized(context, language())
        val title = when (p.target) {
            "su" -> c.getString(R.string.approval_notif_title_su)
            "adb" -> c.getString(R.string.approval_notif_title_adb)
            else -> c.getString(R.string.approval_notif_title_other, p.target)
        }
        val reason = ApprovalCard.riskReason(c, p.assessment)
        val risk = if (p.assessment.rememberable) "" else "\n" +
            if (reason != null) c.getString(R.string.approval_notif_risk, reason) else c.getString(R.string.approval_notif_risk_plain)
        val deadline = p.createdAt + p.timeoutSec * 1000L
        val left = (deadline - System.currentTimeMillis()).coerceAtLeast(1000L)

        val publicVersion = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_antty)
            .setColor(Palette.ACCENT)
            .setContentTitle(c.getString(R.string.approval_notif_public))
            .setContentText(c.getString(R.string.approval_notif_public_text))
            .build()

        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_antty)
            .setColor(Palette.ACCENT)
            .setContentTitle(c.getString(R.string.approval_notif_title, title, p.id))
            .setContentText(p.display)
            .setStyle(Notification.BigTextStyle().bigText(p.display + risk + "\n" + c.getString(R.string.approval_notif_detail, p.sessionId)))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            // 倒计时到超时，到点系统自己撤掉通知
            .setWhen(deadline)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter(left)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setContentIntent(
                PendingIntent.getActivity(
                    context, p.id, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .addAction(action(p.id, Decision.DENY, c.getString(R.string.common_deny), needsUnlock = false))
        if (p.assessment.rememberable) builder.addAction(action(p.id, Decision.ALLOW_SESSION, c.getString(R.string.approval_remember), needsUnlock = true))
        builder.addAction(action(p.id, Decision.ALLOW_ONCE, c.getString(R.string.approval_allow_once), needsUnlock = true))

        // 没有通知权限时 notify 静默失败，人回到 App 后照样能在卡片上处理
        runCatching { nm.notify(TAG, p.id, builder.build()) }
    }

    private fun action(id: Int, decision: Decision, label: String, needsUnlock: Boolean): Notification.Action {
        val intent = Intent(context, ActionReceiver::class.java)
            .setPackage(context.packageName)
            .putExtra(EXTRA_ID, id)
            .putExtra(EXTRA_DECISION, decision.name)
        val pi = PendingIntent.getBroadcast(
            context, id * 8 + decision.ordinal, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, label, pi).apply {
            if (needsUnlock && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAuthenticationRequired(true)
        }.build()
    }

    /** 通知按钮。不导出，只有本 App 的 PendingIntent 能触发。 */
    class ActionReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getIntExtra(EXTRA_ID, -1)
            val decision = intent.getStringExtra(EXTRA_DECISION)
                ?.let { runCatching { Decision.valueOf(it) }.getOrNull() } ?: return
            // 进程被杀过时审批中心是新的，这个编号已不存在，decide 什么也不做；通知照样撤掉
            SessionManager.get(context).approvals.decide(id, decision)
            context.getSystemService(NotificationManager::class.java).cancel(TAG, id)
        }
    }

    companion object {
        private const val CHANNEL = "approvals"
        private const val TAG = "approval"
        private const val EXTRA_ID = "id"
        private const val EXTRA_DECISION = "decision"
    }
}
