package dev.antty.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * 「两笔图标」（2026-12-21 动效稿）：antty 的 `>_` 是一条三点折线加一条线段，所有状态都由这两笔原地变形出来——
 * 新建 `+`、空闲 / 运行中 `>_`、等待批准 `!`、成了 `✓`、拒绝或断开 `×`。换状态时从当前位置接着走（[UiSpring]，略带回弹）。
 *
 * 外框是终端框（会话标签）或盾牌（批准卡片）。框用 [color]（中性色），两笔在有信号的状态才用 [signal]。
 */
class StrokeIcon(
    private val shape: Shape,
    color: Int,
    private val sizePx: Int,
    private val strokeWidth: Float = 1.75f,
) : Drawable() {

    enum class Shape { TERMINAL, SHIELD }

    /** 每个状态的姿势：折线三点 + 线段两点，24 格坐标。 */
    enum class State(internal vararg val pose: Float) {
        NEW(12f, 8f, 12f, 12f, 12f, 16f, 8f, 12f, 16f, 12f),
        IDLE(7f, 9.5f, 10f, 12f, 7f, 14.5f, 12.5f, 14.5f, 17f, 14.5f),
        RUNNING(7f, 9.5f, 10f, 12f, 7f, 14.5f, 12.5f, 14.5f, 17f, 14.5f),
        WAITING(12f, 7.8f, 12f, 10f, 12f, 12.6f, 12f, 16f, 12.01f, 16f),
        DONE(7.5f, 12.2f, 10.7f, 15.2f, 16.5f, 8.8f, 16.5f, 8.8f, 16.51f, 8.8f),
        OFF(9f, 9f, 12f, 12f, 15f, 15f, 15f, 9f, 9f, 15f),
    }

    var state: State = State.IDLE
        private set

    var color: Int = color
        set(v) { if (field != v) { field = v; invalidateSelf() } }

    /** 有信号时两笔的颜色（等待、运行、成了）；[State.OFF] 一律是危险色。 */
    var signal: Int = Palette.ACCENT_FG
        set(v) { if (field != v) { field = v; invalidateSelf() } }

    /** 盾牌：剩下多少时间（1 = 刚发出，0 = 到点），画成外圈的长度。 */
    var remaining: Float = 1f
        set(v) { val c = v.coerceIn(0f, 1f); if (field != c) { field = c; invalidateSelf() } }

    /** 循环动画的时间（毫秒），由外面按帧给；负数 = 不播，画静止的样子。 */
    var loopMs: Long = -1
        set(v) { if (field != v) { field = v; invalidateSelf() } }

    private val from = State.IDLE.pose.copyOf()
    private val pose = State.IDLE.pose.copyOf()
    private val spring = UiSpring { p ->
        val to = state.pose
        for (i in pose.indices) pose[i] = from[i] + (to[i] - from[i]) * p
        invalidateSelf()
    }

    private var drawableAlpha = 255
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val outline = Path().apply {
        when (shape) {
            Shape.TERMINAL -> addRoundRect(RectF(2.5f, 4f, 21.5f, 20f), 3.5f, 3.5f, Path.Direction.CW)
            Shape.SHIELD -> {
                moveTo(12f, 2.8f); lineTo(19.8f, 5.8f); lineTo(19.8f, 11.6f)
                cubicTo(19.8f, 16.3f, 16.6f, 19.7f, 12f, 21.3f)
                cubicTo(7.4f, 19.7f, 4.2f, 16.3f, 4.2f, 11.6f)
                lineTo(4.2f, 5.8f); close()
            }
        }
    }
    private val measure = PathMeasure(outline, false)
    private val segment = Path()
    private val poly = Path()

    fun setState(next: State, animate: Boolean = true) {
        if (state == next) return
        state = next
        pose.copyInto(from)
        if (next.pose.contentEquals(pose)) { invalidateSelf(); return }
        spring.snapTo(0f)
        if (animate) spring.animateTo(1f, MORPH_OMEGA, MORPH_DAMPING) else spring.snapTo(1f)
    }

    /** 视图离开窗口时调：停下动画，停在最终的样子。 */
    fun settle() = spring.snapTo(1f)

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()) / 24f
        canvas.save()
        canvas.translate(b.exactCenterX() - 12 * s, b.exactCenterY() - 12 * s)
        canvas.scale(s, s)
        paint.strokeWidth = strokeWidth
        val ink = when (state) {
            State.OFF -> Palette.DANGER
            State.NEW, State.IDLE -> color
            else -> signal
        }
        // 盾牌整个跟着信号色，终端框保持中性
        val frame = if (shape == Shape.SHIELD) ink else color
        paint.style = Paint.Style.FILL
        use(frame, 0.15f)
        canvas.drawPath(outline, paint)
        paint.style = Paint.Style.STROKE
        if (shape == Shape.SHIELD && state == State.WAITING) {
            use(frame, 0.25f)
            canvas.drawPath(outline, paint)
            use(frame, 1f)
            part(canvas, 0f, remaining)
        } else {
            use(frame, 1f)
            canvas.drawPath(outline, paint)
        }
        // 等待批准：一段光沿着终端框走
        if (shape == Shape.TERMINAL && state == State.WAITING && loopMs >= 0) {
            use(signal, 1f)
            val at = loopMs % TRAIL_MS / TRAIL_MS.toFloat()
            part(canvas, at, at + 0.16f)
        }
        poly.rewind()
        poly.moveTo(pose[0], pose[1]); poly.lineTo(pose[2], pose[3]); poly.lineTo(pose[4], pose[5])
        // 运行中只有光标那一笔亮
        use(if (state == State.RUNNING) color else ink, 1f)
        canvas.drawPath(poly, paint)
        var len = 1f
        var a = 1f
        if (state == State.RUNNING && loopMs >= 0) {
            // 光标一笔写出来，停一下，淡掉
            val t = loopMs % TYPE_MS / TYPE_MS.toFloat()
            len = (t / 0.35f).coerceAtMost(1f).let { 1f - (1f - it) * (1f - it) }
            a = 1f - ((t - 0.7f) / 0.15f).coerceIn(0f, 1f)
        }
        use(ink, a)
        canvas.drawLine(pose[6], pose[7], pose[6] + (pose[8] - pose[6]) * len, pose[7] + (pose[9] - pose[7]) * len, paint)
        canvas.restore()
    }

    /** 外框从 [a] 到 [b]（按周长的比例，b 可以超过 1，绕回起点）。 */
    private fun part(canvas: Canvas, a: Float, b: Float) {
        val l = measure.length
        segment.rewind()
        measure.getSegment(a * l, minOf(b, 1f) * l, segment, true)
        if (b > 1f) measure.getSegment(0f, (b - 1f) * l, segment, true)
        canvas.drawPath(segment, paint)
    }

    private fun use(c: Int, a: Float) {
        paint.color = c
        paint.alpha = ((c ushr 24) * drawableAlpha / 255 * a).toInt()
    }

    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx
    override fun setAlpha(alpha: Int) { drawableAlpha = alpha.coerceIn(0, 255); invalidateSelf() }
    override fun getAlpha() = drawableAlpha
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        const val MORPH_OMEGA = 24f
        const val MORPH_DAMPING = 0.55f
        const val TRAIL_MS = 2600L
        const val TYPE_MS = 2400L
    }
}
