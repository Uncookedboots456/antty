package dev.antty.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 顶栏右边的「+」和它长按展开的选单（打磨稿 01f，时间和曲线照稿里的交互演示）。
 *
 * - 没有边框，只有一个 24dp 的加号（描边 2.2）。点按：直接新建默认环境 [onNew]。
 * - 按下 0–150 ms：强调色深底的圆 0.6→1 放大淡入，加号转 45° 变成 ×（减速曲线）。
 * - 按住 350 ms 判定长按，轻振一下；圆 → 圆角矩形选单（44×44 半径 22 → 220×148 半径 14），
 *   宽、高、圆角、底色同一条曲线，260 ms；选项不跟着形变，延迟 80 ms、120 ms 淡入。
 * - 收起 180 ms 原路返回（加速曲线），加号转回 0°。点加号、点选单外面、返回键都收起。
 *
 * 这一层铺满主屏（主屏外层 FrameLayout 的浮层），加号也画在这一层里，顶栏只留一个同样大的空位：
 * 选单要盖住顶栏和输出区，加号又得在选单上面。没展开时，加号以外的地方不接触摸，照常传给下面。
 *
 * 读屏 / 方向键：点击 = 新建，长按（操作名「选择环境」）= 展开选单，展开后焦点落到第一项。
 */
class PlusMenu(
    context: Context,
    defaultLabel: String,
    private val onNew: () -> Unit,
    private val onSsh: () -> Unit,
    private val onEngine: (() -> Unit)? = null,
) : FrameLayout(context) {

    private enum class Phase { IDLE, PRESS, OPEN }
    private var phase = Phase.IDLE
    val isOpen: Boolean get() = phase == Phase.OPEN

    /** 加号（顶栏里留出同样位置的空位）。 */
    val plus = ImageButton(context)
    private val plusIcon = Icon(Icon.Kind.PLUS, Palette.TEXT, dp(24), 2.2f)
    private val box = FrameLayout(context)
    private val items = LinearLayout(context)
    private val firstItem: View

    private val boxW = dp(BOX_W)
    private val boxH = dp(BOX_PAD + ITEM_H * (if (onEngine != null) 3 else 2))
    private val small = dp(PLUS)
    /** 形变进度：0 = 44 的圆，1 = 展开的选单。 */
    private var morph = 0f
    private var morphAnim: ValueAnimator? = null

    private val dec = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val emph = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    private val acc = PathInterpolator(0.3f, 0f, 1f, 1f)

    private val longPress = Runnable { open(fromTouch = true) }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    /** 展开时按下加号是「收起」，这一下的抬起不再算点按。 */
    private var swallowGesture = false

    init {
        // 选单：固定 220×148 的视图，靠轮廓（outline）裁出当前大小，右上角对齐加号
        box.apply {
            visibility = INVISIBLE
            setBackgroundColor(Palette.ACCENT_SOFT)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val w = lerp(small, boxW, morph)
                    val h = lerp(small, boxH, morph)
                    val r = lerp(dp(22).toFloat(), dp(14).toFloat(), morph)
                    outline.setRoundRect(boxW - w, 0, boxW, h, r)
                }
            }
            // 按下时的圆从加号中心放大
            pivotX = boxW - small / 2f
            pivotY = small / 2f
            // 展开时点在选单的空白处不算「点到外面」；收起动画途中不挡下面
            setOnTouchListener { _, _ -> phase == Phase.OPEN }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        items.apply {
            orientation = LinearLayout.VERTICAL
            alpha = 0f
            visibility = INVISIBLE
        }
        firstItem = item(Icon(Icon.Kind.TERMINAL, Palette.ACCENT_FG, dp(18)), defaultLabel, Palette.TEXT, todo = false) {
            collapse(); onNew()
        }
        items.addView(firstItem, LinearLayout.LayoutParams(dp(BOX_W), dp(44)))
        items.addView(item(LinesIcon(Palette.TEXT_DIM, dp(18)), "SSH 主机…", Palette.TEXT_DIM, todo = true) {
            collapse(); onSsh()
        }, LinearLayout.LayoutParams(dp(BOX_W), dp(44)))
        if (onEngine != null) items.addView(item(Icon(Icon.Kind.TERMINAL, Palette.TEXT, dp(18)), "新引擎（测试）", Palette.TEXT, todo = false) {
            collapse(); onEngine.invoke()
        }, LinearLayout.LayoutParams(dp(BOX_W), dp(44)))
        box.addView(items, LayoutParams(dp(BOX_W), LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { topMargin = dp(52) })
        addView(box, LayoutParams(boxW, boxH, Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(8) })

        plus.apply {
            setImageDrawable(plusIcon)
            scaleType = ImageView.ScaleType.CENTER
            // 方向键焦点的反馈（手指按下的反馈是下面那个圆，不走水波纹：触摸由 onPlusTouch 自己处理）
            background = RippleDrawable(
                ColorStateList.valueOf(Themes.blend(Palette.BAR, Palette.TEXT, 0.18f)), null,
                GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) },
            )
            // 选单有阴影（elevation），加号要画在它上面，自己不要阴影
            outlineProvider = null
            translationZ = dp(12).toFloat()
            contentDescription = "新建会话"
            setOnClickListener { if (isOpen) collapse() else onNew() }
            setOnLongClickListener { if (!isOpen) open(fromTouch = false); true }
            setOnTouchListener { _, e -> onPlusTouch(e) }
            accessibilityDelegate = object : AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    if (isOpen) {
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "收起选单"))
                        info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
                    } else {
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "新建会话"))
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, "选择环境"))
                    }
                }
            }
        }
        addView(plus, LayoutParams(small, small, Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(8) })
    }

    // ---------- 触摸 ----------

    private fun onPlusTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (phase == Phase.OPEN) {
                    swallowGesture = true
                    collapse()
                } else {
                    swallowGesture = false
                    press()
                    postDelayed(longPress, LONG_PRESS_MS)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val out = e.x < -touchSlop || e.y < -touchSlop || e.x > plus.width + touchSlop || e.y > plus.height + touchSlop
                if (out && phase == Phase.PRESS) cancelPress()
            }
            MotionEvent.ACTION_UP -> {
                if (!swallowGesture && phase == Phase.PRESS) {
                    // 松手早于 350 ms = 点按：圆圈 120 ms 淡出，新建默认环境
                    removeCallbacks(longPress)
                    release(fadeMs = 120)
                    plus.performClick()
                }
                swallowGesture = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (phase == Phase.PRESS) cancelPress()
                swallowGesture = false
            }
        }
        return true
    }

    /** 展开时点到选单外面：收起，这一下不再传给下面。没展开时不接。 */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (phase != Phase.OPEN && !swallowOutside) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) { swallowOutside = true; collapse() }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) swallowOutside = false
        return true
    }
    private var swallowOutside = false

    // ---------- 动画 ----------

    /** 按下：圆 0.6→1 放大淡入，加号转 45°。 */
    private fun press() {
        phase = Phase.PRESS
        morphAnim?.cancel()
        setMorph(0f)
        box.animate().cancel()
        box.visibility = VISIBLE
        box.alpha = 0f
        box.scaleX = 0.6f
        box.scaleY = 0.6f
        box.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).setInterpolator(dec).setListener(null).start()
        rotatePlus(open = true, 150, dec)
    }

    private fun cancelPress() {
        removeCallbacks(longPress)
        release(fadeMs = 180)
    }

    /** 回到静止：圆淡出、缩回，加号转回。 */
    private fun release(fadeMs: Long) {
        phase = Phase.IDLE
        box.animate().cancel()
        box.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(fadeMs).setInterpolator(acc)
            .setListener(hideWhenDone()).start()
        rotatePlus(open = false, 180, acc)
    }

    /** 展开选单。[fromTouch] 是手指长按（轻振）；方向键 / 读屏时把焦点放到第一项。 */
    private fun open(fromTouch: Boolean) {
        if (phase == Phase.OPEN) return
        if (phase == Phase.IDLE) {
            // 方向键 / 读屏的长按没有按下阶段：直接从圆开始
            box.animate().cancel()
            box.visibility = VISIBLE
            box.alpha = 1f
            box.scaleX = 1f
            box.scaleY = 1f
            rotatePlus(open = true, 150, dec)
        }
        phase = Phase.OPEN
        if (fromTouch) plus.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        animateMorph(1f, 260, emph)
        items.animate().cancel()
        items.visibility = VISIBLE
        items.animate().alpha(1f).setStartDelay(80).setDuration(120).setInterpolator(android.view.animation.DecelerateInterpolator())
            .setListener(null).start()
        plus.contentDescription = "收起选单"
        if (!fromTouch) post {
            firstItem.requestFocus()
            val am = context.getSystemService(AccessibilityManager::class.java)
            if (am?.isTouchExplorationEnabled == true) {
                firstItem.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
            }
        }
    }

    /** 收起：180 ms 原路返回。 */
    fun collapse() {
        if (phase != Phase.OPEN) return
        phase = Phase.IDLE
        val focusInside = items.hasFocus()
        plus.contentDescription = "新建会话"
        items.animate().cancel()
        items.animate().alpha(0f).setStartDelay(0).setDuration(80).setInterpolator(LinearInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { if (phase != Phase.OPEN) items.visibility = INVISIBLE }
            }).start()
        animateMorph(0f, 180, acc)
        box.animate().cancel()
        box.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(180).setInterpolator(acc)
            .setListener(hideWhenDone()).start()
        rotatePlus(open = false, 180, acc)
        if (focusInside) plus.requestFocus()
    }

    private fun hideWhenDone() = object : AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: Animator) {
            if (phase == Phase.IDLE) {
                box.visibility = INVISIBLE
                setMorph(0f)
            }
        }
    }

    private fun rotatePlus(open: Boolean, ms: Long, curve: android.animation.TimeInterpolator) {
        // 颜色直接切（稿里没有颜色过渡），转角走动画
        plusIcon.color = if (open) Palette.ACCENT_FG else Palette.TEXT
        plus.animate().cancel()
        plus.animate().rotation(if (open) 45f else 0f).setDuration(ms).setInterpolator(curve).start()
    }

    private fun animateMorph(target: Float, ms: Long, curve: android.animation.TimeInterpolator) {
        morphAnim?.cancel()
        morphAnim = ValueAnimator.ofFloat(morph, target).apply {
            duration = ms
            interpolator = curve
            addUpdateListener { setMorph(it.animatedValue as Float) }
            start()
        }
    }

    /** 宽、高、圆角、底色、阴影一起按同一个进度走。 */
    private fun setMorph(p: Float) {
        morph = p
        box.setBackgroundColor(Themes.blend(Palette.ACCENT_SOFT, Palette.MENU_BG, p))
        box.elevation = dp(8) * p
        box.invalidateOutline()
    }

    // ---------- 选项 ----------

    private fun item(icon: Drawable, text: String, color: Int, todo: Boolean, onClick: () -> Unit): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            background = RippleDrawable(
                ColorStateList.valueOf(Themes.blend(Palette.MENU_BG, Palette.TEXT, 0.18f)), null,
                GradientDrawable().apply { setColor(Color.WHITE) },
            )
            isFocusable = true
            contentDescription = if (todo) "$text，还没做" else text
            setOnClickListener { onClick() }
            addView(ImageView(context).apply {
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(TextView(context).apply {
                this.text = text
                textSize = 14f
                maxLines = 1
                setTextColor(color)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
            if (todo) addView(TextView(context).apply {
                this.text = "还没做"
                textSize = 11f
                maxLines = 1
                setTextColor(Palette.TEXT_DIM)
                background = context.rounded(0, 999f, Palette.OUTLINE, strokeDp = 1f, dashed = true)
                setPadding(dp(8), dp(2), dp(8), dp(2))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }

    /** SSH 选项的图标：三行字（稿里的 M4 7h16 M4 12h16 M4 17h10）。 */
    private class LinesIcon(private val color: Int, private val sizePx: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2f
            this.color = color
        }
        override fun getIntrinsicWidth() = sizePx
        override fun getIntrinsicHeight() = sizePx
        override fun draw(canvas: Canvas) {
            val b = bounds
            val s = minOf(b.width(), b.height()) / 24f
            canvas.save()
            canvas.translate(b.exactCenterX() - 12 * s, b.exactCenterY() - 12 * s)
            canvas.scale(s, s)
            canvas.drawLine(4f, 7f, 20f, 7f, paint)
            canvas.drawLine(4f, 12f, 20f, 12f, paint)
            canvas.drawLine(4f, 17f, 14f, 17f, paint)
            canvas.restore()
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPress)
        morphAnim?.cancel()
        super.onDetachedFromWindow()
    }

    private fun lerp(a: Int, b: Int, f: Float) = (a + (b - a) * f).toInt()
    private fun lerp(a: Float, b: Float, f: Float) = a + (b - a) * f

    companion object {
        const val PLUS = 44
        const val BOX_W = 220
        /** 选单高 = 52（顶部让出加号）+ 每项 44 + 底 8。 */
        const val BOX_PAD = 60
        const val ITEM_H = 44
        const val LONG_PRESS_MS = 350L
    }
}
