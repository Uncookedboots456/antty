package dev.antty.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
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
 * - 记住范围默认「仅本会话」；「全局」要在设置里打开才出现（设置页还没做，所以现在总是灰的）。
 * - 高风险操作不能记住：不出现「允许并记住」，并写明原因。
 * - 底部倒计时，超时由 [ApprovalCenter] 自动拒绝，卡片随之消失。
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class ApprovalCard(context: Context, private val onDecide: (Int, Decision) -> Unit) : LinearLayout(context) {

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

    init {
        orientation = VERTICAL
        background = context.rounded(Palette.BAR, 14f, Palette.ACCENT, strokeDp = 2f)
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
        remember.setOnClickListener { decide(Decision.ALLOW_SESSION) }
        once.setOnClickListener { decide(Decision.ALLOW_ONCE) }
    }

    /** 显示 [p]，它是 [total] 个待批准请求里的第一个。 */
    fun bind(p: ApprovalCenter.Pending, total: Int, nowMs: Long) {
        val changed = current?.id != p.id
        current = p
        // 状态点用强调色（设计稿 01 屏）
        header.text = SpannableString("● 请求批准 · 1 / $total · #${p.id} · 会话 ${p.sessionId}").apply {
            setSpan(ForegroundColorSpan(Palette.ACCENT), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        title.text = when (p.target) {
            "su" -> "通过 su 桥接以 root 身份执行"
            "adb" -> "通过 ADB 桥接执行命令"
            else -> "通过 ${p.target} 桥接执行"
        }
        command.text = p.display
        if (changed) bindScope(p)
        remember.visibility = if (p.assessment.rememberable) View.VISIBLE else View.GONE
        val left = (p.timeoutSec - (nowMs - p.createdAt) / 1000).coerceAtLeast(0)
        footer.text = "$left 秒内不处理将自动拒绝，并告知调用方"
    }

    private fun bindScope(p: ApprovalCenter.Pending) {
        scope.removeAllViews()
        if (!p.assessment.rememberable) {
            scope.addView(text(12f, Palette.DANGER).apply {
                text = "高风险" + (p.assessment.reason?.let { "（$it）" } ?: "") + " · 不能记住，每次都要批准"
                setTypeface(typeface, Typeface.BOLD)
            })
            return
        }
        scope.addView(text(12f, Palette.TEXT_DIM).apply { text = "记住范围" })
        scope.addView(chip("仅本会话", active = true), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        scope.addView(chip("全局（需在设置开启）", active = false), LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
    }

    private fun decide(d: Decision) {
        val p = current ?: return
        current = null
        onDecide(p.id, d)
    }

    private fun chip(label: String, active: Boolean) = text(12f, if (active) Palette.TEXT else Palette.TEXT_DIM).apply {
        text = label
        if (active) setTypeface(typeface, Typeface.BOLD)
        background = context.rounded(if (active) Palette.ACCENT_SOFT else Palette.BAR, 999f, if (active) Palette.ACCENT else Palette.OUTLINE, dashed = !active)
        setPadding(dp(10), dp(4), dp(10), dp(4))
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
