package dev.antty.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.InsetDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.bridge.ApprovalCenter
import dev.antty.bridge.ApprovalCenter.Decision

/**
 * 批准卡片（画布 01 屏）：浮在输出区上，拒绝 / 允许并记住 / 允许一次。
 *
 * - 记住范围默认「仅本会话」。「全局」是危险项：设置里没打开时是灰色虚线、点不了；
 *   打开后可以选，选中时用危险色描边提醒。每个新请求都重新从「仅本会话」开始。
 * - 高风险操作不能记住：不出现「允许并记住」，并写明原因。
 * - 底部倒计时，超时由 [ApprovalCenter] 自动拒绝，卡片随之消失。
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class ApprovalCard(
    context: Context,
    /** 设置里「允许记住为全局」是否打开（审批设置只在 App 里，见 BridgeConfig）。 */
    private val allowGlobal: () -> Boolean,
    private val onDecide: (Int, Decision) -> Unit,
) : LinearLayout(context) {

    private val header = text(12f, Palette.TEXT_DIM)
    private val title = text(14f, Palette.TEXT, bold = true)
    private val command = text(12f, Palette.TEXT).apply {
        typeface = Fonts.mono(context)
        background = context.rounded(Palette.CODE_BG, 8f)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        setTextIsSelectable(true)
    }
    private val scope = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val deny = button("拒绝", primary = false)
    private val remember = button("允许并记住", primary = false)
    private val once = button("允许一次", primary = true)
    private val footer = text(11f, Palette.TEXT_DIM)

    private var current: ApprovalCenter.Pending? = null
    /** 记住范围当前选的是不是「全局」。 */
    private var scopeGlobal = false
    /** 上次画记住范围时「全局」开没开；变了才重画，免得每秒刷新时冲掉用户的选择。 */
    private var shownAllowGlobal: Boolean? = null

    init {
        orientation = VERTICAL
        background = context.rounded(Palette.BAR, 14f, Palette.ACCENT_FG, strokeDp = 2f)
        elevation = dp(6).toFloat()
        setPadding(dp(14), dp(14), dp(14), dp(14))
        // 卡片吃掉触摸，不漏到下面的终端
        isClickable = true

        addView(header)
        addView(title, gap(10))
        addView(command, gap(10))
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
        // 状态点用强调色（设计稿 01 屏）
        header.text = SpannableString("● 请求批准 · 1 / $total · #${p.id} · 会话 ${p.sessionId}").apply {
            setSpan(ForegroundColorSpan(Palette.ACCENT_FG), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        title.text = when (p.target) {
            "su" -> "通过 su 桥接以 root 身份执行"
            "adb" -> "通过 ADB 桥接执行命令"
            else -> "通过 ${p.target} 桥接执行"
        }
        command.text = p.display
        val global = allowGlobal()
        if (changed) scopeGlobal = false
        if (changed || global != shownAllowGlobal) {
            if (!global) scopeGlobal = false
            bindScope(p, global)
        }
        remember.visibility = if (p.assessment.rememberable) View.VISIBLE else View.GONE
        val left = (p.timeoutSec - (nowMs - p.createdAt) / 1000).coerceAtLeast(0)
        footer.text = "$left 秒内不处理将自动拒绝，并告知调用方"
    }

    private fun bindScope(p: ApprovalCenter.Pending, global: Boolean) {
        shownAllowGlobal = global
        scope.removeAllViews()
        styleRemember(global = false)
        if (!p.assessment.rememberable) {
            scope.addView(text(12f, Palette.DANGER).apply {
                text = "高风险" + (p.assessment.reason?.let { "（$it）" } ?: "") + " · 不能记住，每次都要批准"
                setTypeface(typeface, Typeface.BOLD)
            })
            return
        }
        scope.addView(text(12f, Palette.TEXT_DIM).apply { text = "记住范围" })
        val session = chip("仅本会话", Chip.ACTIVE)
        val all = if (global) chip("全局", Chip.OFF) else chip("全局 · 未开启", Chip.DISABLED)
        scope.addView(session, LayoutParams(LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(8) })
        scope.addView(all, LayoutParams(LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(8) })
        if (global) {
            fun select(g: Boolean) {
                scopeGlobal = g
                style(session, "仅本会话", if (g) Chip.OFF else Chip.ACTIVE)
                style(all, "全局", if (g) Chip.DANGER else Chip.OFF)
                styleRemember(g)
            }
            session.setOnClickListener { select(false) }
            all.setOnClickListener { select(true) }
            select(scopeGlobal)
        }
    }

    /** 选了全局时，「允许并记住」也用危险色描边，按下去之前再提醒一次。 */
    private fun styleRemember(global: Boolean) {
        remember.background = context.rounded(Palette.BAR, 10f, if (global) Palette.DANGER else Palette.OUTLINE)
        remember.setTextColor(if (global) Palette.DANGER else Palette.TEXT)
        remember.contentDescription = if (global) "允许并记住到全局" else "允许并记住到本会话"
    }

    private fun decide(d: Decision) {
        val p = current ?: return
        current = null
        onDecide(p.id, d)
    }

    /** 记住范围的选项：选中（强调色）、可选、选中「全局」（危险色）、不可用（灰色虚线）。 */
    private enum class Chip { ACTIVE, OFF, DANGER, DISABLED }

    private fun chip(label: String, state: Chip) = text(12f, Palette.TEXT).apply {
        gravity = Gravity.CENTER
        minWidth = dp(48)
        // 系统字号调大时也不换行
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        style(this, label, state)
    }

    /** 看得见的药丸只有 28dp 高，上下各留 8dp 透明边，触控目标凑够 44dp。 */
    private fun style(v: TextView, label: String, state: Chip) {
        v.text = label
        v.setTextColor(when (state) {
            Chip.ACTIVE -> Palette.TEXT
            Chip.DANGER -> Palette.DANGER
            Chip.OFF, Chip.DISABLED -> Palette.TEXT_DIM
        })
        v.setTypeface(Typeface.create(v.typeface, if (state == Chip.ACTIVE || state == Chip.DANGER) Typeface.BOLD else Typeface.NORMAL))
        val pill = when (state) {
            Chip.ACTIVE -> context.rounded(Palette.ACCENT_SOFT, 999f, Palette.ACCENT_FG)
            Chip.DANGER -> context.rounded(Palette.BAR, 999f, Palette.DANGER)
            Chip.OFF -> context.rounded(Palette.BAR, 999f, Palette.OUTLINE)
            Chip.DISABLED -> context.rounded(Palette.BAR, 999f, Palette.OUTLINE, dashed = true)
        }
        v.background = InsetDrawable(pill, 0, dp(8), 0, dp(8))
        // setBackground 会换成背景自带的内边距（左右是 0），字会贴着边：设完背景再设一次
        v.setPadding(dp(12), 0, dp(12), 0)
        v.isClickable = state != Chip.DISABLED
        v.isEnabled = state != Chip.DISABLED
        v.isSelected = state == Chip.ACTIVE || state == Chip.DANGER
        v.contentDescription = "记住范围：$label" + when (state) {
            Chip.ACTIVE, Chip.DANGER -> "，已选"
            Chip.DISABLED -> "，不可用，要在设置的「权限与桥接」里开启"
            Chip.OFF -> ""
        }
    }

    private fun button(label: String, primary: Boolean) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        minWidth = 0
        minimumWidth = 0
        stateListAnimator = null
        setPadding(dp(4), 0, dp(4), 0)
        if (primary) {
            setTextColor(Palette.ON_PRIMARY)
            setTypeface(typeface, Typeface.BOLD)
            background = context.rounded(Palette.PRIMARY, 10f)
        } else {
            setTextColor(Palette.TEXT)
            background = context.rounded(Palette.BAR, 10f, Palette.OUTLINE)
        }
    }

    private fun text(sizeSp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun gap(topDp: Int) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(topDp) }
}
