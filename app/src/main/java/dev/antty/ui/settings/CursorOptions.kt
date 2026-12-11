package dev.antty.ui.settings

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import dev.antty.settings.Settings
import dev.antty.ui.CursorBlink
import dev.antty.ui.Fonts
import dev.antty.ui.Palette
import dev.antty.ui.Themes
import dev.antty.ui.dp
import dev.antty.ui.rounded
import dev.antty.ui.sp
import kotlin.math.PI
import kotlin.math.cos

/**
 * 带预览的选项卡片（设置页所有「多选一」：光标样式、特效、强调色、背景、键盘布局）：每个选项是一张小卡，
 * 上面一块预览（光标会闪、彩虹会转），下面是名称和一行说明。选中的卡用强调色描边、强调色深底；
 * [todo] 的卡虚线、变淡，说明写「还没做」，点了提示。
 *
 * 带 tag（`opt:描述:名称`），整页重建后能找回焦点；每张卡是一个可聚焦的按钮，读屏读「描述：名称，说明，已选」。
 */
internal class OptCard(
    val label: String,
    val caption: String,
    val selected: Boolean,
    val preview: (Context) -> View,
    val todo: Boolean = false,
    val onClick: () -> Unit = {},
) {
    /** 光标预览的简写 */
    constructor(label: String, caption: String, selected: Boolean, look: CursorPreview.Look, onClick: () -> Unit) :
        this(label, caption, selected, { ctx -> CursorPreview(ctx, look) }, false, onClick)
}

internal fun SettingsActivity.optionCards(
    body: LinearLayout,
    description: String,
    cards: List<OptCard>,
    top: Int = 8,
    showLabel: Boolean = true,
) {
    if (showLabel) body.addView(text(description, 12f, Palette.TEXT_DIM), lp(top = dp(top), start = dp(4)))
    val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    cards.forEachIndexed { i, c ->
        val card = column().apply {
            tag = "opt:$description:${c.label}"
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(8), dp(6), dp(8))
            isFocusable = true
            isClickable = true
            isSelected = c.selected
            background = pressable(
                when {
                    c.selected -> rounded(Palette.ACCENT_SOFT, 12f, Palette.ACCENT_FG, strokeDp = 1.5f)
                    c.todo -> rounded(Palette.BAR, 12f, Palette.OUTLINE, strokeDp = 1f, dashed = true)
                    else -> rounded(Palette.BAR, 12f, Palette.BAR_BORDER, strokeDp = 1f)
                },
                12f,
            )
            contentDescription = "$description：${c.label}，${c.caption}" + if (c.selected) "，已选" else ""
            addView(c.preview(context).apply { if (c.todo) alpha = 0.45f }, lp(MATCH, dp(34)))
            val labelColor = when {
                c.selected -> Palette.ACCENT_FG
                c.todo -> Palette.TEXT_DIM
                else -> Palette.TEXT
            }
            addView(text(c.label, 13f, labelColor, bold = c.selected).apply {
                gravity = Gravity.CENTER
                maxLines = 1
            }, lp(top = dp(6)))
            addView(text(c.caption, 11f, Palette.TEXT_DIM).apply {
                gravity = Gravity.CENTER
                maxLines = 1
            }, lp(top = dp(1)))
            setOnClickListener { if (c.todo) notYet(c.label) else if (!c.selected) c.onClick() }
        }
        bar.addView(card, lp(0, WRAP, 1f, start = if (i > 0) dp(6) else 0))
    }
    body.addView(bar, lp(top = dp(if (showLabel) 6 else top)))
}

/**
 * 小终端里的光标预览：一个字母 A 加光标，颜色取当前主题（终端底色、文字色、光标色）。
 * 只是示意，和新引擎的着色器无关；会动的预览只在挂在窗口上、系统没关动画时重画。
 */
internal class CursorPreview(context: Context, private val look: Look) : View(context) {
    sealed class Look {
        /** 固定形状；[Settings.CursorStyle.AUTO] 在块和竖线之间来回切，表示「跟程序走」 */
        data class Shape(val style: Settings.CursorStyle) : Look()
        /** 按 [periodMs] 的节奏平滑闪烁（和真的闪烁同一套 [CursorBlink]）；拖滑条时改 [CursorPreview.blinkPeriodMs] */
        data class Blink(val style: Settings.CursorStyle, val periodMs: Long) : Look()
        data class Effect(val style: Settings.CursorStyle, val effect: Settings.CursorEffect) : Look()
    }

    private val bg = Palette.TERMINAL_BG
    private val fg = Palette.TERMINAL_FG
    private val cursor = Palette.CURSOR
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Fonts.mono(context)
        textSize = context.sp(14f).toFloat()
    }
    private val panel = RectF()
    private val cell = RectF()
    private val r = RectF()
    private var start = 0L

    /** 闪烁预览的周期，滑条拖动时实时改 */
    var blinkPeriodMs: Long = (look as? Look.Blink)?.periodMs ?: CursorBlink.PERIOD_MS
        set(v) { field = v.coerceAtLeast(1); invalidate() }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isDuplicateParentStateEnabled = false
    }

    private val animated: Boolean
        get() = when (look) {
            is Look.Shape -> look.style == Settings.CursorStyle.AUTO
            is Look.Blink -> true
            is Look.Effect -> look.effect != Settings.CursorEffect.NONE
        }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        start = SystemClock.uptimeMillis()
    }

    override fun onDraw(canvas: Canvas) {
        val t = SystemClock.uptimeMillis() - start
        val d = resources.displayMetrics.density
        panel.set(0f, 0f, width.toFloat(), height.toFloat())
        fill.color = bg
        canvas.drawRoundRect(panel, 6 * d, 6 * d, fill)

        // 一格：A 的宽、字高的 1.25 倍；放在中间偏右，左边留一个提示符 $
        val fm = glyph.fontMetrics
        val cw = glyph.measureText("A")
        val ch = (fm.descent - fm.ascent) * 1.1f
        val x = width / 2f
        val y = (height - ch) / 2f
        cell.set(x, y, x + cw, y + ch)
        val baseline = y + (ch - (fm.descent - fm.ascent)) / 2f - fm.ascent
        glyph.color = Themes.blend(bg, fg, 0.55f)
        canvas.drawText("$", x - cw * 1.6f, baseline, glyph)

        val style = when (look) {
            is Look.Shape -> if (look.style == Settings.CursorStyle.AUTO) {
                if (t % 2400 < 1200) Settings.CursorStyle.BLOCK else Settings.CursorStyle.BAR
            } else look.style
            is Look.Blink -> look.style.fixed()
            is Look.Effect -> look.style.fixed()
        }
        var color = cursor
        var alpha = 1f
        var halo = 0f
        when (look) {
            is Look.Blink -> alpha = CursorBlink.alpha(t % (blinkPeriodMs * 3), blinkPeriodMs)
            is Look.Effect -> when (look.effect) {
                Settings.CursorEffect.NONE -> Unit
                Settings.CursorEffect.RAINBOW ->
                    color = Color.HSVToColor(floatArrayOf((t % 4000) / 4000f * 360f, 0.6f, 1f))
                Settings.CursorEffect.PULSE -> {
                    val b = (0.5 + 0.5 * cos(2 * PI * (t % 1200) / 1200.0)).toFloat()
                    color = Themes.blend(Color.BLACK, cursor, 0.6f + 0.4f * b)
                    halo = b
                }
            }
            is Look.Shape -> Unit
        }

        // 脉冲：几圈渐淡的圆角框当光晕
        if (halo > 0f) {
            for (i in 3 downTo 1) {
                val g = i * 2.5f * d
                r.set(cell.left - g, cell.top - g, cell.right + g, cell.bottom + g)
                fill.color = withAlpha(color, 0.10f * halo)
                canvas.drawRoundRect(r, g + 2 * d, g + 2 * d, fill)
            }
        }

        val textOnCursor = style == Settings.CursorStyle.BLOCK
        when (style) {
            Settings.CursorStyle.BLOCK -> {
                fill.color = withAlpha(color, alpha)
                canvas.drawRoundRect(cell, 1.5f * d, 1.5f * d, fill)
            }
            Settings.CursorStyle.SOFT -> {
                fill.color = withAlpha(color, 0.3f * alpha)
                canvas.drawRoundRect(cell, 1.5f * d, 1.5f * d, fill)
                stroke.color = withAlpha(color, 0.85f * alpha)
                stroke.strokeWidth = d
                r.set(cell); r.inset(d / 2, d / 2)
                canvas.drawRoundRect(r, 1.5f * d, 1.5f * d, stroke)
            }
            Settings.CursorStyle.BAR -> {
                fill.color = withAlpha(color, alpha)
                canvas.drawRect(cell.left, cell.top, cell.left + 2 * d, cell.bottom, fill)
            }
            Settings.CursorStyle.UNDERLINE, Settings.CursorStyle.AUTO -> {
                fill.color = withAlpha(color, alpha)
                canvas.drawRect(cell.left, cell.bottom - 2 * d, cell.right, cell.bottom, fill)
            }
        }
        // 块光标下的字反色，光标淡出时字渐渐回到原色
        glyph.color = if (textOnCursor) Themes.blend(fg, bg, alpha) else fg
        canvas.drawText("A", x, baseline, glyph)

        if (animated && ValueAnimator.areAnimatorsEnabled() && isAttachedToWindow) postInvalidateOnAnimation()
    }

    private fun Settings.CursorStyle.fixed() =
        if (this == Settings.CursorStyle.AUTO) Settings.CursorStyle.BLOCK else this

    private fun withAlpha(c: Int, a: Float): Int =
        (((c ushr 24) * a.coerceIn(0f, 1f)).toInt() shl 24) or (c and 0xFFFFFF)
}

/**
 * 别的「多选一」的小预览：强调色（假的主按钮和开关）、终端背景（纯色 / 图片 / 透明）、键盘布局（迷你键盘）。
 * 静态画面，颜色取当前主题。
 */
internal class MiniPreview(context: Context, private val look: Look) : View(context) {
    sealed class Look {
        /** 强调色：一枚主按钮、一个开着的开关、一个选中的圆点，全用 [color] */
        data class Accent(val color: Int) : Look()
        data class Background(val kind: Bg) : Look()
        data class Keyboard(val kind: Kb) : Look()
    }
    enum class Bg { SOLID, IMAGE, TRANSPARENT }
    enum class Kb { QWERTY, COMPACT, PHYSICAL }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val r = RectF()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()
        r.set(0f, 0f, w, h)
        when (val l = look) {
            is Look.Accent -> {
                fill.color = Palette.TERMINAL_BG
                canvas.drawRoundRect(r, 6 * d, 6 * d, fill)
                // 主按钮
                val bh = 14 * d
                r.set(w * 0.12f, (h - bh) / 2, w * 0.52f, (h + bh) / 2)
                fill.color = l.color
                canvas.drawRoundRect(r, bh / 2, bh / 2, fill)
                fill.color = Themes.blend(l.color, Palette.ON_PRIMARY, 0.75f)
                canvas.drawRoundRect(r.left + bh * 0.6f, h / 2 - d, r.right - bh * 0.6f, h / 2 + d, d, d, fill)
                // 开着的开关
                val sw = 22 * d
                val sh = 12 * d
                r.set(w * 0.88f - sw, (h - sh) / 2, w * 0.88f, (h + sh) / 2)
                fill.color = l.color
                canvas.drawRoundRect(r, sh / 2, sh / 2, fill)
                fill.color = Palette.ON_PRIMARY
                canvas.drawCircle(r.right - sh / 2, h / 2, sh / 2 - 2 * d, fill)
            }
            is Look.Background -> {
                when (l.kind) {
                    Bg.SOLID -> {
                        fill.color = Palette.TERMINAL_BG
                        canvas.drawRoundRect(r, 6 * d, 6 * d, fill)
                    }
                    Bg.IMAGE -> {
                        fill.shader = android.graphics.LinearGradient(0f, 0f, w, h,
                            Themes.blend(Palette.TERMINAL_BG, Palette.ACCENT, 0.55f),
                            Themes.blend(Palette.TERMINAL_BG, 0xFFBB9AF7.toInt(), 0.6f),
                            android.graphics.Shader.TileMode.CLAMP)
                        canvas.drawRoundRect(r, 6 * d, 6 * d, fill)
                        fill.shader = null
                        // 远山
                        val path = android.graphics.Path().apply {
                            moveTo(0f, h); lineTo(w * 0.3f, h * 0.45f); lineTo(w * 0.5f, h * 0.75f)
                            lineTo(w * 0.72f, h * 0.35f); lineTo(w, h); close()
                        }
                        fill.color = Themes.blend(Palette.TERMINAL_BG, 0xFF000000.toInt(), 0.2f)
                        canvas.save(); canvas.clipRect(0f, 0f, w, h - 0.5f)
                        canvas.drawPath(path, fill); canvas.restore()
                        fill.color = Palette.ACCENT
                        canvas.drawCircle(w * 0.8f, h * 0.3f, 3 * d, fill)
                    }
                    Bg.TRANSPARENT -> {
                        // 棋盘格表示透出底下的桌面
                        canvas.save()
                        val clip = android.graphics.Path().apply { addRoundRect(r, 6 * d, 6 * d, android.graphics.Path.Direction.CW) }
                        canvas.clipPath(clip)
                        val c = 6 * d
                        var y = 0f; var row = 0
                        while (y < h) {
                            var x = 0f; var col = 0
                            while (x < w) {
                                fill.color = if ((row + col) % 2 == 0) Palette.BAR_BORDER else Palette.BAR
                                canvas.drawRect(x, y, x + c, y + c, fill)
                                x += c; col++
                            }
                            y += c; row++
                        }
                        canvas.restore()
                        fill.color = (Palette.TERMINAL_BG and 0xFFFFFF) or (0x99 shl 24)
                        canvas.drawRoundRect(r, 6 * d, 6 * d, fill)
                    }
                }
                // 一行提示符，表示这是终端
                fill.color = Palette.TERMINAL_FG
                val ty = h / 2
                canvas.drawRoundRect(w * 0.12f, ty - 1.5f * d, w * 0.2f, ty + 1.5f * d, d, d, fill)
                fill.color = Themes.blend(Palette.TERMINAL_BG, Palette.TERMINAL_FG, 0.6f)
                canvas.drawRoundRect(w * 0.26f, ty - 1.5f * d, w * 0.58f, ty + 1.5f * d, d, d, fill)
                fill.color = Palette.CURSOR
                canvas.drawRect(w * 0.62f, ty - 5 * d, w * 0.62f + 4 * d, ty + 5 * d, fill)
            }
            is Look.Keyboard -> {
                fill.color = Palette.KEYBOARD_PANEL
                canvas.drawRoundRect(r, 6 * d, 6 * d, fill)
                val pad = 4 * d
                val gap = 1.5f * d
                fun rowOf(top: Float, height: Float, weights: List<Float>, colors: List<Int>) {
                    val total = weights.sum()
                    var x = pad
                    val avail = w - 2 * pad - gap * (weights.size - 1)
                    weights.forEachIndexed { i, wt ->
                        val kw = avail * wt / total
                        fill.color = colors[i]
                        canvas.drawRoundRect(x, top, x + kw, top + height, 1.5f * d, 1.5f * d, fill)
                        x += kw + gap
                    }
                }
                val cap = Palette.KEY_CAP
                val fn = Palette.ACCENT
                when (l.kind) {
                    Kb.QWERTY -> {
                        val rows = 4
                        val kh = (h - 2 * pad - gap * (rows - 1)) / rows
                        var y = pad
                        rowOf(y, kh, List(10) { 1f }, List(10) { Palette.KEY_SPECIAL }); y += kh + gap
                        rowOf(y, kh, List(10) { 1f }, List(10) { cap }); y += kh + gap
                        rowOf(y, kh, listOf(1.5f) + List(7) { 1f } + 1.5f, listOf(fn) + List(7) { cap } + fn); y += kh + gap
                        rowOf(y, kh, listOf(1.5f, 1f, 5f, 1f, 1.5f), listOf(Palette.KEY_SPECIAL, cap, cap, cap, fn))
                    }
                    Kb.COMPACT -> {
                        val rows = 3
                        val kh = (h - 2 * pad - gap * (rows - 1)) / rows
                        var y = pad
                        rowOf(y, kh, List(7) { 1f }, List(7) { cap }); y += kh + gap
                        rowOf(y, kh, listOf(1.4f) + List(5) { 1f } + 1.4f, listOf(fn) + List(5) { cap } + fn); y += kh + gap
                        rowOf(y, kh, listOf(1.4f, 4f, 1.4f), listOf(Palette.KEY_SPECIAL, cap, fn))
                    }
                    Kb.PHYSICAL -> {
                        // 一把实体键盘的轮廓，加一条连线
                        stroke.color = Palette.TEXT_DIM
                        stroke.strokeWidth = 1.5f * d
                        val kw = w * 0.56f
                        val kh = h * 0.5f
                        r.set((w - kw) / 2, h * 0.38f, (w + kw) / 2, h * 0.38f + kh)
                        canvas.drawRoundRect(r, 3 * d, 3 * d, stroke)
                        fill.color = Palette.TEXT_DIM
                        val dot = 1.6f * d
                        for (row in 0 until 2) for (col in 0 until 6) {
                            canvas.drawCircle(r.left + kw * (col + 0.75f) / 6.5f, r.top + kh * (row + 0.8f) / 3f, dot, fill)
                        }
                        canvas.drawRoundRect(r.left + kw * 0.3f, r.bottom - kh * 0.32f, r.right - kw * 0.3f, r.bottom - kh * 0.18f, d, d, fill)
                        canvas.drawLine(w / 2, r.top, w / 2, h * 0.12f, stroke)
                    }
                }
            }
        }
    }
}
