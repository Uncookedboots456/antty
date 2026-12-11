package dev.antty.ui.settings

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.CompoundButton
import android.widget.Switch
import dev.antty.ui.Palette
import dev.antty.ui.Themes
import dev.antty.ui.dp

/**
 * 设置页的开关（.tg），自己画，不用平台 Switch 的轨道 / 圆点图片（那套按图片尺寸排版，圆点容易偏、贴边）。
 *
 * - 轨道 48×28dp 全圆角。关：深底 + 一圈描边；开：强调色实底。
 * - 圆点：关时 16dp、次要文字色；开时 22dp、强调色上的字色（Miku 上是 #1a1b26），里面一个小勾。
 *   位置、大小、颜色一起过渡（180ms，标准缓动），按下时圆点外有一圈淡光。
 * - 不可用时整体变淡。读屏当成 Switch（读出开 / 关）。
 */
internal class AnttySwitch(context: Context) : CompoundButton(context) {
    private val trackW = dp(48).toFloat()
    private val trackH = dp(28).toFloat()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rect = RectF()

    /** 0 = 关，1 = 开；动画中间值 */
    private var pos = 0f
    private var anim: ValueAnimator? = null
    private var down = false

    init {
        background = null
        buttonDrawable = null
        text = null
        minimumWidth = dp(52)
        minimumHeight = dp(44)
        isClickable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(dp(52) + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(dp(44) + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun setChecked(checked: Boolean) {
        val changed = checked != isChecked
        super.setChecked(checked)
        val target = if (checked) 1f else 0f
        anim?.cancel()
        if (!changed || !isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            pos = target
            invalidate()
            return
        }
        anim = ValueAnimator.ofFloat(pos, target).apply {
            duration = 180
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { pos = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { down = true; invalidate() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { down = false; invalidate() }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f
        val cy = height / 2f
        rect.set(cx - trackW / 2, cy - trackH / 2, cx + trackW / 2, cy + trackH / 2)
        val r = trackH / 2
        val p = pos
        val dim = if (isEnabled) 1f else 0.4f

        // 轨道：关 → 开 在两种底色间过渡；关时有描边
        val offFill = Themes.blend(Palette.BAR, Palette.BAR_BORDER, 0.6f)
        fill.color = alpha(Themes.blend(offFill, Palette.ACCENT, p), dim)
        canvas.drawRoundRect(rect, r, r, fill)
        if (p < 1f) {
            line.strokeWidth = 1.5f * d
            line.color = alpha(Palette.OUTLINE, dim * (1f - p))
            val inset = line.strokeWidth / 2
            rect.inset(inset, inset)
            canvas.drawRoundRect(rect, r - inset, r - inset, line)
            rect.inset(-inset, -inset)
        }

        // 圆点：大小、位置、颜色跟着 p 走
        val knob = (16 + 6 * p) * d / 2
        val margin = r                         // 圆点中心离轨道端点一个半高
        val x = rect.left + margin + (rect.width() - 2 * margin) * p
        if (down && isEnabled) {
            fill.color = alpha(if (p > 0.5f) Palette.ACCENT else Palette.TEXT, 0.16f)
            canvas.drawCircle(x, cy, r + 6 * d, fill)
        }
        fill.color = alpha(Themes.blend(Palette.TEXT_DIM, Palette.ON_PRIMARY, p), dim)
        canvas.drawCircle(x, cy, knob, fill)

        // 开着时圆点里一个小勾（强调色），关的过程中淡出
        if (p > 0.5f) {
            line.strokeWidth = 2f * d
            line.color = alpha(Palette.ACCENT, dim * ((p - 0.5f) * 2f))
            val s = knob * 0.42f
            canvas.drawLine(x - s, cy, x - s * 0.25f, cy + s * 0.7f, line)
            canvas.drawLine(x - s * 0.25f, cy + s * 0.7f, x + s, cy - s * 0.6f, line)
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = Switch::class.java.name
    }

    override fun getAccessibilityClassName(): CharSequence = Switch::class.java.name

    private fun alpha(c: Int, a: Float): Int =
        (((c ushr 24) * a.coerceIn(0f, 1f)).toInt() shl 24) or (c and 0xFFFFFF)
}
