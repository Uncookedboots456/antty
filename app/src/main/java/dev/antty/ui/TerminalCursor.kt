package dev.antty.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TextStyle
import com.termux.terminal.WcWidth
import com.termux.view.AnttyRendererAccess
import com.termux.view.TerminalView
import dev.antty.settings.Settings
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 自绘终端光标（设置 → 外观 → 光标）。一层透明 View，叠在 TerminalView 上面，和它一样大、一样的位置。
 *
 * Termux 自己只会画纯色方块 / 竖线 / 下划线，闪烁是硬切。这里让 Termux 不画：每次绘制前把模拟器的
 * 闪烁状态设成「暗」，渲染器就跳过光标；然后由这一层按设置画：
 * - 块：实心块，块里的字用和光标色反差大的颜色重画；柔和：只有半透明的块，不描边，字照常可见；竖线；下划线。
 * - 都是圆角，规则和新引擎一样（[cornerRadius]）：半径取格宽的 1/4，不超过短边的一半，所以竖线、下划线是两头圆的细条。
 * - 自动：形状由终端程序定（DECSCUSR，模拟器记在 cursorStyle 里，没设过时是块）。
 * - 终端没有焦点时（「插一句」输入行、对话框在用）画整格的圆角空心框，不闪。边框只在这时出现。
 * - 闪烁照 Tern 平滑渐隐（[CursorBlink]），按键和光标移动时重新计时，所以打字时常亮。
 * - 宽字符（中文）上光标占两格，和 Termux 的判断一样。
 * 颜色用模拟器当前的光标色：主题的光标色，程序用 OSC 12 改过就用改过的。
 */
@SuppressLint("ViewConstructor")
class TerminalCursor(context: Context, private val terminal: TerminalView) : View(context) {

    /** 设置里的光标形状。 */
    var style: Settings.CursorStyle = Settings.CursorStyle.AUTO
        set(v) { if (field != v) { field = v; invalidate() } }

    /** 设置里的「光标闪烁」。 */
    var blink: Boolean = true
        set(v) { if (field != v) { field = v; touch() } }

    /** 闪烁一个完整周期的毫秒数（设置里的闪烁速度）。 */
    var blinkPeriodMs: Long = CursorBlink.PERIOD_MS
        set(v) { if (field != v) { field = v; touch() } }

    /** 主屏在前台时才闪；不在前台停在常亮，不再定时重画。 */
    var active: Boolean = false
        set(v) { if (field != v) { field = v; touch() } }

    /** 先不画（开屏动画的标志落下前） */
    var hidden = false
        set(v) { if (field != v) { field = v; touch() } }

    /** 光标现在在哪、什么颜色：`[x, y, 宽, 高, r, g, b, 不透明度]`，和 NativeEngine.rendererCursor 一样 */
    fun look(): FloatArray? = spot?.let { s ->
        val bar = s.focused && s.kind == Kind.BAR
        val line = s.focused && s.kind == Kind.UNDERLINE
        val top = if (line) s.bottom - thick else s.top
        floatArrayOf(s.left, top, if (bar) thick else s.right - s.left, s.bottom - top,
            Color.red(s.color).toFloat(), Color.green(s.color).toFloat(), Color.blue(s.color).toFloat(),
            if (s.focused && s.kind == Kind.SOFT) SOFT_FILL else 1f)
    }

    private enum class Kind { BLOCK, SOFT, BAR, UNDERLINE }

    /** 这一帧要画的光标。和上一帧比较，变了才重画。 */
    private data class Spot(
        val emulator: TerminalEmulator,
        val row: Int, val col: Int,
        val left: Float, val top: Float, val right: Float, val bottom: Float, val baseline: Float,
        val kind: Kind, val focused: Boolean,
        val color: Int, val textColor: Int,
        /** 块光标里要重画的字（空白时为 null），连同组合字符。 */
        val text: String?, val textStyle: Long,
        val cells: Int, val fontWidth: Float, val textSize: Int,
    )

    private var spot: Spot? = null
    private var lastActivity = SystemClock.uptimeMillis()
    private val tick = Runnable { invalidate() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thin = maxOf(1f, context.dp(1f).toFloat())
    private val thick = maxOf(2f, context.dp(1.5f).toFloat())

    /**
     * 终端每次要画之前都会走这里（包括滚动、输出、换字号）：先让 Termux 不画光标，
     * 再看光标有没有变，变了才让这一层重画。不能每次都 invalidate，否则会一直触发新的绘制。
     */
    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        terminal.mEmulator?.let { it.setCursorBlinkingEnabled(true); it.setCursorBlinkState(false) }
        val next = locate()
        val prev = spot
        if (next != prev) {
            // 光标移动了（打字、程序输出）：重新计时，打字时一直亮着
            if (next != null && (prev == null || next.row != prev.row || next.col != prev.col)) lastActivity = SystemClock.uptimeMillis()
            spot = next
            invalidate()
        }
        true
    }
    private val focusChange = ViewTreeObserver.OnGlobalFocusChangeListener { _, _ -> invalidate() }

    init {
        isFocusable = false
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(preDraw)
        viewTreeObserver.addOnGlobalFocusChangeListener(focusChange)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(preDraw)
        viewTreeObserver.removeOnGlobalFocusChangeListener(focusChange)
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        invalidate()
    }

    /** 有按键输入：光标常亮，重新开始计时。 */
    fun touch() {
        lastActivity = SystemClock.uptimeMillis()
        invalidate()
    }

    /** 算出光标的位置、形状和颜色；看不见（没有会话、程序关了光标、滚出屏幕）时为 null。 */
    private fun locate(): Spot? {
        val e = terminal.mEmulator ?: return null
        val r = terminal.mRenderer ?: return null
        if (!e.isCursorEnabled) return null
        val row = e.cursorRow
        val i = row - terminal.topRow
        if (i < 0 || i >= e.mRows) return null

        val fontWidth = AnttyRendererAccess.fontWidth(r)
        val spacing = AnttyRendererAccess.lineSpacing(r)
        // 和 TerminalRenderer.render 一样排行：第 i 行的基线在 (i+1)·行距，格子是基线往上 ascent、高一个行距
        val top = (AnttyRendererAccess.lineSpacingAndAscent(r) + i * spacing).toFloat()
        val baseline = ((i + 1) * spacing).toFloat()

        // 找光标所在的字：照渲染器的走法，宽字符占两格，组合字符跟着前一个字
        val screen = e.screen
        val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))
        val chars = line.mText
        val used = line.spaceUsed
        val want = e.cursorCol
        var col = 0
        var idx = 0
        var startCol = want
        var cells = 1
        var text: String? = null
        while (col < e.mColumns && idx < chars.size) {
            val c = chars[idx]
            val n = if (Character.isHighSurrogate(c) && idx + 1 < chars.size) 2 else 1
            val cp = if (n == 2) Character.toCodePoint(c, chars[idx + 1]) else c.code
            val w = WcWidth.width(cp)
            var end = idx + n
            while (end < used && WcWidth.width(chars, end) <= 0) end += if (Character.isHighSurrogate(chars[end])) 2 else 1
            if (want == col || (w == 2 && want == col + 1)) {
                startCol = col
                cells = if (w == 2) 2 else 1
                text = String(chars, idx, end - idx).takeIf { it.isNotBlank() }
                break
            }
            col += maxOf(w, 0)
            idx = end
        }
        cells = cells.coerceAtMost(e.mColumns - startCol).coerceAtLeast(1)
        val textStyle = line.getStyle(startCol)

        val kind = when (style) {
            Settings.CursorStyle.AUTO -> when (e.cursorStyle) {
                TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR -> Kind.BAR
                TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE -> Kind.UNDERLINE
                else -> Kind.BLOCK
            }
            Settings.CursorStyle.BLOCK -> Kind.BLOCK
            Settings.CursorStyle.SOFT -> Kind.SOFT
            Settings.CursorStyle.BAR -> Kind.BAR
            Settings.CursorStyle.UNDERLINE -> Kind.UNDERLINE
        }
        val palette = e.mColors.mCurrentColors
        val color = palette[TextStyle.COLOR_INDEX_CURSOR] or 0xFF000000.toInt()
        val (fore, back) = cellColors(textStyle, palette, e.isReverseVideo)
        // 块里的字默认用格子的底色（反色），底色和光标色太像时改用前景色
        val textColor = if (Themes.contrast(back, color) >= 3.0 || Themes.contrast(back, color) >= Themes.contrast(fore, color)) back else fore

        val left = startCol * fontWidth
        return Spot(
            e, row, want,
            left, top, left + cells * fontWidth, top + spacing, baseline,
            kind, terminal.isFocused && hasWindowFocus(),
            color, textColor, text, textStyle,
            cells, fontWidth, AnttyRendererAccess.textSize(r),
        )
    }

    /** 格子的前景色和背景色，和 TerminalRenderer.drawTextRun 的算法一样（粗体用亮色、反显）。 */
    private fun cellColors(style: Long, palette: IntArray, reverseVideo: Boolean): Pair<Int, Int> {
        var fore = TextStyle.decodeForeColor(style)
        var back = TextStyle.decodeBackColor(style)
        val effect = TextStyle.decodeEffect(style)
        val bold = (effect and (TextStyle.CHARACTER_ATTRIBUTE_BOLD or TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0
        if ((fore.toLong() and 0xff000000L) != 0xff000000L) {
            if (bold && fore in 0..7) fore += 8
            fore = palette[fore]
        }
        if ((back.toLong() and 0xff000000L) != 0xff000000L) back = palette[back]
        val inverse = (effect and TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0
        return if (reverseVideo xor inverse) back to fore else fore to back
    }

    override fun onDraw(canvas: Canvas) {
        removeCallbacks(tick)
        if (hidden) return
        val s = spot ?: return
        if (!s.focused) {
            // 失焦：整格的圆角空心框，不闪。描边画在格子里面，内外圆角同心
            stroke.color = s.color
            stroke.strokeWidth = thin
            val h = thin / 2
            val r = cornerRadius(s.fontWidth, s.right - s.left, s.bottom - s.top) - h
            canvas.drawRoundRect(s.left + h, s.top + h, s.right - h, s.bottom - h, r, r, stroke)
            return
        }
        val animate = blink && active
        val since = SystemClock.uptimeMillis() - lastActivity
        val a = if (animate) CursorBlink.alpha(since, blinkPeriodMs) else 1f
        if (a > 0f) when (s.kind) {
            Kind.BLOCK, Kind.SOFT -> {
                val r = cornerRadius(s.fontWidth, s.right - s.left, s.bottom - s.top)
                fill.color = withAlpha(s.color, if (s.kind == Kind.SOFT) a * SOFT_FILL else a)
                canvas.drawRoundRect(s.left, s.top, s.right, s.bottom, r, r, fill)
                if (s.kind == Kind.BLOCK) drawGlyph(canvas, s, a)
            }
            Kind.BAR -> {
                val r = cornerRadius(s.fontWidth, thick, s.bottom - s.top)
                fill.color = withAlpha(s.color, a)
                canvas.drawRoundRect(s.left, s.top, s.left + thick, s.bottom, r, r, fill)
            }
            Kind.UNDERLINE -> {
                val r = cornerRadius(s.fontWidth, s.right - s.left, thick)
                fill.color = withAlpha(s.color, a)
                canvas.drawRoundRect(s.left, s.bottom - thick, s.right, s.bottom, r, r, fill)
            }
        }
        if (!animate) return
        when (val d = CursorBlink.nextFrameDelay(since, blinkPeriodMs)) {
            0L -> postOnAnimation(tick)
            -1L -> Unit
            else -> postDelayed(tick, d)
        }
    }

    /** 块光标里用反差色重画字，粗体、斜体、下划线照原样；字宽和格子对不上时横向缩放（同渲染器）。 */
    private fun drawGlyph(canvas: Canvas, s: Spot, a: Float) {
        val text = s.text ?: return
        val effect = TextStyle.decodeEffect(s.textStyle)
        if ((effect and TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0) return
        val r = terminal.mRenderer ?: return
        textPaint.typeface = AnttyRendererAccess.typeface(r)
        textPaint.textSize = s.textSize.toFloat()
        textPaint.isFakeBoldText = (effect and (TextStyle.CHARACTER_ATTRIBUTE_BOLD or TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0
        textPaint.isUnderlineText = (effect and TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0
        textPaint.isStrikeThruText = (effect and TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0
        textPaint.textSkewX = if ((effect and TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0) -0.35f else 0f
        textPaint.color = withAlpha(s.textColor, a)
        val measured = textPaint.measureText(text)
        val expected = s.cells * s.fontWidth
        canvas.save()
        canvas.clipRect(s.left, s.top, s.right, s.bottom)
        if (measured > 0f && abs(measured / s.fontWidth - s.cells) > 0.01f) canvas.scale(expected / measured, 1f, s.left, 0f)
        canvas.drawText(text, s.left, s.baseline, textPaint)
        canvas.restore()
    }

    private fun withAlpha(c: Int, a: Float): Int = ((a.coerceIn(0f, 1f) * 255).roundToInt() shl 24) or (c and 0xFFFFFF)

    companion object {
        /** 柔和光标的填充不透明度（没有描边，和新引擎一样）。 */
        const val SOFT_FILL = 0.35f
        /** 圆角半径占格宽的比例，和新引擎的 cursor::CORNER_RATIO 一致。 */
        const val CORNER_RATIO = 0.25f

        /** 光标圆角半径：格宽的 [CORNER_RATIO]，不超过 [w]×[h] 短边的一半（竖线、下划线变成两头圆）。 */
        fun cornerRadius(cellWidth: Float, w: Float, h: Float): Float =
            minOf(cellWidth * CORNER_RATIO, minOf(w, h) / 2f).coerceAtLeast(0f)
    }
}
