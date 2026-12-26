package dev.antty.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.exp

/**
 * 设计稿里的线条图标（24 格坐标），直接用 Canvas 画，不引入图标库。
 *
 * [strokeWidth] 是 24 格里的描边宽度，默认 2；打磨稿里工具行的方向键用 2.4，功能键和「+」用 2.2。
 * [color] 可以随时改（会话标签切换选中态时不用重建图标）。
 *
 * 会话标签的「运行中」光标闪烁：用 [Kind.TERMINAL]，按 1 秒一跳把 [cursorAlpha] 在 255 和 0 之间切换，
 * 只有光标那一笔（12.5,15 → 17,15）跟着变，框和 `>` 不动。也可以分两层叠 [Kind.TERMINAL_NO_CURSOR]
 * 和 [Kind.TERMINAL_CURSOR]，三者画出来的位置完全一样。
 */
class Icon(
    kind: Kind,
    color: Int,
    private val sizePx: Int,
    private val strokeWidth: Float = 2f,
) : Drawable() {

    enum class Kind {
        MENU, PLUS, KEYBOARD, CHEVRON_DOWN, ARROW_UP,
        // 设置页（画布 08）：返回、搜索、进入下一级，以及首页每一项的图标
        BACK, SEARCH, CHEVRON_RIGHT, CHECK, CLOSE,
        PROMPT, LAYOUT, SCROLLBACK, PALETTE, FONT, DAEMON, LAYERS, KEY, CODE, SHIELD, FILE, PULSE,
        // 界面 v1.0：设置入口（滑块）、终端引擎（芯片）、光标、警告、删除、手机（adb）、身份、电池、文件夹、虚拟机、图片、说明
        SLIDERS, CHIP, CURSOR, ALERT, SHIELD_ALERT, TRASH, PHONE, USER, BATTERY, FOLDER, CUBE, IMAGE, INFO,
        // 语言：地球
        GLOBE,
        // 终端大小：固定 / 跟随屏幕、放大 / 还原、设置项
        LOCK, UNLOCK, ZOOM_IN, ZOOM_OUT, RESIZE,
        // 会话标签（打磨稿 01）：圆角终端框 + `>` + 光标；光标那一笔可以单独画（见类注释）
        TERMINAL, TERMINAL_NO_CURSOR, TERMINAL_CURSOR,
        // 内置键盘（打磨稿 01b）：工具行的方向键、收起键盘，功能键 ⇧ ⌫ ⇥ ↵
        CHEVRON_LEFT, CHEVRON_UP, KEYBOARD_HIDE, SHIFT, BACKSPACE, TAB, ENTER,
    }

    /** 画哪个图标；改了立刻重画。 */
    var kind: Kind = kind
        set(v) { if (field != v) { field = v; invalidateSelf() } }

    /** 描边颜色；改了立刻重画。 */
    var color: Int = color
        set(v) { if (field != v) { field = v; invalidateSelf() } }

    /** 只对 [Kind.TERMINAL] 的光标那一笔生效（0..255），用来做「运行中」的闪烁。 */
    var cursorAlpha: Int = 255
        set(v) { val c = v.coerceIn(0, 255); if (field != c) { field = c; invalidateSelf() } }

    /** 点按时播一次的动作（[play]），0..1；负数 = 静止。 */
    private var motion = -1f
    private var player: ValueAnimator? = null

    /** 播一次这个图标自己的动作（没有动作的图标不动）。连点从头来，不排队；系统关了动画就不播。 */
    fun play(delayMs: Long = 0) {
        if (kind !in MOVING || !ValueAnimator.areAnimatorsEnabled()) return
        player?.cancel()
        player = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PLAY_MS
            startDelay = delayMs
            interpolator = LinearInterpolator()
            addUpdateListener { motion = it.animatedValue as Float; invalidateSelf() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { motion = -1f; invalidateSelf() }
            })
            start()
        }
    }

    /** 从 [delay] 开始走出去再弹回来：0 → 1 → 0，回程欠阻尼（越过一点再停）。 */
    private fun kick(delay: Float = 0f): Float {
        val t = (motion - delay) / (1f - delay)
        if (motion < 0f || t <= 0f || t >= 1f) return 0f
        if (t < 0.28f) { val u = t / 0.28f; return u * u * (3 - 2 * u) }
        val u = (t - 0.28f) / 0.72f
        return exp(-6f * u) * cos(9f * u)
    }

    /** 信号笔的颜色：播放时亮强调色，播完退回平时的颜色。 */
    private fun signal(on: Boolean) {
        val k = if (!on || motion < 0f) 0f else minOf(motion / 0.12f, (1f - motion) / 0.3f, 1f)
        paint.color = Themes.blend(color, Palette.ACCENT_FG, k)
        paint.alpha = (color ushr 24) * drawableAlpha / 255
    }

    private var drawableAlpha = 255

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /** 按 [color] 自己的透明度、[setAlpha] 和额外的系数 [extra]（0..255）设置画笔。 */
    private fun applyColor(extra: Int = 255) {
        paint.color = color
        paint.alpha = (color ushr 24) * drawableAlpha / 255 * extra / 255
    }

    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()) / 24f
        canvas.save()
        canvas.translate(b.exactCenterX() - 12 * s, b.exactCenterY() - 12 * s)
        canvas.scale(s, s)
        paint.strokeWidth = strokeWidth
        applyColor()
        when (kind) {
            // 画布里有原始路径的，照原样画
            Kind.BACK, Kind.SEARCH, Kind.CHECK, Kind.PROMPT, Kind.LAYOUT, Kind.SCROLLBACK,
            Kind.PALETTE, Kind.FONT, Kind.KEYBOARD, Kind.DAEMON, Kind.LAYERS, Kind.CODE,
            Kind.SHIELD, Kind.SHIELD_ALERT, Kind.GLOBE, Kind.PULSE, Kind.ALERT, Kind.TRASH,
            Kind.USER, Kind.FOLDER, Kind.CUBE, Kind.FILE,
            Kind.LOCK, Kind.UNLOCK, Kind.ZOOM_IN, Kind.ZOOM_OUT, Kind.RESIZE -> canvas.drawPath(canvasPath, paint)
            Kind.MENU -> for (y in listOf(6f, 12f, 18f)) canvas.drawLine(4f, y, 20f, y, paint)
            Kind.PLUS -> {
                val v = 7f * (1f - 0.65f * kick())
                val h = 7f * (1f - 0.65f * kick(0.06f))
                canvas.drawLine(12f, 12f - v, 12f, 12f + v, paint); canvas.drawLine(12f - h, 12f, 12f + h, 12f, paint)
                // 四角迸出的短线
                val t = (motion - 0.15f) / 0.55f
                if (t > 0f && t < 1f) {
                    signal(true)
                    paint.alpha = (paint.alpha * (1f - t)).toInt()
                    val a = 5f + 2.5f * t
                    for (sx in intArrayOf(-1, 1)) for (sy in intArrayOf(-1, 1))
                        canvas.drawLine(12 + sx * a, 12 + sy * a, 12 + sx * (a + 1.6f), 12 + sy * (a + 1.6f), paint)
                }
            }
            Kind.CHEVRON_DOWN -> canvas.drawPath(Path().apply { moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f) }, paint)
            Kind.ARROW_UP -> {
                canvas.drawLine(12f, 19f, 12f, 5f, paint)
                canvas.drawPath(Path().apply { moveTo(6f, 11f); lineTo(12f, 5f); lineTo(18f, 11f) }, paint)
            }
            Kind.CHEVRON_RIGHT -> canvas.drawPath(Path().apply { moveTo(9f, 6f); lineTo(15f, 12f); lineTo(9f, 18f) }, paint)
            Kind.CLOSE -> { canvas.drawLine(6f, 6f, 18f, 18f, paint); canvas.drawLine(18f, 6f, 6f, 18f, paint) }
            Kind.SLIDERS -> {
                // 两个滑块对调位置再弹回来
                val a = 15f - 6f * kick()
                val b = 9f + 6f * kick(0.08f)
                canvas.drawLine(4f, 7f, a - 2, 7f, paint); canvas.drawLine(a + 2, 7f, 20f, 7f, paint)
                canvas.drawLine(4f, 17f, b - 2, 17f, paint); canvas.drawLine(b + 2, 17f, 20f, 17f, paint)
                signal(true)
                canvas.drawCircle(a, 7f, 2f, paint); canvas.drawCircle(b, 17f, 2f, paint)
            }
            Kind.CHIP -> {
                canvas.drawRoundRect(RectF(6f, 6f, 18f, 18f), 2f, 2f, paint)
                for (v in listOf(9.5f, 14.5f)) {
                    canvas.drawLine(v, 3f, v, 6f, paint); canvas.drawLine(v, 18f, v, 21f, paint)
                    canvas.drawLine(3f, v, 6f, v, paint); canvas.drawLine(18f, v, 21f, v, paint)
                }
            }
            // 光标：一个块加一个 I 形竖线
            Kind.CURSOR -> {
                canvas.drawRoundRect(RectF(4.5f, 5f, 11.5f, 19f), 1.5f, 1.5f, paint)
                canvas.drawLine(16.5f, 5f, 16.5f, 19f, paint)
                canvas.drawLine(14.5f, 5f, 18.5f, 5f, paint); canvas.drawLine(14.5f, 19f, 18.5f, 19f, paint)
            }
            Kind.PHONE -> {
                canvas.drawRoundRect(RectF(6.5f, 3f, 17.5f, 21f), 2.5f, 2.5f, paint)
                canvas.drawLine(11f, 17.5f, 13f, 17.5f, paint)
            }
            Kind.BATTERY -> {
                canvas.drawRoundRect(RectF(3f, 7f, 19f, 17f), 2.5f, 2.5f, paint)
                canvas.drawLine(21f, 10.5f, 21f, 13.5f, paint)
                canvas.drawLine(6.5f, 10f, 6.5f, 14f, paint)
            }
            Kind.IMAGE -> {
                canvas.drawRoundRect(RectF(3.5f, 5f, 20.5f, 19f), 2.5f, 2.5f, paint)
                canvas.drawCircle(9f, 10f, 1.6f, paint)
                canvas.drawPath(Path().apply { moveTo(4f, 17f); lineTo(9f, 12.5f); lineTo(13f, 16f); lineTo(16f, 13.5f); lineTo(20.5f, 17f) }, paint)
            }
            Kind.INFO -> {
                canvas.drawCircle(12f, 12f, 9f, paint)
                canvas.drawLine(12f, 11f, 12f, 16f, paint)
                canvas.drawPoint(12f, 8f, paint)
            }
            Kind.KEY -> {
                // 拧一下
                canvas.rotate(-34f * kick(), 8f, 15f)
                canvas.drawPath(canvasPath, paint)
            }
            Kind.TERMINAL -> {
                drawTerminalFrame(canvas)
                signal(true)
                if (motion >= 0f) {
                    val l = ((motion - 0.1f) / 0.5f).coerceIn(0.01f, 1f)
                    canvas.drawLine(12.5f, 15f, 12.5f + 4.5f * l, 15f, paint)
                } else if (cursorAlpha > 0) {
                    applyColor(cursorAlpha)
                    drawTerminalCursor(canvas)
                }
            }
            Kind.TERMINAL_NO_CURSOR -> drawTerminalFrame(canvas)
            Kind.TERMINAL_CURSOR -> drawTerminalCursor(canvas)
            Kind.CHEVRON_LEFT -> canvas.drawPath(Path().apply { moveTo(15f, 6f); lineTo(9f, 12f); lineTo(15f, 18f) }, paint)
            Kind.CHEVRON_UP -> canvas.drawPath(Path().apply { moveTo(6f, 15f); lineTo(12f, 9f); lineTo(18f, 15f) }, paint)
            // 收起键盘：一横加向下的箭头
            Kind.KEYBOARD_HIDE -> {
                canvas.drawLine(5f, 8f, 19f, 8f, paint)
                canvas.drawPath(Path().apply { moveTo(8f, 13f); lineTo(12f, 17f); lineTo(16f, 13f) }, paint)
            }
            // ⇧：空心箭头
            Kind.SHIFT -> canvas.drawPath(Path().apply {
                moveTo(12f, 4f); lineTo(20f, 12.5f); lineTo(15.5f, 12.5f); lineTo(15.5f, 19f)
                lineTo(8.5f, 19f); lineTo(8.5f, 12.5f); lineTo(4f, 12.5f); close()
            }, paint)
            // ⌫：左边尖的圆角框里一个 ×
            Kind.BACKSPACE -> {
                canvas.drawPath(Path().apply {
                    moveTo(8.5f, 5f); lineTo(20f, 5f)
                    arcTo(RectF(18.5f, 5f, 21.5f, 8f), -90f, 90f)
                    lineTo(21.5f, 17.5f)
                    arcTo(RectF(18.5f, 16f, 21.5f, 19f), 0f, 90f)
                    lineTo(8.5f, 19f); lineTo(2.5f, 12f); close()
                }, paint)
                canvas.drawLine(11.5f, 9f, 17.5f, 15f, paint)
                canvas.drawLine(17.5f, 9f, 11.5f, 15f, paint)
            }
            // ⇥：向右的箭头顶到一竖
            Kind.TAB -> {
                canvas.drawLine(3f, 12f, 16f, 12f, paint)
                canvas.drawPath(Path().apply { moveTo(12f, 8f); lineTo(16f, 12f); lineTo(12f, 16f) }, paint)
                canvas.drawLine(20f, 6f, 20f, 18f, paint)
            }
            // ↵：从右上拐下来向左
            Kind.ENTER -> {
                canvas.drawPath(Path().apply {
                    moveTo(20f, 5f); lineTo(20f, 11.5f)
                    arcTo(RectF(14f, 8.5f, 20f, 14.5f), 0f, 90f)
                    lineTo(5f, 14.5f)
                }, paint)
                canvas.drawPath(Path().apply { moveTo(9f, 10.5f); lineTo(5f, 14.5f); lineTo(9f, 18.5f) }, paint)
            }
        }
        canvas.restore()
    }

    /** 当前图标的画布路径；第一次画时才读。 */
    private var parsed: Pair<Kind, Path>? = null
    private val canvasPath: Path
        get() = (parsed?.takeIf { it.first == kind } ?: (kind to SvgPath.toPath(CANVAS.getValue(kind))).also { parsed = it }).second

    companion object {
        /** 画布「antty 界面重设计」里的原始路径（24 格）。画布改了图标，把 `d` 抄过来就行；圆和圆角框写成了等价的路径。 */
        internal val CANVAS: Map<Kind, String> = mapOf(
            Kind.BACK to "M15 6l-6 6 6 6",
            Kind.SEARCH to "M4.5 11a6.5 6.5 0 1 0 13 0a6.5 6.5 0 1 0 -13 0M20 20l-4.2-4.2",
            Kind.CHECK to "M5 12.5l4.5 4.5L19 7.5",
            Kind.PROMPT to "M5 8l4 4-4 4M12 16h7",
            Kind.LAYOUT to "M6 4.5h12a2.5 2.5 0 0 1 2.5 2.5v10a2.5 2.5 0 0 1-2.5 2.5h-12a2.5 2.5 0 0 1-2.5-2.5v-10a2.5 2.5 0 0 1 2.5-2.5zM12 4.5v15",
            Kind.SCROLLBACK to "M4 6h10M4 10h10M4 14h7M18 5v14M15 16l3 3 3-3",
            Kind.PALETTE to "M12 3a9 9 0 1 0 0 18c1.1 0 1.7-.8 1.7-1.7 0-.5-.2-.9-.5-1.2-.3-.3-.5-.7-.5-1.2 0-.9.8-1.7 1.7-1.7H16a5 5 0 0 0 5-5C21 6.3 17 3 12 3zM6.5 11.5a1 1 0 1 0 2 0a1 1 0 1 0-2 0M9 7.5a1 1 0 1 0 2 0a1 1 0 1 0-2 0M13.5 7.5a1 1 0 1 0 2 0a1 1 0 1 0-2 0",
            Kind.FONT to "M5 19l6-14h2l6 14M7.5 14h9",
            Kind.KEYBOARD to "M5.5 6h13a2.5 2.5 0 0 1 2.5 2.5v7a2.5 2.5 0 0 1-2.5 2.5h-13a2.5 2.5 0 0 1-2.5-2.5v-7a2.5 2.5 0 0 1 2.5-2.5zM7 10h.01M10.5 10h.01M14 10h.01M17 10h.01M8 14h8",
            Kind.DAEMON to "M6 4h12a2 2 0 0 1 2 2v2.5a2 2 0 0 1-2 2h-12a2 2 0 0 1-2-2v-2.5a2 2 0 0 1 2-2zM6 13.5h12a2 2 0 0 1 2 2v2.5a2 2 0 0 1-2 2h-12a2 2 0 0 1-2-2v-2.5a2 2 0 0 1 2-2zM7.5 7.25h.01M7.5 16.75h.01",
            Kind.LAYERS to "M12 3.5l8.5 4.5-8.5 4.5L3.5 8zM3.5 12.5l8.5 4.5 8.5-4.5M3.5 16.5l8.5 4.5 8.5-4.5",
            Kind.KEY to "M4 15a4 4 0 1 0 8 0a4 4 0 1 0-8 0M10.8 12.2L19 4M16 7l2.5 2.5M13.5 9.5l2 2",
            Kind.CODE to "M8 7l-5 5 5 5M16 7l5 5-5 5M14 4.5l-4 15",
            Kind.SHIELD to "M12 3l7.5 3v5.5c0 4.6-3.2 8-7.5 9.5-4.3-1.5-7.5-4.9-7.5-9.5V6zM9 12l2 2 4-4",
            Kind.SHIELD_ALERT to "M12 3l7.5 3v5.5c0 4.6-3.2 8-7.5 9.5-4.3-1.5-7.5-4.9-7.5-9.5V6zM12 8.5v4M12 15.5h.01",
            Kind.GLOBE to "M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0-17 0M3.5 12h17M12 3.5c2.5 2.3 3.7 5.2 3.7 8.5s-1.2 6.2-3.7 8.5c-2.5-2.3-3.7-5.2-3.7-8.5s1.2-6.2 3.7-8.5z",
            Kind.LOCK to "M7 10.5h10a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2h-10a2 2 0 0 1-2-2v-6a2 2 0 0 1 2-2zM8 10.5V7.5a4 4 0 0 1 8 0v3",
            Kind.UNLOCK to "M7 10.5h10a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2h-10a2 2 0 0 1-2-2v-6a2 2 0 0 1 2-2zM8 10.5V7.5a4 4 0 0 1 7.6-1.7",
            Kind.ZOOM_IN to "M4.5 11a6.5 6.5 0 1 0 13 0a6.5 6.5 0 1 0 -13 0M20 20l-4.2-4.2M11 8.2v5.6M8.2 11h5.6",
            Kind.ZOOM_OUT to "M4.5 11a6.5 6.5 0 1 0 13 0a6.5 6.5 0 1 0 -13 0M20 20l-4.2-4.2M8.2 11h5.6",
            Kind.RESIZE to "M13.5 4.5h6v6M10.5 19.5h-6v-6M19.5 4.5l-6 6M4.5 19.5l6-6",
            Kind.PULSE to "M3 12h4l2.5-6 5 12 2.5-6h4",
            Kind.ALERT to "M10.3 4.2L2.8 17.5A2 2 0 0 0 4.5 20.5h15a2 2 0 0 0 1.7-3L13.7 4.2a2 2 0 0 0-3.4 0zM12 9.5v4M12 17h.01",
            Kind.TRASH to "M4 7h16M9 7V4.5h6V7M6.5 7l1 12.5h9l1-12.5M10 11v5M14 11v5",
            Kind.USER to "M8.5 8a3.5 3.5 0 1 0 7 0a3.5 3.5 0 1 0-7 0M5 20a7 7 0 0 1 14 0",
            Kind.FOLDER to "M3.5 7.5a2 2 0 0 1 2-2h4l2 2h7a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z",
            Kind.CUBE to "M12 3l8 4.5v9L12 21l-8-4.5v-9zM4 7.5l8 4.5 8-4.5M12 12v9",
            Kind.FILE to "M14 3.5H7a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-10zM14 3.5v5h5",
        )
        private const val PLAY_MS = 620L
        /** 有自己动作的图标 */
        private val MOVING = setOf(Kind.PLUS, Kind.SLIDERS, Kind.KEY, Kind.TERMINAL)
    }

    /** 会话标签的终端框和 `>`（画布 v1.1 的「终端」图标）。 */
    private fun drawTerminalFrame(canvas: Canvas) {
        canvas.drawRoundRect(RectF(3f, 4.5f, 21f, 19.5f), 3f, 3f, paint)
        canvas.drawPath(Path().apply { moveTo(7f, 9.5f); lineTo(10f, 12f); lineTo(7f, 14.5f) }, paint)
    }

    /** 终端图标里的光标那一笔。 */
    private fun drawTerminalCursor(canvas: Canvas) = canvas.drawLine(12.5f, 15f, 17f, 15f, paint)

    override fun setAlpha(alpha: Int) { drawableAlpha = alpha.coerceIn(0, 255); invalidateSelf() }
    override fun getAlpha() = drawableAlpha
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
