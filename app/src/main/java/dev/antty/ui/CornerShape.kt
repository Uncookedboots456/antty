package dev.antty.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * 可调圆角的实心块：[smooth] 为 false 是普通圆弧圆角；为 true 是平滑转角（连续曲率，近似超椭圆）——
 * 转角从更远处开始弯、弯得更缓，对角线上和同半径的圆弧一样深（看起来「一样圆」，但没有圆弧接直线处的折痕）。
 */
class CornerShape(color: Int, radius: Float, smooth: Boolean) : Drawable() {
    var color = color
        set(v) { if (field != v) { field = v; paint.color = v; invalidateSelf() } }
    var radius = radius
        set(v) { if (field != v) { field = v; invalidateSelf() } }
    var smooth = smooth
        set(v) { if (field != v) { field = v; invalidateSelf() } }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val path = Path()
    private val rect = RectF()

    override fun draw(canvas: Canvas) {
        rect.set(bounds)
        build(path, rect, radius, smooth)
        canvas.drawPath(path, paint)
    }

    override fun getOutline(outline: Outline) {
        rect.set(bounds)
        build(path, rect, radius, smooth)
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT >= 30) outline.setPath(path) else outline.setConvexPath(path)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** 圆弧：四分之一圆的三次贝塞尔近似，控制点离转角点 (1 - 0.5523)·r */
        private const val ARC_K = 0.4477f
        /** 平滑：转角从 1.6r 处开始弯 */
        private const val SMOOTH_SPAN = 1.6f
        /** 平滑的控制点：对角线中点和圆弧一样深，s(1 + 3k) / 8 = 0.2929r，s = 1.6r 时 k ≈ 0.155 */
        private const val SMOOTH_K = 0.155f

        /** 把 [r] 里圆角半径为 [radius] 的形状写进 [path]（半径超过短边一半时夹住，成胶囊 / 圆） */
        fun build(path: Path, r: RectF, radius: Float, smooth: Boolean) {
            path.reset()
            val half = minOf(r.width(), r.height()) / 2f
            if (radius <= 0f || half <= 0f) {
                path.addRect(r, Path.Direction.CW)
                return
            }
            val s = minOf(if (smooth) radius * SMOOTH_SPAN else radius, half)
            val k = if (smooth) SMOOTH_K else ARC_K
            val (l, t, rr, b) = listOf(r.left, r.top, r.right, r.bottom)
            path.moveTo(l, t + s)
            path.cubicTo(l, t + s * k, l + s * k, t, l + s, t)
            path.lineTo(rr - s, t)
            path.cubicTo(rr - s * k, t, rr, t + s * k, rr, t + s)
            path.lineTo(rr, b - s)
            path.cubicTo(rr, b - s * k, rr - s * k, b, rr - s, b)
            path.lineTo(l + s, b)
            path.cubicTo(l + s * k, b, l, b - s * k, l, b - s)
            path.close()
        }
    }
}
