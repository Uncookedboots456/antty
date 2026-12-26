package dev.antty.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 新引擎的字形光栅器：用 Android 的 Paint 画字，交给 native 的图集（native/crates/antty-android/src/raster.rs）。
 * 字体回退（CJK、符号）、彩色 emoji（COLRv1）、用户导入的字体都交给系统处理。
 *
 * 只在渲染线程上被 native 调用。字一律用白色画：灰度字形的每个像素 r=g=b=a，native 据此存成灰度、着色时乘前景色；
 * 彩色 emoji 原样存。
 */
class GlyphRasterizer(private val regular: Typeface, private val bold: Typeface, private val textPx: Float) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = textPx
        typeface = regular
    }
    private val bounds = Rect()

    val cellW: Int
    val cellH: Int
    /** 一格的精确宽度，[cellW] 是它取整 */
    private val advance: Float
    private val baseline: Int
    private val underlineTop: Int
    private val stroke: Int

    init {
        val fm = paint.fontMetrics
        advance = max(1f, paint.measureText("M"))
        cellW = max(1, advance.roundToInt())
        cellH = max(1, ceil(fm.descent - fm.ascent).toInt())
        baseline = ceil(-fm.ascent).toInt()
        stroke = max(1, paint.underlineThickness.roundToInt())
        underlineTop = (baseline + paint.underlinePosition).roundToInt().coerceIn(0, cellH - stroke)
    }

    /** 同样的字体换个字号，让格子正好 [width] 像素宽（放大画面用：按整像素重新画，字才清楚） */
    fun withCellWidth(width: Int): GlyphRasterizer {
        if (width == cellW) return this
        var px = textPx * width / advance
        var r = GlyphRasterizer(regular, bold, px)
        // 小字号的宽度带字体提示，不完全按比例，差一点就再凑一下
        repeat(4) {
            if (r.cellW == width) return r
            px += (width - r.advance) * textPx / advance
            r = GlyphRasterizer(regular, bold, max(1f, px))
        }
        return r
    }

    /** [宽, 高, 基线, 下划线顶, 线宽]，单位像素 */
    @Suppress("unused") // native 调用
    fun metrics(): IntArray = intArrayOf(cellW, cellH, baseline, underlineTop, stroke)

    /**
     * 画一格里的字素，[cells] 是它占的格数（宽字符为 2）。返回 16 字节小端头 [宽, 高, left, top]
     * 加预乘 RGBA；left 是位图离格子左边的距离，top 是位图顶边在基线上方的距离。空白字形返回 null。
     */
    @Suppress("unused") // native 调用
    fun rasterize(text: String, bold: Boolean, italic: Boolean, cells: Int): ByteArray? {
        paint.typeface = if (bold) this.bold else regular
        paint.textSkewX = if (italic) -0.2f else 0f
        paint.textSize = textPx
        val box = cells * cellW
        // 比格子宽的字（emoji、一些符号）缩到格子里
        val advance = paint.measureText(text)
        if (advance > box * 1.05f) paint.textSize = textPx * box / advance
        paint.getTextBounds(text, 0, text.length, bounds)
        if (bounds.isEmpty) return null

        val pad = 1
        val w = bounds.width() + pad * 2
        val h = bounds.height() + pad * 2
        // 回退字体的字（CJK 等）在占的格子里水平居中；主字体（等宽）的字前进宽度正好一格，不挪
        val shift = ((box - paint.measureText(text)) / 2f).roundToInt().coerceAtLeast(0)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawText(text, (pad - bounds.left).toFloat(), (pad - bounds.top).toFloat(), paint)
        val buf = ByteBuffer.allocate(16 + w * h * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(w).putInt(h).putInt(bounds.left - pad + shift).putInt(pad - bounds.top)
        // ARGB_8888 在内存里是预乘的 RGBA
        bmp.copyPixelsToBuffer(buf)
        bmp.recycle()
        return buf.array()
    }
}
