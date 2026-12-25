package dev.antty.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.TextView

/**
 * 全应用共用的按钮（主屏对话框和引导、批准卡片、设置页）：44dp 高、圆角 12、没有边框。
 * 主要 = 强调色实底（一屏最多一个），次要 = FILL_2（Liquid Glass 时是半透明的），文字按钮 = 强调色字。
 */
enum class BtnStyle { TONAL, PRIMARY, GHOST, DANGER, DANGER_SOFT }

/** Classic 圆角 12；Liquid Glass 是胶囊（44 高的一半），带一圈高光 */
private val BTN_RADIUS: Float get() = if (Palette.GLASS) 22f else 12f

/** 按钮用 TextView 画，但读屏念「按钮」。 */
private class ButtonView(context: Context) : TextView(context) {
    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
}

fun Context.styledButton(label: CharSequence, style: BtnStyle = BtnStyle.TONAL, sizeSp: Float = 15f, onClick: (() -> Unit)? = null): TextView =
    ButtonView(this).apply {
        text = label
        textSize = sizeSp
        gravity = Gravity.CENTER
        minHeight = dp(44)
        minWidth = dp(44)
        maxLines = 1
        val pad = if (style == BtnStyle.GHOST) dp(12) else dp(18)
        setPadding(pad, 0, pad, 0)
        applyBtnStyle(style)
        if (onClick != null) setOnClickListener { onClick() }
    }

/** 换成 [style] 的底色、字色和字重（批准卡片的「允许一次」按风险换）。 */
fun TextView.applyBtnStyle(style: BtnStyle) {
    val (bg, fg) = when (style) {
        BtnStyle.PRIMARY -> Palette.PRIMARY to Palette.ON_PRIMARY
        BtnStyle.TONAL -> Palette.FILL_2 to Palette.TEXT
        BtnStyle.GHOST -> null to Palette.ACCENT_FG
        BtnStyle.DANGER -> Palette.DANGER to Palette.ON_DANGER
        BtnStyle.DANGER_SOFT -> Palette.dangerTint() to Palette.DANGER
    }
    setTextColor(fg)
    typeface = if (style == BtnStyle.PRIMARY || style == BtnStyle.DANGER) UiType.SEMIBOLD else UiType.MEDIUM
    val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = context.dp(BTN_RADIUS).toFloat() }
    background = RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), bg?.let { context.buttonFace(it) }, mask)
}

/** 按钮的底：Classic 是实色块，Liquid Glass 加高光边 */
fun Context.buttonFace(color: Int): Drawable =
    if (Palette.GLASS) RimDrawable(color, dp(BTN_RADIUS).toFloat(), resources.displayMetrics.density) else rounded(color, BTN_RADIUS)

/** 复选框的样子（22dp，圆角 7）：没选中是 2dp 的 STROKE 框，选中是强调色实底加勾。 */
fun Context.checkboxDrawable(checked: Boolean): Drawable {
    val size = dp(22)
    return if (checked) LayerDrawable(arrayOf(
        rounded(Palette.ACCENT, 7f).apply { setSize(size, size) },
        InsetDrawable(Icon(Icon.Kind.CHECK, Palette.ON_PRIMARY, dp(16), strokeWidth = 2.6f), dp(3)),
    )) else rounded(Color.TRANSPARENT, 7f, Palette.STROKE, strokeDp = 2f).apply { setSize(size, size) }
}
