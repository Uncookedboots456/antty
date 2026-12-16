package dev.antty.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.InsetDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.bridge.ApprovalCenter
import dev.antty.R
import dev.antty.bridge.ApprovalCenter.Decision

/**
 * 批准卡片（界面 v1.0，画布 01 / 01e）：浮在终端上，拒绝 / 允许并记住 / 允许一次。
 *
 * - 浮层底色、圆角 18、阴影，不描强调色边。每样东西有固定位置：
 *   头部（图标格 + 标题 + 会话和编号，排队时右边「1 / 2」）、命令、风险或记住范围、三个按钮、倒计时。
 * - 记住范围默认「仅本会话」。「全局」是危险项：设置里没打开时是灰字、点不了；
 *   打开后可以选，选中时分段和「允许并记住」都变成危险色。每个新请求都重新从「仅本会话」开始。
 * - 高风险操作不能记住：不出现「允许并记住」，图标格是危险色，写明「每次都要批准，不能记住」。
 * - 底部倒计时（分:秒），超时由 [ApprovalCenter] 自动拒绝，卡片随之消失。
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class ApprovalCard(
    context: Context,
    /** 设置里「允许记住为全局」是否打开（审批设置只在 App 里，见 BridgeConfig）。 */
    private val allowGlobal: () -> Boolean,
    /** 会话 id → 标签上的名字（「Debian 2」）；找不到返回 null。 */
    private val sessionName: (String) -> String? = { null },
    private val onDecide: (Int, Decision) -> Unit,
) : LinearLayout(context) {

    private val iconTile = ImageView(context)
    private val title = text(16f, Palette.TEXT, 600)
    private val meta = text(13f, Palette.TEXT_DIM)
    private val queue = text(12f, Palette.TEXT_DIM, 500).apply {
        background = context.rounded(Palette.FILL, 6f)
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }
    private val command = text(13f, Palette.TEXT).apply {
        typeface = Fonts.mono(context)
        background = context.rounded(Palette.CODE_BG, 10f)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setLineSpacing(0f, 1.25f)
        setTextIsSelectable(true)
        isVerticalScrollBarEnabled = true
    }
    private val scope = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val deny = button(context.getString(R.string.common_deny), primary = false)
    private val remember = button(context.getString(R.string.approval_remember), primary = false)
    private val once = button(context.getString(R.string.approval_allow_once), primary = true)
    private val footer = text(12f, Palette.TEXT_3).apply { gravity = Gravity.CENTER }

    /** 在卡片内部按 Esc 退出焦点时回调，交还焦点给终端。 */
    var onDismissFocus: (() -> Unit)? = null

    private var current: ApprovalCenter.Pending? = null
    /** 记住范围当前选的是不是「全局」。 */
    private var scopeGlobal = false
    /** 上次画记住范围时「全局」开没开；变了才重画，免得每秒刷新时冲掉用户的选择。 */
    private var shownAllowGlobal: Boolean? = null

    init {
        orientation = VERTICAL
        background = context.rounded(Palette.OVERLAY, 18f, Themes.blend(Palette.OVERLAY, Palette.TEXT, 0.07f), strokeDp = 1f)
        elevation = dp(12).toFloat()
        setPadding(dp(16), dp(16), dp(16), dp(12))
        // 卡片吃掉触摸，不漏到下面的终端；底板不接键盘焦点
        isClickable = true
        isFocusable = false

        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(iconTile.apply {
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(40), dp(40)))
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(title)
                addView(meta, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(1) })
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
            addView(queue, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        })
        addView(command, gap(14))
        addView(scope, gap(10))
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(deny, LayoutParams(0, dp(44), 1f))
            addView(remember, LayoutParams(0, dp(44), 1f).apply { marginStart = dp(8) })
            addView(once, LayoutParams(0, dp(44), 1f).apply { marginStart = dp(8) })
        }, gap(10))
        addView(footer, gap(10))

        deny.setOnClickListener { decide(Decision.DENY) }
        remember.setOnClickListener {
            decide(if (scopeGlobal && allowGlobal()) Decision.ALLOW_GLOBAL else Decision.ALLOW_SESSION)
        }
        once.setOnClickListener { decide(Decision.ALLOW_ONCE) }
    }

    /** 显示 [p]，它是 [total] 个待批准请求里的第一个。 */
    fun bind(p: ApprovalCenter.Pending, total: Int, nowMs: Long) {
        val changed = current?.id != p.id
        current = p
        val risky = !p.assessment.rememberable
        title.text = when (p.target) {
            "su" -> context.getString(R.string.approval_title_su)
            "adb" -> context.getString(R.string.approval_title_adb)
            else -> context.getString(R.string.approval_title_other, p.target)
        }
        val session = sessionName(p.sessionId) ?: context.getString(R.string.approval_session_fallback, p.sessionId.take(8))
        meta.text = context.getString(R.string.approval_meta, session, p.target, p.id)
        queue.text = context.getString(R.string.approval_queue, total)
        queue.visibility = if (total > 1) View.VISIBLE else View.GONE
        queue.contentDescription = context.getString(R.string.approval_queue_desc, total)
        val kind = when (p.target) {
            "su" -> Icon.Kind.SHIELD_ALERT
            "adb" -> Icon.Kind.PHONE
            else -> Icon.Kind.TERMINAL
        }
        iconTile.setImageDrawable(Icon(kind, if (risky) Palette.DANGER else Palette.ACCENT_FG, dp(22), 1.75f))
        iconTile.background = context.rounded(if (risky) Palette.dangerTint(Palette.OVERLAY) else Palette.accentTint(Palette.OVERLAY), 12f)
        command.text = SpannableString("$ " + p.display).apply {
            setSpan(ForegroundColorSpan(Palette.TEXT_3), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val global = allowGlobal()
        if (changed) scopeGlobal = false
        if (changed || global != shownAllowGlobal) {
            if (!global) scopeGlobal = false
            bindScope(p, global)
        }
        remember.visibility = if (risky) View.GONE else View.VISIBLE
        val left = (p.timeoutSec - (nowMs - p.createdAt) / 1000).coerceAtLeast(0)
        footer.text = context.getString(R.string.approval_countdown, left / 60, left % 60)
        footer.contentDescription = context.getString(R.string.approval_countdown_desc, left / 60, left % 60)
    }

    private fun bindScope(p: ApprovalCenter.Pending, global: Boolean) {
        shownAllowGlobal = global
        scope.removeAllViews()
        styleRemember(global = false)
        if (!p.assessment.rememberable) {
            // 高风险：一行危险色的说明，su 的原因标题里已经写了
            scope.addView(ImageView(context).apply {
                setImageDrawable(Icon(Icon.Kind.ALERT, Palette.DANGER, dp(16), 2f))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(16), dp(16)))
            val why = riskReason(context, p.assessment)?.takeIf { p.target != "su" }
            scope.addView(text(13f, Palette.DANGER, 500).apply {
                text = if (why != null) context.getString(R.string.approval_high_risk_why, why) else context.getString(R.string.approval_high_risk)
            },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
            return
        }
        scope.addView(text(13f, Palette.TEXT_DIM).apply { text = context.getString(R.string.approval_scope_label) })
        // 分段：终端底色的槽里两格，选中的格 FILL_2（选了全局是危险色淡底）
        val seg = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = InsetDrawable(context.rounded(Palette.CODE_BG, 10f), 0, dp(4), 0, dp(4))
            setPadding(dp(2), 0, dp(2), 0)
        }
        val labelSession = context.getString(R.string.approval_scope_session)
        val labelAll = context.getString(if (global) R.string.approval_scope_global else R.string.approval_scope_global_off)
        val session = segment(labelSession)
        val all = segment(labelAll)
        seg.addView(session, LayoutParams(0, dp(44), 1f))
        seg.addView(all, LayoutParams(0, dp(44), 1f).apply { marginStart = dp(2) })
        scope.addView(seg, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        fun select(g: Boolean) {
            scopeGlobal = g
            style(session, labelSession, if (g) Seg.OFF else Seg.ON)
            style(all, labelAll, when {
                !global -> Seg.DISABLED
                g -> Seg.DANGER
                else -> Seg.OFF
            })
            styleRemember(g)
        }
        select(scopeGlobal && global)
        if (global) {
            session.setOnClickListener { select(false) }
            all.setOnClickListener { select(true) }
        }
    }

    /** 选了全局时，「允许并记住」也变成危险色淡底，按下去之前再提醒一次。 */
    private fun styleRemember(global: Boolean) {
        remember.background = context.rounded(if (global) Palette.dangerTint(Palette.OVERLAY) else Palette.FILL_2, 12f)
        remember.setTextColor(if (global) Palette.DANGER else Palette.TEXT)
        remember.contentDescription = if (global) context.getString(R.string.approval_remember_global_desc) else context.getString(R.string.approval_remember_session_desc)
    }

    /** 按窗口尺寸调整命令区最大高度（手机横屏等矮窗下避免长命令把按钮顶出屏幕）。 */
    fun applyMetrics(metrics: LayoutMetrics) {
        command.maxHeight = dp(metrics.approvalCommandMaxHeightDp)
    }

    /** 键盘导航进入审批卡片时默认聚焦到「拒绝」，防止误触「允许」。 */
    fun focusSafeDefault() {
        deny.requestFocus()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (visibility == VISIBLE && event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE && event.repeatCount == 0
        ) {
            onDismissFocus?.invoke()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun decide(d: Decision) {
        val p = current ?: return
        current = null
        onDecide(p.id, d)
    }

    /** 记住范围的一格：选中、可选、选中「全局」（危险色）、不可用（灰字）。 */
    private enum class Seg { ON, OFF, DANGER, DISABLED }

    private fun segment(label: String) = text(13f, Palette.TEXT).apply {
        text = label
        gravity = Gravity.CENTER
        // 系统字号调大时也不换行
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** 看得见的格子只有 32dp 高，上下各留 6dp 透明边，触控目标凑够 44dp。 */
    private fun style(v: TextView, label: String, state: Seg) {
        v.text = label
        v.setTextColor(when (state) {
            Seg.ON -> Palette.TEXT
            Seg.DANGER -> Palette.DANGER
            Seg.OFF -> Palette.TEXT_DIM
            Seg.DISABLED -> Palette.TEXT_3
        })
        v.typeface = if (state == Seg.ON || state == Seg.DANGER) UiType.MEDIUM else UiType.REGULAR
        v.background = when (state) {
            Seg.ON -> InsetDrawable(context.rounded(Palette.FILL_2, 8f), 0, dp(6), 0, dp(6))
            Seg.DANGER -> InsetDrawable(context.rounded(Palette.dangerTint(Palette.CODE_BG, 0.2f), 8f), 0, dp(6), 0, dp(6))
            Seg.OFF, Seg.DISABLED -> null
        }
        v.setPadding(dp(8), 0, dp(8), 0)
        v.isClickable = state != Seg.DISABLED
        v.isEnabled = state != Seg.DISABLED
        v.isSelected = state == Seg.ON || state == Seg.DANGER
        v.contentDescription = context.getString(R.string.approval_scope_desc, label) + when (state) {
            Seg.ON, Seg.DANGER -> context.getString(R.string.approval_scope_selected_suffix)
            Seg.DISABLED -> context.getString(R.string.approval_scope_disabled_suffix)
            Seg.OFF -> ""
        }
    }

    private fun button(label: String, primary: Boolean) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        maxLines = 1
        // 窄分屏或英文文案（Allow & remember）放不下时自动微缩字号，避免折行撑破按钮高度
        setAutoSizeTextTypeUniformWithConfiguration(11, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        stateListAnimator = null
        setPadding(dp(6), 0, dp(6), 0)
        if (primary) {
            setTextColor(Palette.ON_PRIMARY)
            typeface = UiType.SEMIBOLD
            background = context.rounded(Palette.PRIMARY, 12f)
        } else {
            setTextColor(Palette.TEXT)
            typeface = UiType.MEDIUM
            background = context.rounded(Palette.FILL_2, 12f)
        }
    }

    private fun text(sizeSp: Float, color: Int, weight: Int = 400) = TextView(context).apply {
        textSize = sizeSp
        setTextColor(color)
        typeface = UiType.weight(weight)
    }

    companion object {
        /** 风险原因：按 code 查 approval_risk_<code>，没有就退回 reason（英文）。 */
        fun riskReason(context: Context, a: ApprovalCenter.Assessment): String? {
            val code = a.code
            if (!code.isNullOrEmpty()) {
                val id = context.resources.getIdentifier("approval_risk_$code", "string", context.packageName)
                if (id != 0) return context.getString(id)
            }
            return a.reason
        }
    }

    private fun gap(topDp: Int) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(topDp) }
}
