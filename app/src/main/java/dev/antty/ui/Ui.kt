package dev.antty.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View

/**
 * 界面配色，取自设计稿 v0.4「Tokyo Night × Miku」（画布右侧「配色 v0.4」便签，01 / 01b / 04 屏）。
 * 默认主题 Tokyo Night（night），全应用只有一个强调色 Miku #39C5BB：
 * 主按钮、选中态、光标、焦点、运行中状态点。主按钮上的文字用 #1a1b26。
 * 以后做外观设置（画布 04 屏）时，这些值改成从主题和配置文件读。
 */
object Palette {
    const val SCREEN = 0xFF1A1B26.toInt()
    const val BAR = 0xFF24283B.toInt()
    const val BAR_BORDER = 0xFF3B4261.toInt()
    const val TEXT = 0xFFC0CAF5.toInt()
    const val TEXT_DIM = 0xFF9AA5CE.toInt()
    const val CHIP_BORDER = 0xFF3B4261.toInt()
    const val TERMINAL_BG = 0xFF16161E.toInt()
    const val TERMINAL_FG = 0xFFC0CAF5.toInt()
    const val KEY = 0xFF24283B.toInt()
    const val KEY_BORDER = 0xFF414868.toInt()
    const val KEY_SPECIAL = 0xFF2F3549.toInt()
    const val KEY_PRESSED = 0xFF414868.toInt()
    const val KEYBOARD_PANEL = 0xFF16161E.toInt()
    const val CODE_BG = 0xFF16161E.toInt()
    const val OUTLINE = 0xFF414868.toInt()

    /** 强调色 Miku，以及它的深底（选中的标签、记住范围、锁定的修饰键）。 */
    const val ACCENT = 0xFF39C5BB.toInt()
    const val ACCENT_SOFT = 0xFF1F3B40.toInt()
    const val PRIMARY = ACCENT
    const val ON_PRIMARY = 0xFF1A1B26.toInt()

    /** 语义色（来自 Tokyo Night）：危险 / 高风险，终端提示行。 */
    const val DANGER = 0xFFF7768E.toInt()
    const val PROMPT = 0xFF7AA2F7.toInt()

    /** 终端 16 色：Tokyo Night 原版（画布 04 屏的色板）。 */
    val ANSI = intArrayOf(
        0xFF15161E.toInt(), 0xFFF7768E.toInt(), 0xFF9ECE6A.toInt(), 0xFFE0AF68.toInt(),
        0xFF7AA2F7.toInt(), 0xFFBB9AF7.toInt(), 0xFF7DCFFF.toInt(), 0xFFA9B1D6.toInt(),
        0xFF414868.toInt(), 0xFFF7768E.toInt(), 0xFF9ECE6A.toInt(), 0xFFE0AF68.toInt(),
        0xFF7AA2F7.toInt(), 0xFFBB9AF7.toInt(), 0xFF7DCFFF.toInt(), 0xFFC0CAF5.toInt(),
    )
}

/**
 * 终端和键盘用自带的 JetBrains Mono（设计稿指定，OFL-1.1，见 NOTICE）。
 * 不用系统 monospace：有的系统（比如开了全局粗体）会把它加粗，小写 l、i 糊成方块。
 * 从文件加载的字体不受系统字重调整影响。
 */
object Fonts {
    @Volatile private var regular: Typeface? = null
    @Volatile private var bold: Typeface? = null

    fun mono(context: Context): Typeface =
        regular ?: load(context, "fonts/JetBrainsMono-Regular.ttf", Typeface.MONOSPACE).also { regular = it }

    fun monoBold(context: Context): Typeface =
        bold ?: load(context, "fonts/JetBrainsMono-Bold.ttf", Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)).also { bold = it }

    private fun load(context: Context, asset: String, fallback: Typeface): Typeface =
        runCatching { Typeface.createFromAsset(context.assets, asset) }.getOrDefault(fallback)
}

fun Context.dp(v: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
fun Context.dp(v: Int): Int = dp(v.toFloat())
fun View.dp(v: Int): Int = context.dp(v)
fun Context.sp(v: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics).toInt()

/** 圆角矩形背景；[dashed] 用于设计稿里的虚线框（新建、未开启的选项）。 */
fun Context.rounded(
    fill: Int,
    radiusDp: Float,
    stroke: Int? = null,
    strokeDp: Float = 1.5f,
    dashed: Boolean = false,
): GradientDrawable = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(radiusDp).toFloat()
    if (stroke != null) {
        if (dashed) setStroke(dp(strokeDp), stroke, dp(4).toFloat(), dp(3).toFloat())
        else setStroke(dp(strokeDp), stroke)
    }
}
