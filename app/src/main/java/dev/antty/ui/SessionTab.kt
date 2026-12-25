package dev.antty.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.R

/**
 * 会话标签（界面 v1.0，画布 01 / 01c）：高 36、圆角 10，终端图标 + 名字（14sp / 500）。
 *
 * - 当前标签：FILL 底、正文色；其他标签透明底、次要文字色。
 * - 图标是 [StrokeIcon]：运行中（最近 [RUNNING_MS] 内有输出）光标那一笔反复写出来；这个会话有请求等批准时变成 `!`，
 *   一段光沿着框走；批准 / 拒绝后闪一下 `✓` / `×`（[flash]）；新开的会话从 `+` 变成 `>_`。
 *   动画由主屏按帧统一驱动（[tick]），这里只按时间算出当前的样子；主屏看不见时不驱动。
 * - 平时没有 ×（手机上容易误触）。长按：标签向右伸长，右端长出一块 ×（FILL_2 底）。× 块和标签一样高、
 *   圆角一样（10），贴住标签右端：右边两个角和标签的角重合，中间没有缝。伸长时 × 块从 0 宽长到 36，
 *   × 图标在后半段淡入（[UiSpring]，中途收回不跳）。
 *   点 × 交给 [onClose]（主屏弹确认框）。[REVEAL_MS] 后、或点到别处时收回（由主屏调 [collapse]）。
 * - 读屏：整个标签读成「会话 名字，当前，运行中」，另有自定义操作「关闭会话」，不用长按手势也能关；
 *   方向键长按确认键同样露出 ×，焦点移到 × 上，× 有焦点时不自动收回。
 */
class SessionTab(
    context: Context,
    val name: String,
    private val onSelect: () -> Unit,
    private val onClose: () -> Unit,
    /** 放在玻璃胶囊里（界面主题 Liquid Glass）：当前标签是半透明的滑块，圆角和胶囊同心。 */
    private val glass: Boolean = false,
) : LinearLayout(context) {

    var active: Boolean = false
        set(v) { if (field != v) { field = v; applyState() } }

    /** 是否在「运行中」（主屏按输出时间设置）。 */
    var running: Boolean = false
        private set

    /** 最近一次有输出的时间（uptimeMillis）。 */
    private var lastOutput = 0L
    private var runningSince = 0L

    /** 这个会话有请求在等批准（主屏按待批准列表设置）。 */
    var waiting: Boolean = false
        set(v) { if (field != v) { field = v; updateIcon(); updateDescription() } }

    /** 批准结果闪到什么时候（uptimeMillis）。 */
    private var flashing = false
    private val endFlash = Runnable { flashing = false; updateIcon() }

    /** × 露出的程度，0 收起，1 完全露出。 */
    private var reveal = 0f
    private val revealSpring = UiSpring { setReveal(it) }
    val revealed: Boolean get() = reveal > 0f && revealTarget
    private var revealTarget = false

    private val icon = StrokeIcon(StrokeIcon.Shape.TERMINAL, Palette.TEXT_DIM, dp(20))
    private val label = TextView(context)
    private val closeClip = FrameLayout(context)
    val closeButton = ImageButton(context)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()

    private val padStart = dp(10)
    private val padEndActive = dp(12)
    private val padEndInactive = dp(12)
    /** 露出 × 时右边不留内边距：× 块贴住右端。 */
    private val padEndRevealed = 0
    private val gap = dp(8)
    /** 名字和 × 块之间。 */
    private val closeGap = dp(10)
    /** 标签看上去高 36，能点到的范围上下各多 6（共 48）：底色、水波纹、裁剪都往里收这么多。 */
    private val vInset = dp((TOUCH_DP - FACE_DP) / 2)
    /** × 块的宽 = 标签看上去的高（36），高跟着标签走。 */
    private val closeSize = dp(36)
    private val corner = dp(if (glass) FACE_DP / 2 else 10).toFloat()

    private val autoCollapse = Runnable { autoCollapse() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setWillNotDraw(false)
        minimumHeight = dp(TOUCH_DP)
        // 按下 / 方向键焦点的反馈：圆角 10 的水波纹
        foreground = RippleDrawable(
            ColorStateList.valueOf(Palette.RIPPLE), null,
            InsetDrawable(GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = corner }, 0, vInset, 0, vInset),
        )
        addView(ImageView(context).apply {
            setImageDrawable(icon)
            scaleType = ImageView.ScaleType.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(dp(20), dp(20)))
        addView(label.apply {
            text = name
            textSize = 14f
            maxLines = 1
            includeFontPadding = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(WRAP, WRAP).apply { marginStart = gap })
        // × 块铺满外面那一层，那一层按露出程度变宽：× 块跟着变宽（圆角超过半宽时自动收成半圆），
        // 看起来是标签右端长出一块
        closeButton.apply {
            setImageDrawable(Icon(Icon.Kind.CLOSE, Palette.TEXT, dp(16), 2.2f))
            scaleType = ImageView.ScaleType.CENTER
            background = RippleDrawable(
                ColorStateList.valueOf(Palette.RIPPLE),
                InsetDrawable(GradientDrawable().apply { setColor(Palette.FILL_2); cornerRadius = corner }, 0, vInset, 0, vInset), null,
            )
            contentDescription = context.getString(R.string.main_tab_close_desc, name)
            setOnClickListener { collapse(animate = false); onClose() }
            setOnFocusChangeListener { _, has -> if (!has) scheduleCollapse() }
        }
        closeClip.addView(closeButton, FrameLayout.LayoutParams(MATCH, MATCH))
        closeClip.visibility = GONE
        addView(closeClip, LayoutParams(0, MATCH))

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
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.main_tab_switch)))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, context.getString(R.string.main_tab_show_close)))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.antty_action_close_session, context.getString(R.string.main_close_session)))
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
        icon.color = if (active) Palette.TEXT else Palette.TEXT_DIM
        label.setTextColor(if (active) Palette.TEXT else Palette.TEXT_DIM)
        label.typeface = UiType.MEDIUM
        isSelected = active
        updatePadding()
        updateDescription()
        invalidate()
    }

    private fun updateIcon() {
        if (flashing) return
        icon.setState(when {
            waiting -> StrokeIcon.State.WAITING
            running -> StrokeIcon.State.RUNNING
            else -> StrokeIcon.State.IDLE
        })
        if (!waiting && !running) icon.loopMs = -1
    }

    /** 新开的会话：图标从顶栏的 `+` 变成 `>_`。 */
    fun bornFromPlus() {
        icon.setState(StrokeIcon.State.NEW, animate = false)
        flashing = true
        postDelayed(endFlash, BORN_MS)
    }

    /** 用户批准 / 拒绝了这个会话的请求：闪一下结果再回到平时的样子。 */
    fun flash(allowed: Boolean) {
        removeCallbacks(endFlash)
        flashing = true
        icon.setState(if (allowed) StrokeIcon.State.DONE else StrokeIcon.State.OFF)
        postDelayed(endFlash, FLASH_MS)
    }

    private fun updateDescription() {
        contentDescription = buildString {
            append(context.getString(R.string.main_tab_desc, name))
            if (active) append(context.getString(R.string.main_list_sep)).append(context.getString(R.string.main_tab_current))
            if (running) append(context.getString(R.string.main_list_sep)).append(context.getString(R.string.main_tab_running))
            if (waiting) append(context.getString(R.string.main_list_sep)).append(context.getString(R.string.main_tab_waiting))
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
        updateIcon()
        updateDescription()
        return true
    }

    /**
     * 每帧调一次：给图标的循环动画喂时间；超过 [RUNNING_MS] 没输出就停下。系统关了动画时只画静止的样子。
     * 返回是否还要下一帧。
     */
    fun tick(now: Long): Boolean {
        if (running && now - lastOutput >= RUNNING_MS) {
            running = false
            updateIcon()
            updateDescription()
        }
        if (!running && !waiting) return false
        // 等待可能长达几分钟：循环动画约 30 帧就够，不跟着 120 Hz 重画
        icon.loopMs = if (ValueAnimator.areAnimatorsEnabled()) (now - runningSince) / LOOP_STEP_MS * LOOP_STEP_MS else -1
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
        if (!animate || !isAttachedToWindow) revealSpring.snapTo(target)
        else revealSpring.animateTo(target, if (target > reveal) REVEAL_OMEGA else HIDE_OMEGA)
    }

    private fun setReveal(f: Float) {
        reveal = f
        closeClip.layoutParams = (closeClip.layoutParams as LayoutParams).apply {
            width = Math.round(closeSize * f)
            marginStart = Math.round(closeGap * f)
        }
        closeClip.visibility = if (f > 0f) VISIBLE else GONE
        // × 图标在后半段淡入：块还窄的时候只看到底色长出来
        closeButton.imageAlpha = (255 * ((f - 0.4f) / 0.6f).coerceIn(0f, 1f)).toInt()
        updatePadding()
        invalidate()
        // 伸长的过程中整条都要看得见（标签栏可以横向滚动）：见 onLayout
    }

    /**
     * × 往外长的每一帧都在量完新宽度之后把整条标签滚进来（立即滚，跟着块一起长）。
     * 不能等长完再平滑滚一次：那时手指常常还按着，抬起时 HorizontalScrollView 的 springBack 会把进行中的平滑滚动停掉，
     * 标签栏放不下时最右边标签的 × 就一直露不出来（真机发现）。
     */
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (revealTarget && reveal > 0f) post {
            if (revealTarget) requestRectangleOnScreen(android.graphics.Rect(0, 0, width, height), true)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(autoCollapse)
        removeCallbacks(endFlash)
        flashing = false
        updateIcon()
        icon.settle()
        // 自动收回的计时没了，不能停在露出的样子：直接收起
        revealTarget = false
        revealSpring.snapTo(0f)
        super.onDetachedFromWindow()
    }

    // ---------- 绘制 ----------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rect.set(0f, vInset.toFloat(), w.toFloat(), (h - vInset).toFloat())
        clip.reset()
        clip.addRoundRect(rect, corner, corner, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        if (active || reveal > 0f) {
            fillPaint.color = if (glass) Palette.GLASS_FILL else Palette.FILL
            canvas.drawRoundRect(rect, corner, corner, fillPaint)
        }
        super.onDraw(canvas)
    }

    override fun dispatchDraw(canvas: Canvas) {
        canvas.save()
        canvas.clipPath(clip)
        super.dispatchDraw(canvas)
        canvas.restore()
    }

    private fun lerp(a: Int, b: Int, f: Float) = (a + (b - a) * f).toInt()
    private fun dp(v: Float) = context.dp(v)

    companion object {
        /** 能点到的高和看上去的高（dp）。 */
        const val TOUCH_DP = 48
        const val FACE_DP = 36
        /** 多久没输出就不算「运行中」。 */
        const val RUNNING_MS = 2000L
        /** 批准结果停多久；`+` 停多久再变成 `>_`。 */
        private const val FLASH_MS = 1100L
        private const val BORN_MS = 160L
        private const val LOOP_STEP_MS = 33L
        /** 露出 × 后多久自动收回。 */
        const val REVEAL_MS = 4000L
        /** 露出 / 收回的弹簧固有频率（见 [UiSpring]），和「+」选单的展开 / 收起一致。 */
        private const val REVEAL_OMEGA = 24f
        private const val HIDE_OMEGA = 30f
        private const val WRAP = LayoutParams.WRAP_CONTENT
        private const val MATCH = LayoutParams.MATCH_PARENT
    }
}
