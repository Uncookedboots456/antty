package dev.antty.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View

/**
 * 界面的配色和尺寸，取自设计稿（画布 01 主屏、01b 键盘展开）的低保真线框。
 * 以后做外观设置（画布 04 屏）时，这些值改成从主题和配置文件读。
 */
object Palette {
    const val SCREEN = 0xFFF4F4F4.toInt()
    const val BAR = 0xFFFFFFFF.toInt()
    const val BAR_BORDER = 0xFFCCCCCC.toInt()
    const val TEXT = 0xFF222222.toInt()
    const val TEXT_DIM = 0xFF555555.toInt()
    const val CHIP_BORDER = 0xFFBBBBBB.toInt()
    const val CHIP_ACTIVE = 0xFFE6E6E6.toInt()
    const val TERMINAL_BG = 0xFF2B2B2B.toInt()
    const val TERMINAL_FG = 0xFFE6E6E6.toInt()
    const val KEY = 0xFFFFFFFF.toInt()
    const val KEY_BORDER = 0xFF9A9A9A.toInt()
    const val KEY_SPECIAL = 0xFFC9C9C9.toInt()
    const val KEY_PRESSED = 0xFFB0B0B0.toInt()
    const val KEY_LATCHED = 0xFF222222.toInt()
    const val KEYBOARD_PANEL = 0xFFDCDCDC.toInt()
    const val CARD_BORDER = 0xFF222222.toInt()
    const val CODE_BG = 0xFFEFEFEF.toInt()
    const val PRIMARY = 0xFF222222.toInt()
    const val ON_PRIMARY = 0xFFFFFFFF.toInt()
    const val OUTLINE = 0xFF999999.toInt()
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
