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

    enum class Kind {
        MENU, PLUS, MIC, KEYBOARD, CHEVRON_DOWN, ARROW_UP,
        // 设置页（画布 08）：返回、搜索、进入下一级，以及首页每一项的图标
        BACK, SEARCH, CHEVRON_RIGHT, CHECK, CLOSE,
        PROMPT, LAYOUT, SCROLLBACK, PALETTE, FONT, DAEMON, LAYERS, KEY, CODE, SHIELD, FILE,
    }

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
            Kind.BACK -> canvas.drawPath(Path().apply { moveTo(15f, 5f); lineTo(8f, 12f); lineTo(15f, 19f) }, paint)
            Kind.CHEVRON_RIGHT -> canvas.drawPath(Path().apply { moveTo(9f, 6f); lineTo(15f, 12f); lineTo(9f, 18f) }, paint)
            Kind.SEARCH -> { canvas.drawCircle(11f, 11f, 7f, paint); canvas.drawLine(20f, 20f, 16f, 16f, paint) }
            Kind.CHECK -> canvas.drawPath(Path().apply { moveTo(5f, 12f); lineTo(10f, 17f); lineTo(19f, 7f) }, paint)
            Kind.CLOSE -> { canvas.drawLine(6f, 6f, 18f, 18f, paint); canvas.drawLine(18f, 6f, 6f, 18f, paint) }
            // 提示符：终端框里一个 >_
            Kind.PROMPT -> {
                canvas.drawRoundRect(RectF(3f, 4f, 21f, 20f), 2f, 2f, paint)
                canvas.drawPath(Path().apply { moveTo(7f, 9f); lineTo(10f, 12f); lineTo(7f, 15f) }, paint)
                canvas.drawLine(12f, 15f, 17f, 15f, paint)
            }
            // 布局：分成两栏的框（标签 / 分屏）
            Kind.LAYOUT -> {
                canvas.drawRoundRect(RectF(3f, 4f, 21f, 20f), 2f, 2f, paint)
                canvas.drawLine(12f, 4f, 12f, 20f, paint)
            }
            // 回滚：几行文字加一个向下的箭头
            Kind.SCROLLBACK -> {
                for (y in listOf(6f, 10f, 14f)) canvas.drawLine(3f, y, 13f, y, paint)
                canvas.drawLine(3f, 18f, 9f, 18f, paint)
                canvas.drawLine(18f, 5f, 18f, 19f, paint)
                canvas.drawPath(Path().apply { moveTo(15f, 16f); lineTo(18f, 19f); lineTo(21f, 16f) }, paint)
            }
            // 主题与配色：调色板
            Kind.PALETTE -> {
                canvas.drawCircle(12f, 12f, 9f, paint)
                canvas.drawCircle(7.5f, 11f, 1f, paint)
                canvas.drawCircle(10f, 7.5f, 1f, paint)
                canvas.drawCircle(14.5f, 7.5f, 1f, paint)
                canvas.drawCircle(15f, 15f, 2f, paint)
            }
            Kind.FONT -> {
                canvas.drawPath(Path().apply { moveTo(5f, 20f); lineTo(12f, 4f); lineTo(19f, 20f) }, paint)
                canvas.drawLine(8f, 14f, 16f, 14f, paint)
            }
            // 会话守护：两层机柜
            Kind.DAEMON -> {
                canvas.drawRoundRect(RectF(4f, 4f, 20f, 10f), 2f, 2f, paint)
                canvas.drawRoundRect(RectF(4f, 14f, 20f, 20f), 2f, 2f, paint)
                canvas.drawPoint(7.5f, 7f, paint)
                canvas.drawPoint(7.5f, 17f, paint)
            }
            // 环境与插件：叠起来的层
            Kind.LAYERS -> {
                canvas.drawPath(Path().apply { moveTo(12f, 3f); lineTo(21f, 8f); lineTo(12f, 13f); lineTo(3f, 8f); close() }, paint)
                canvas.drawPath(Path().apply { moveTo(3f, 12f); lineTo(12f, 17f); lineTo(21f, 12f) }, paint)
                canvas.drawPath(Path().apply { moveTo(3f, 16f); lineTo(12f, 21f); lineTo(21f, 16f) }, paint)
            }
            // SSH 主机与密钥：钥匙
            Kind.KEY -> {
                canvas.drawCircle(8f, 16f, 4f, paint)
                canvas.drawLine(10.8f, 13.2f, 20f, 4f, paint)
                canvas.drawLine(17f, 7f, 20f, 10f, paint)
                canvas.drawLine(14.5f, 9.5f, 16.5f, 11.5f, paint)
            }
            // 自动化与 CLI：</>
            Kind.CODE -> {
                canvas.drawPath(Path().apply { moveTo(8f, 7f); lineTo(3f, 12f); lineTo(8f, 17f) }, paint)
                canvas.drawPath(Path().apply { moveTo(16f, 7f); lineTo(21f, 12f); lineTo(16f, 17f) }, paint)
                canvas.drawLine(14f, 4f, 10f, 20f, paint)
            }
            // 权限与桥接：盾牌加勾
            Kind.SHIELD -> {
                canvas.drawPath(Path().apply {
                    moveTo(12f, 3f); lineTo(20f, 6f); lineTo(20f, 12f)
                    cubicTo(20f, 16.5f, 16.5f, 19.5f, 12f, 21f)
                    cubicTo(7.5f, 19.5f, 4f, 16.5f, 4f, 12f)
                    lineTo(4f, 6f); close()
                }, paint)
                canvas.drawPath(Path().apply { moveTo(9f, 12f); lineTo(11f, 14f); lineTo(15f, 10f) }, paint)
            }
            // 配置文件：折角的纸
            Kind.FILE -> {
                canvas.drawPath(Path().apply { moveTo(14f, 3f); lineTo(6f, 3f); lineTo(6f, 21f); lineTo(18f, 21f); lineTo(18f, 7f); close() }, paint)
                canvas.drawPath(Path().apply { moveTo(14f, 3f); lineTo(14f, 7f); lineTo(18f, 7f) }, paint)
            }
        }
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
