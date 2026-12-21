package dev.antty.ui.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.view.View
import dev.antty.settings.Settings
import dev.antty.ui.CornerShape
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.dp

/**
 * 「输入法」按钮的预览：终端底色上画一个按钮，和主屏收起状态同一套画法（[CornerShape] + [Icon]）。
 * [fit] 时按钮缩到放得下（选项卡里），否则按真实大小（设置页顶上的大预览，滑条拖动时实时变）。
 */
internal class ImeButtonPreview(context: Context, cfg: Settings.ImeButton, private val fit: Boolean) : View(context) {
    var cfg = cfg
        set(v) { field = v; invalidate() }
    private val shape = CornerShape(0, 0f, true)
    private val icon = Icon(Icon.Kind.GLOBE, 0, context.dp(22), 1.9f)
    private val back = CornerShape(Palette.TERMINAL_BG, context.dp(8).toFloat(), false)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        minimumHeight = context.dp(cfg.sizeDpClamped + 24)
    }

    override fun onDraw(canvas: Canvas) {
        back.setBounds(0, 0, width, height)
        back.draw(canvas)
        val c = cfg
        val real = context.dp(c.sizeDpClamped).toFloat()
        val size = if (fit) minOf(real, height * 0.62f) else minOf(real, height - context.dp(8).toFloat())
        val (bg, ink) = when (c.color) {
            Settings.ImeColor.ACCENT -> Palette.PRIMARY to Palette.ON_PRIMARY
            Settings.ImeColor.NEUTRAL -> Palette.RAISED to Palette.TEXT
        }
        // 选项卡里居中；大预览像主屏一样靠右下
        val pad = context.dp(12).toFloat()
        val r = if (fit) RectF((width - size) / 2, (height - size) / 2, (width + size) / 2, (height + size) / 2)
        else RectF(width - pad - size, (height - size) / 2, width - pad, (height + size) / 2)
        shape.color = bg
        shape.radius = size * c.radiusClamped / 100f
        shape.smooth = c.corner == Settings.CornerCurve.SMOOTH
        shape.setBounds(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
        shape.draw(canvas)
        icon.kind = if (c.icon == Settings.ImeIcon.KEYBOARD) Icon.Kind.KEYBOARD else Icon.Kind.GLOBE
        icon.color = ink
        val s = size / context.dp(44)
        canvas.save()
        canvas.translate(r.centerX(), r.centerY())
        canvas.scale(s, s)
        val half = context.dp(22) / 2
        icon.setBounds(-half, -half, half, half)
        icon.draw(canvas)
        canvas.restore()
    }
}
