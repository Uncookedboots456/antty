package dev.antty.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * 设计稿里的线条图标（24 格坐标、2 像素描边），直接用 Canvas 画，不引入图标库。
 */
class Icon(private val kind: Kind, private val color: Int, private val sizePx: Int) : Drawable() {

    enum class Kind { MENU, PLUS, MIC, KEYBOARD, CHEVRON_DOWN, ARROW_UP }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = this@Icon.color
    }

    override fun getIntrinsicWidth() = sizePx
    override fun getIntrinsicHeight() = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()) / 24f
        canvas.save()
        canvas.translate(b.exactCenterX() - 12 * s, b.exactCenterY() - 12 * s)
        canvas.scale(s, s)
        paint.strokeWidth = 2f
        when (kind) {
            Kind.MENU -> for (y in listOf(6f, 12f, 18f)) canvas.drawLine(4f, y, 20f, y, paint)
            Kind.PLUS -> { canvas.drawLine(12f, 5f, 12f, 19f, paint); canvas.drawLine(5f, 12f, 19f, 12f, paint) }
            Kind.MIC -> {
                canvas.drawRoundRect(RectF(9f, 3f, 15f, 14f), 3f, 3f, paint)
                canvas.drawArc(RectF(5f, 4f, 19f, 18f), 0f, 180f, false, paint)
                canvas.drawLine(12f, 18f, 12f, 21f, paint)
            }
            Kind.KEYBOARD -> {
                canvas.drawRoundRect(RectF(3f, 6f, 21f, 18f), 2f, 2f, paint)
                for (x in listOf(7f, 11f, 15f)) canvas.drawPoint(x, 10f, paint)
                canvas.drawLine(7f, 14f, 17f, 14f, paint)
            }
            Kind.CHEVRON_DOWN -> canvas.drawPath(Path().apply { moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f) }, paint)
            Kind.ARROW_UP -> {
                canvas.drawLine(12f, 19f, 12f, 5f, paint)
                canvas.drawPath(Path().apply { moveTo(6f, 11f); lineTo(12f, 5f); lineTo(18f, 11f) }, paint)
            }
        }
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
