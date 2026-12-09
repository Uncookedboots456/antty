package dev.antty.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.R

/**
 * 会话标签（打磨稿 01 / 01d）：胶囊（高 40、半径 20），终端图标 + 名字。
 *
 * - 当前标签：强调色深底、图标强调色、名字粗体；其他标签透明底、次要文字色。
 * - 运行中（最近 [RUNNING_MS] 内有输出）：图标里的光标一闪一灭（1 秒一周期），底边一道 2dp 流光
 *   从左到右扫过（1.8 秒一圈，匀速）。动画由主屏按帧统一驱动（[tick]），这里只按时间算出当前的样子；
 *   主屏看不见时不驱动。
 * - 平时没有 ×（手机上容易误触）。长按：胶囊向右伸长露出 40dp 的强调色圆形 ×，外圈 1.5dp 强调色描边；
 *   点 × 交给 [onClose]（主屏弹确认框）。[REVEAL_MS] 后、或点到别处时收回（由主屏调 [collapse]）。
 * - 读屏：整个标签读成「会话 名字，当前，运行中」，另有自定义操作「关闭会话」，不用长按手势也能关；
 *   方向键长按确认键同样露出 ×，焦点移到 × 上，× 有焦点时不自动收回。
 */
class SessionTab(
    context: Context,
    val name: String,
    private val onSelect: () -> Unit,
    private val onClose: () -> Unit,
) : LinearLayout(context) {

    var active: Boolean = false
        set(v) { if (field != v) { field = v; applyState() } }

    /** 是否在「运行中」（主屏按输出时间设置）。 */
    var running: Boolean = false
        private set

    /** 最近一次有输出的时间（uptimeMillis）。 */
    private var lastOutput = 0L
    private var runningSince = 0L

    /** × 露出的程度，0 收起，1 完全露出。 */
    private var reveal = 0f
    private var revealAnim: ValueAnimator? = null
    val revealed: Boolean get() = reveal > 0f && revealTarget
    private var revealTarget = false

    private val icon = Icon(Icon.Kind.TERMINAL, Palette.TEXT_DIM, dp(18))
    private val label = TextView(context)
    private val closeClip = FrameLayout(context)
    val closeButton = ImageButton(context)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val flowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()
    private var flowShader: LinearGradient? = null
    private var flowShaderWidth = 0f
    /** 流光的位置，0..1（一圈）。 */
    private var flowPhase = 0f

    private val padStart = dp(10)
    private val padEndActive = dp(16)
    private val padEndInactive = dp(12)
    private val padEndRevealed = dp(2)
    private val gap = dp(8)
    private val closeSize = dp(40)

    private val autoCollapse = Runnable { autoCollapse() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setWillNotDraw(false)
        minimumHeight = dp(40)
        // 按下 / 方向键焦点的反馈：胶囊形水波纹
        foreground = RippleDrawable(
            ColorStateList.valueOf(Themes.blend(Palette.BAR, Palette.TEXT, 0.18f)), null,
            GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(20).toFloat() },
        )
        addView(ImageView(context).apply {
            setImageDrawable(icon)
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(dp(18), dp(18)))
        addView(label.apply {
            text = name
            textSize = 14f
            maxLines = 1
            includeFontPadding = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(WRAP, WRAP).apply { marginStart = gap })
        // × 固定 40dp 贴在左边，外面一层按露出程度变宽并裁剪：看起来是胶囊向右伸长把 × 露出来
        closeButton.apply {
            setImageDrawable(Icon(Icon.Kind.CLOSE, Palette.ON_PRIMARY, dp(16), 2.4f))
            scaleType = ImageView.ScaleType.CENTER
            background = RippleDrawable(
                ColorStateList.valueOf(Themes.blend(Palette.ACCENT, Palette.ON_PRIMARY, 0.25f)),
                GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.ACCENT) }, null,
            )
            contentDescription = "关闭会话 $name"
            setOnClickListener { collapse(animate = false); onClose() }
            setOnFocusChangeListener { _, has -> if (!has) scheduleCollapse() }
        }
        closeClip.addView(closeButton, FrameLayout.LayoutParams(closeSize, closeSize, Gravity.START or Gravity.CENTER_VERTICAL))
        closeClip.visibility = GONE
        addView(closeClip, LayoutParams(0, closeSize))

        isFocusable = true
        isClickable = true
        setOnClickListener { onSelect() }
        setOnLongClickListener {
            reveal(true)
            // 方向键长按确认键时，焦点跟到 × 上
            if (isFocused) closeButton.post { closeButton.requestFocus() }
            true
        }
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "切换到这个会话"))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, "显示关闭按钮"))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.antty_action_close_session, "关闭会话"))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                if (action == R.id.antty_action_close_session) { onClose(); return true }
                return super.performAccessibilityAction(host, action, args)
            }
        }
        applyState()
    }

    // ---------- 状态 ----------

    private fun applyState() {
        icon.color = if (active) Palette.ACCENT_FG else Palette.TEXT_DIM
        label.setTextColor(if (active) Palette.TEXT else Palette.TEXT_DIM)
        label.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        isSelected = active
        updatePadding()
        updateDescription()
        invalidate()
    }

    private fun updateDescription() {
        contentDescription = buildString {
            append("会话 ").append(name)
            if (active) append("，当前")
            if (running) append("，运行中")
        }
    }

    private fun updatePadding() {
        val end = if (active) padEndActive else padEndInactive
        setPadding(padStart, 0, lerp(end, padEndRevealed, reveal), 0)
    }

    /** 会话有输出了（主屏在 onTextChanged 里调）。返回 true 表示刚进入「运行中」，主屏要开始按帧驱动。 */
    fun markOutput(now: Long): Boolean {
        lastOutput = now
        if (running) return false
        running = true
        runningSince = now
        updateDescription()
        return true
    }

    /**
     * 每帧调一次：按时间算光标闪烁和流光位置；超过 [RUNNING_MS] 没输出就停下。
     * 返回是否还在运行中（还要下一帧）。
     */
    fun tick(now: Long): Boolean {
        if (!running) return false
        if (now - lastOutput >= RUNNING_MS) {
            running = false
            icon.cursorAlpha = 255
            updateDescription()
            invalidate()
            return false
        }
        val t = now - runningSince
        // CSS 的 steps(1)、50% 处不透明度 0：前半秒亮，后半秒灭
        icon.cursorAlpha = if (t % BLINK_MS < BLINK_MS / 2) 255 else 0
        flowPhase = (t % FLOW_MS).toFloat() / FLOW_MS
        invalidate()
        return true
    }

    // ---------- 露出 × ----------

    /** 长按：露出 ×；[REVEAL_MS] 后自动收回。 */
    fun reveal(animate: Boolean = true) {
        revealTarget = true
        closeClip.visibility = VISIBLE
        animateReveal(1f, animate)
        scheduleCollapse()
    }

    fun collapse(animate: Boolean = true) {
        removeCallbacks(autoCollapse)
        if (!revealTarget && reveal == 0f) return
        revealTarget = false
        // 焦点在 × 上时交回标签，免得焦点落到看不见的控件上
        if (closeButton.isFocused) requestFocus()
        animateReveal(0f, animate)
    }

    private fun scheduleCollapse() {
        removeCallbacks(autoCollapse)
        if (revealTarget) postDelayed(autoCollapse, REVEAL_MS)
    }

    /** 方向键用户停在 × 上时不收：等焦点离开再计时。 */
    private fun autoCollapse() {
        if (closeButton.isFocused) return
        collapse()
    }

    private fun animateReveal(target: Float, animate: Boolean) {
        revealAnim?.cancel()
        if (!animate || !isAttachedToWindow) { setReveal(target); return }
        revealAnim = ValueAnimator.ofFloat(reveal, target).apply {
            duration = if (target > reveal) 220L else 180L
            interpolator = if (target > reveal) PathInterpolator(0.05f, 0.7f, 0.1f, 1f) else PathInterpolator(0.3f, 0f, 1f, 1f)
            addUpdateListener { setReveal(it.animatedValue as Float) }
            start()
        }
    }

    private fun setReveal(f: Float) {
        reveal = f
        closeClip.layoutParams = (closeClip.layoutParams as LayoutParams).apply {
            width = (closeSize * f).toInt()
            marginStart = (gap * f).toInt()
        }
        closeClip.visibility = if (f > 0f) VISIBLE else GONE
        updatePadding()
        invalidate()
        // 伸长后整条都要看得见（标签栏可以横向滚动）
        if (f == 1f) post { requestRectangleOnScreen(android.graphics.Rect(0, 0, width, height), false) }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(autoCollapse)
        revealAnim?.cancel()
        super.onDetachedFromWindow()
    }

    // ---------- 绘制 ----------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rect.set(0f, 0f, w.toFloat(), h.toFloat())
        clip.reset()
        clip.addRoundRect(rect, h / 2f, h / 2f, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        if (active) {
            fillPaint.color = Palette.ACCENT_SOFT
            canvas.drawRoundRect(rect, r, r, fillPaint)
        }
        super.onDraw(canvas)
    }

    override fun dispatchDraw(canvas: Canvas) {
        canvas.save()
        canvas.clipPath(clip)
        super.dispatchDraw(canvas)
        if (running) drawFlow(canvas)
        canvas.restore()
        // 露出 × 时外圈 1.5dp 强调色描边（画在胶囊里面，标签栏裁不掉）
        if (reveal > 0f) {
            val sw = dp(1.5f).toFloat()
            ringPaint.strokeWidth = sw
            ringPaint.color = Palette.ACCENT_FG
            ringPaint.alpha = (255 * reveal).toInt()
            val half = sw / 2
            val r = height / 2f - half
            canvas.drawRoundRect(half, half, width - half, height - half, r, r, ringPaint)
        }
    }

    /** 底边流光：宽度一半的渐变（透明 → 强调色 → 透明），从完全在左边外面匀速走到完全在右边外面。 */
    private fun drawFlow(canvas: Canvas) {
        val w = width.toFloat()
        if (w <= 0f) return
        val seg = w / 2
        if (flowShader == null || flowShaderWidth != seg) {
            val c = Palette.ACCENT_FG
            flowShader = LinearGradient(0f, 0f, seg, 0f, intArrayOf(c and 0xFFFFFF, c, c and 0xFFFFFF), null, Shader.TileMode.CLAMP)
            flowShaderWidth = seg
        }
        // CSS background-position -100% → 200%：起点 = (W - W/2) × p，p 从 -1 到 2
        val x = seg * (-1f + 3f * flowPhase)
        canvas.save()
        canvas.translate(x, 0f)
        flowPaint.shader = flowShader
        val h = dp(2).toFloat()
        canvas.drawRect(0f, height - h, seg, height.toFloat(), flowPaint)
        canvas.restore()
    }

    private fun lerp(a: Int, b: Int, f: Float) = (a + (b - a) * f).toInt()
    private fun dp(v: Float) = context.dp(v)

    companion object {
        /** 多久没输出就不算「运行中」。 */
        const val RUNNING_MS = 2000L
        /** 光标闪烁一个周期（亮半秒、灭半秒）。 */
        const val BLINK_MS = 1000L
        /** 流光走一圈。 */
        const val FLOW_MS = 1800L
        /** 露出 × 后多久自动收回。 */
        const val REVEAL_MS = 4000L
        private const val WRAP = LayoutParams.WRAP_CONTENT
    }
}
