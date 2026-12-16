package dev.antty.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup

/**
 * 内置键盘的按键预览（打磨稿 01b、便签「按下的按键也被预览覆盖向上延伸显现出 T 形」）。
 *
 * 强调色的 T 形气泡：下半截（「柄」）正好盖住按下的键帽，上半截（「头」）比键左右各宽约 13dp、
 * 向上伸出 60dp，放大显示这一下实际会发出去的东西（a、A、^C、M-x）。形状照设计稿的 SVG path
 * （60×104，柄 34.6×44）按键的大小拉伸：头高 42、圆角 11，头和柄之间是同样的 S 形过渡，柄底圆角 8 和键帽一样。
 *
 * 气泡要画到键盘上沿之外，所以不放在键盘里，而是挂在窗口根视图（DecorView）的 overlay 上：
 * 不会被键盘的边界裁掉，也不用每按一下就开关一个 PopupWindow。画的时候用整个根视图做边界，
 * 气泡按根视图坐标画；头碰到屏幕左右边时只把头往里推，柄始终对准键。
 */
internal class KeyPreview(context: Context) : Drawable() {

    private val resources = context.resources
    private fun px(dp: Float) = dp * resources.displayMetrics.density

    private var host: ViewGroup? = null
    /** 当前显示的预览属于哪个键（多指同时按时，先松开的那个键不能把别人的预览收掉）。 */
    private var owner: View? = null
    private var text = ""

    private val bubble = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Fonts.keyboard(context)
    }
    private var textX = 0f
    private var textY = 0f

    private val keyLoc = IntArray(2)
    private val hostLoc = IntArray(2)

    /** 挂到 [root]（窗口根视图）的 overlay 上；键盘 attach 时调用。 */
    fun attach(root: View) {
        val g = root as? ViewGroup ?: return
        if (host === g) return
        detach()
        host = g
        g.overlay.add(this)
    }

    fun detach() {
        owner = null
        host?.overlay?.remove(this)
        host = null
    }

    /**
     * 在 [key] 上显示 [text]。[faceHeight] 是键帽本身的高度（不含下面 2dp 的阴影），柄只盖住键帽。
     */
    fun show(key: View, faceHeight: Int, text: String) {
        val h = host ?: return
        owner = key
        this.text = text
        key.getLocationInWindow(keyLoc)
        h.getLocationInWindow(hostLoc)
        val left = (keyLoc[0] - hostLoc[0]).toFloat()
        val top = (keyLoc[1] - hostLoc[1]).toFloat()
        layout(left, top, key.width.toFloat(), faceHeight.toFloat(), h.width.toFloat())

        fill.color = Palette.ACCENT
        // 设计稿：drop-shadow(0 6px 10px rgba(0,0,0,.5))；浅色主题上减半，免得发脏
        fill.setShadowLayer(px(8f), 0f, px(6f), if (Palette.DARK) 0x80000000.toInt() else 0x40000000)
        label.color = Palette.ON_ACCENT_KEY
        setBounds(0, 0, h.width, h.height)
        h.invalidate()
    }

    /** 收起预览；传了 [key] 时只收这个键自己的。 */
    fun hide(key: View? = null) {
        if (owner == null || (key != null && key !== owner)) return
        owner = null
        host?.invalidate()
    }

    private fun layout(kL: Float, kT: Float, kW: Float, faceH: Float, hostW: Float) {
        val e = px(12.7f)          // 头比柄左右各宽出的量
        val above = px(60f)        // 气泡顶到键帽顶的距离
        val headH = px(42f)        // 头的直边高度
        val r = px(11f)            // 头的圆角
        val rs = px(8f)            // 柄底圆角（和键帽一样）
        val c = px(10f)            // S 形过渡的控制点下移量
        val overlap = px(2f)       // 柄的直边从键帽顶往下 2dp 开始（设计稿 62 = 60 + 2）
        val margin = px(2f)

        val top = kT - above
        val bottom = kT + faceH
        val sx0 = kL
        val sx1 = kL + kW
        val headW = kW + 2 * e
        // 头夹在屏幕内；同时要罩住整个柄
        var hx0 = (kL - e).coerceAtMost(hostW - margin - headW).coerceAtLeast(margin)
        hx0 = hx0.coerceIn(sx1 - headW, sx0)
        val hx1 = hx0 + headW
        val yh = top + headH
        val ys = kT + overlap

        bubble.rewind()
        bubble.moveTo(hx0 + r, top)
        bubble.lineTo(hx1 - r, top)
        bubble.quadTo(hx1, top, hx1, top + r)
        bubble.lineTo(hx1, yh)
        bubble.cubicTo(hx1, yh + c, sx1, yh + c, sx1, ys)
        bubble.lineTo(sx1, bottom - rs)
        bubble.quadTo(sx1, bottom, sx1 - rs, bottom)
        bubble.lineTo(sx0 + rs, bottom)
        bubble.quadTo(sx0, bottom, sx0, bottom - rs)
        bubble.lineTo(sx0, ys)
        bubble.cubicTo(sx0, yh + c, hx0, yh + c, hx0, yh)
        bubble.lineTo(hx0, top + r)
        bubble.quadTo(hx0, top, hx0 + r, top)
        bubble.close()

        // 字：Roboto Bold 26（和键帽一样用 dp，不跟系统字号放大），放在头的上 50dp 里居中；放不下就缩小
        label.textSize = px(26f)
        val maxW = headW - px(8f)
        val w = label.measureText(text)
        if (w > maxW) label.textSize = label.textSize * maxW / w
        val fm = label.fontMetrics
        textX = (hx0 + hx1) / 2
        textY = top + px(25f) - (fm.ascent + fm.descent) / 2
    }

    override fun draw(canvas: Canvas) {
        if (owner == null) return
        canvas.drawPath(bubble, fill)
        canvas.drawText(text, textX, textY, label)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
