package dev.antty.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import dev.antty.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * 开屏动画的时间线（画布「开屏 v1.0（2026-12-25）」），全是纯函数，e 是终端准备好之后的毫秒数。
 * 收笔 0–140 → 竖笔飞去提示符 110–350 → 遮罩退掉、界面就位 150–350。
 */
object SplashMotion {
    const val LAND_MS = 378f
    const val CALM_MS = 130f

    private fun clamp(x: Float) = x.coerceIn(0f, 1f)
    fun smooth(x: Float): Float = clamp(x).let { it * it * (3 - 2 * it) }
    private fun out(x: Float) = 1 - (1 - clamp(x)).pow(3.6f)

    /** 斜笔缩进拐角，圆点滑进拐角 */
    fun tuck(e: Float) = smooth(e / 140)
    /** 竖笔的头 */
    fun fly(e: Float) = out((e - 110) / 240)
    /** 拖着的尾巴 */
    fun tail(e: Float) = out((e - 138) / 240)
    /** 遮罩退掉多少 */
    fun reveal(e: Float) = smooth((e - 150) / 200)
    fun calm(e: Float) = smooth(e / 120)

    /** 安装进度依次填亮 圆点、斜笔、竖笔，各自填了多少 */
    fun fill(p: Float) = Triple(clamp(p / .12f), clamp((p - .12f) / .5f), clamp((p - .62f) / .38f))
}

/**
 * 开屏：标志停在正中，终端好了就把斜笔和圆点收进右边那一竖，那一竖飞到提示符后面变成真光标。
 * 底是固定的深灰到淡灰渐变，不跟壁纸取色，也不跟配色主题。
 * Android 12 起接在系统自带的开屏后面（[takeOver] 照它的图标对齐），更老的版本接在窗口背景 splash_window 后面。
 */
@SuppressLint("ViewConstructor")
class SplashView(context: Context, private val mono: android.graphics.Typeface, systemSplash: Boolean) : View(context) {

    /** 遮罩退掉多少（0..1），主屏的顶栏、底栏跟着就位 */
    var onReveal: ((Float) -> Unit)? = null
    /** 落到光标的位置了：换成真光标 */
    var onLand: (() -> Unit)? = null
    /** 演完了，可以拿掉 */
    var onEnd: (() -> Unit)? = null
    /** 被点了一下 */
    var onTouch: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    /** 图标 108 网格里的一格是多少像素 */
    private var unit = 2.3f * density
    private var centerX = Float.NaN
    private var centerY = Float.NaN

    private val dark = context.getColor(R.color.splash_dark)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val ground = Paint().apply { isDither = true }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()
    private val wedge = Path()

    private var last = 0L
    /** 渐变亮起来多少：系统开屏只有纯色底，接手后再亮 */
    private var glow = if (systemSplash) 0f else 1f
    private var gradientOn = !systemSplash
    /** 系统的开屏已经交过来了，可以开始动 */
    val active: Boolean get() = gradientOn

    private var status: String? = null
    private var statusSince = 0L
    private var wait = 0f
    /** 安装进度；读不到时为 null，标志慢慢呼吸 */
    private var progress: Float? = null
    private var shown = 0f

    private var startedAt = 0L
    private var calm = false
    private var landed = false
    private var ended = false
    private var target = RectF()
    private var targetColor = Color.WHITE
    private var targetRadius = 0f

    init {
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    val finishing: Boolean get() = startedAt != 0L

    /**
     * 系统的开屏交过来：[cx]、[cy] 是图标中心（这个视图里的像素），[size] 是图标视图的边长
     * （可见圆的直径，图本身按它的 1.5 倍画）。照着画，看不出换手 */
    fun takeOver(cx: Float, cy: Float, size: Float) {
        centerX = cx
        centerY = cy
        unit = size * 1.5f / MARK_VIEWPORT
        brighten()
    }

    fun brighten() {
        // 压暗、写字都从交过来之后算起，免得交接的那一下闪
        if (!gradientOn) statusSince = SystemClock.uptimeMillis()
        gradientOn = true
        invalidate()
    }

    /** 要等一会儿：标志压暗，下面写在做什么；[p] 是真实进度，不知道就传 null */
    fun waiting(what: String, p: Float?) {
        if (finishing) return
        if (status == null) statusSince = SystemClock.uptimeMillis()
        status = what
        progress = p
        invalidate()
    }

    /** 不用等了，标志恢复 */
    fun ready() {
        if (progress != null) progress = 1f
        status = null
        invalidate()
    }

    /** 飞到 [at]（这个视图里的像素），变成颜色 [color]（带不透明度）、圆角 [radius] 的光标 */
    fun landOn(at: RectF, color: Int, radius: Float) {
        if (finishing) return
        target.set(at)
        targetColor = color
        targetRadius = radius
        calm = !ValueAnimator.areAnimatorsEnabled()
        startedAt = SystemClock.uptimeMillis()
        invalidate()
    }

    /** 没有落点（出错、没有会话）或者关了动画：直接淡出 */
    fun fadeOut() {
        if (finishing) return
        calm = true
        startedAt = SystemClock.uptimeMillis()
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 吃掉这一下：底下的按钮还看不见，不能让人误点
        if (event.actionMasked == MotionEvent.ACTION_DOWN) onTouch?.invoke()
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        ground.shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
            intArrayOf(dark, context.getColor(R.color.splash_mid), context.getColor(R.color.splash_light)),
            floatArrayOf(0f, .62f, 1f), Shader.TileMode.CLAMP)
        // 转屏、分屏之后按新的正中算
        if (oldw != 0) { centerX = Float.NaN; centerY = Float.NaN }
    }

    override fun onDraw(canvas: Canvas) {
        if (ended) return
        val now = SystemClock.uptimeMillis()
        val dt = if (last == 0L) 0f else (now - last).coerceAtMost(50L).toFloat()
        last = now
        val cx = if (centerX.isNaN()) width / 2f else centerX
        val cy = if (centerY.isNaN()) height / 2f else centerY
        val u = unit
        fun x(v: Float) = cx + (v - 54) * u
        fun y(v: Float) = cy + (v - 54) * u

        val e = if (finishing) (now - startedAt).toFloat() else 0f
        val reveal = if (!finishing) 0f else if (calm) SplashMotion.calm(e) else SplashMotion.reveal(e)

        // 底
        if (gradientOn && glow < 1f) glow = (glow + dt / GLOW_MS).coerceAtMost(1f)
        val a = 1 - reveal
        if (a > 0f) {
            if (glow < 1f) canvas.drawColor(Color.argb((a * 255).toInt(), Color.red(dark), Color.green(dark), Color.blue(dark)))
            if (glow > 0f) {
                ground.alpha = (a * SplashMotion.smooth(glow) * 255).toInt()
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), ground)
            }
        }

        // 等安装：压暗标志，按进度填亮
        val waitGoal = if (status != null && gradientOn && now - statusSince >= WAIT_AFTER_MS && !finishing) 1f else 0f
        wait = if (waitGoal > wait) (wait + dt / 250f).coerceAtMost(1f) else (wait - dt / 120f).coerceAtLeast(waitGoal)
        val k = SplashMotion.smooth(wait)
        progress?.let { p -> shown += (max(p, shown) - shown) * (1 - exp(-dt / 140f)) }

        if (calm && finishing) canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (a * 255).toInt())
        val dim = if (progress == null) .4f + .2f * cos((now - statusSince) / 1600f * 2 * PI.toFloat()) else .22f
        val base = 1 + (dim - 1) * k
        if (base < 1f) canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (base * 255).toInt())
        drawMark(canvas, if (calm) 0f else e, u, ::x, ::y)
        if (base < 1f) canvas.restore()
        if (k > 0f) {
            if (progress != null) {
                val (f1, f2, f3) = SplashMotion.fill(shown)
                stroke.strokeWidth = STROKE * u
                stroke.alpha = (k * f1 * 255).toInt()
                canvas.drawPoint(x(DOT_X), y(DOT_Y), stroke)
                stroke.alpha = (k * 255).toInt()
                if (f2 > 0f) canvas.drawLine(x(DOT_X), y(FOOT_Y), x(DOT_X + (JOINT_X - DOT_X) * f2), y(FOOT_Y + (JOINT_Y - FOOT_Y) * f2), stroke)
                if (f3 > 0f) canvas.drawLine(x(JOINT_X), y(JOINT_Y), x(JOINT_X), y(JOINT_Y + (FOOT_Y - JOINT_Y) * f3), stroke)
                stroke.alpha = 255
            }
            text.alpha = (k * 255).toInt()
            text.typeface = UiType.weight(500)
            text.textSize = 15 * density
            status?.let { lastStatus = it }
            canvas.drawText(lastStatus, cx, cy + 118 * density, text)
            if (progress != null) {
                text.typeface = mono
                text.textSize = 13 * density
                canvas.drawText("${(shown * 100).toInt()}%", cx, cy + 142 * density, text)
            }
        }
        if (calm && finishing) canvas.restore()

        if (finishing) {
            onReveal?.invoke(reveal)
            if (!calm && !landed && e >= SplashMotion.LAND_MS) { landed = true; onLand?.invoke() }
            // 真光标画出来之前多留两帧，免得中间空一下
            if (e >= if (calm) SplashMotion.CALM_MS else SplashMotion.LAND_MS + HOLD_MS) {
                ended = true
                post { onEnd?.invoke() }
                return
            }
        }
        if (finishing || status != null || wait > 0f || (gradientOn && glow < 1f)) postInvalidateOnAnimation()
    }

    private var lastStatus = ""

    private fun drawMark(canvas: Canvas, e: Float, u: Float, x: (Float) -> Float, y: (Float) -> Float) {
        val tuck = SplashMotion.tuck(e)
        val fly = SplashMotion.fly(e)
        val jx = x(JOINT_X)
        val jy = y(JOINT_Y)
        val w0 = STROKE * u
        if (fly <= 0f) {
            // 圆点和斜笔往拐角收
            stroke.strokeWidth = w0 * (1 - .45f * tuck)
            canvas.drawPoint(mix(x(DOT_X), jx, tuck), mix(y(DOT_Y), jy, tuck), stroke)
            stroke.strokeWidth = w0 * (1 - .25f * tuck)
            canvas.drawLine(mix(x(DOT_X), jx, tuck), mix(y(FOOT_Y), jy, tuck), jx, jy, stroke)
        }
        // 竖笔：沿一道小弧飞过去，边飞边缩成光标
        val cy0 = y((JOINT_Y + FOOT_Y) / 2)
        val arc = 26 * density
        fun px(p: Float) = mix(jx, target.centerX(), p) + arc * sin(PI.toFloat() * p)
        fun py(p: Float) = mix(cy0, target.centerY(), p)
        val hx = px(fly)
        val hy = py(fly)
        val w = mix(w0, target.width(), fly)
        val h = mix(STROKE * u + (FOOT_Y - JOINT_Y) * u, target.height(), fly)
        val color = Themes.blend(targetColor or 0xff000000.toInt(), Color.WHITE, 1 - fly)
        val alpha = mix(255f, Color.alpha(targetColor).toFloat(), fly).toInt()
        fill.color = color
        if (fly > 0f && fly < .995f) {
            val late = SplashMotion.tail(e)
            val tx = px(late)
            val ty = py(late)
            val len = hypot(hx - tx, hy - ty).coerceAtLeast(1f)
            val nx = -(hy - ty) / len * w * .42f
            val ny = (hx - tx) / len * w * .42f
            wedge.rewind()
            wedge.moveTo(hx + nx, hy + ny)
            wedge.lineTo(hx - nx, hy - ny)
            wedge.lineTo(tx, ty)
            wedge.close()
            fill.alpha = (alpha * .42f).toInt()
            canvas.drawPath(wedge, fill)
        }
        fill.alpha = alpha
        rect.set(hx - w / 2, hy - h / 2, hx + w / 2, hy + h / 2)
        val r = mix(w0 / 2, targetRadius, fly)
        canvas.drawRoundRect(rect, r, r, fill)
    }

    private fun mix(a: Float, b: Float, p: Float) = a + (b - a) * p

    companion object {
        /** 这个进程里演过（或者跳过）了：从后台回来、重建界面时不再演 */
        var played = false

        /** res/drawable/splash_mark.xml 的视口边长 */
        private const val MARK_VIEWPORT = 125.2174f
        // 图标 108 网格里的几个点：圆点、斜笔的脚、拐角、竖笔的脚，笔画粗 18.7
        private const val DOT_X = 41.61f
        private const val DOT_Y = 37.48f
        private const val JOINT_X = 66.39f
        private const val JOINT_Y = 45.74f
        private const val FOOT_Y = 70.52f
        private const val STROKE = 18.7f

        private const val GLOW_MS = 160f
        private const val WAIT_AFTER_MS = 300L
        private const val HOLD_MS = 48f
    }
}
