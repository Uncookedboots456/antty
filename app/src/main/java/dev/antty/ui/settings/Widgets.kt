package dev.antty.ui.settings

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import dev.antty.ui.Fonts
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.Themes
import dev.antty.ui.dp
import dev.antty.ui.rounded

/*
 * 设置页的小部件，照设计稿 04 / 05 / 06 / 08 / 09 的样式：
 * 分组标题 .sec、圆角分组 .grp、行 .it、开关 .tg、分段 .seg、标签 .st、按钮 .act。
 * 颜色全部取 Palette，换主题后整页重建就跟着变。
 * 「还没做」的项统一灰色 + 虚线，点了提示「还没做」。
 *
 * 可交互的行、开关、分段、按钮都带字符串 tag（默认按标题），整页重建后按 tag 找回输入焦点和读屏焦点，
 * 见 SettingsActivity.renderBody。同一页里 tag 要唯一，重名的行传 [row] 的 key。
 */

internal const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

internal fun SettingsActivity.text(
    value: CharSequence?,
    sizeSp: Float = 14f,
    color: Int = Palette.TEXT,
    bold: Boolean = false,
    mono: Boolean = false,
): TextView = TextView(this).apply {
    text = value
    textSize = sizeSp
    setTextColor(color)
    if (mono) typeface = if (bold) Fonts.monoBold(context) else Fonts.mono(context)
    else if (bold) setTypeface(typeface, Typeface.BOLD)
}

/** 纵向排列的容器。 */
internal fun SettingsActivity.column(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

internal fun lp(width: Int = MATCH, height: Int = WRAP, weight: Float = 0f, top: Int = 0, start: Int = 0, end: Int = 0, bottom: Int = 0) =
    LinearLayout.LayoutParams(width, height, weight).apply {
        topMargin = top; marginStart = start; marginEnd = end; bottomMargin = bottom
    }

/** 分组标题（.sec）。[anchor] 给 push 的 anchor 用：进页面后滚到这一节。 */
internal fun SettingsActivity.section(body: LinearLayout, title: CharSequence, color: Int = Palette.TEXT_DIM, anchor: String? = null) {
    body.addView(text(title, 12f, color, bold = true).apply {
        isAccessibilityHeading = true
        tag = anchor ?: "section:$title"
    }, lp(top = dp(14), start = dp(4), end = dp(4), bottom = dp(6)))
}

/** 分组下面的灰色说明。 */
internal fun SettingsActivity.note(body: LinearLayout, value: CharSequence, top: Int = 8) {
    body.addView(text(value, 12f, Palette.TEXT_DIM).apply {
        setLineSpacing(0f, 1.3f)
    }, lp(top = dp(top), start = dp(4), end = dp(4)))
}

/**
 * 圆角分组（.grp）。往里加行用 [addRow]，行之间自动加 #292e42 的细线。
 * [stroke] / [dashed] 给危险分组用（危险色虚线框）。
 */
internal fun SettingsActivity.group(body: LinearLayout, stroke: Int = Palette.BAR_BORDER, dashed: Boolean = false, strokeDp: Float = 1.5f): LinearLayout {
    val g = column().apply {
        background = rounded(Palette.BAR, 12f, stroke, strokeDp = strokeDp, dashed = dashed)
        clipToOutline = true
        val pad = dp(strokeDp).coerceAtLeast(1)
        setPadding(pad, pad, pad, pad)
    }
    body.addView(g, lp())
    return g
}

internal fun SettingsActivity.addRow(group: LinearLayout, row: View) {
    if (group.childCount > 0) group.addView(View(this).apply { setBackgroundColor(Palette.DIVIDER) }, lp(height = dp(1)))
    group.addView(row, lp())
}

/** 按下时的水波纹（行、按钮）。 */
internal fun SettingsActivity.pressable(base: Drawable?, radiusDp: Float = 0f): Drawable {
    val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(radiusDp).toFloat() }
    return RippleDrawable(ColorStateList.valueOf(Themes.blend(Palette.BAR, Palette.TEXT, 0.18f)), base, mask)
}

/** 图标格（设计稿首页每一项左边的 28dp 方块）。 */
internal fun SettingsActivity.iconTile(kind: Icon.Kind, todo: Boolean): View = ImageView(this).apply {
    setImageDrawable(Icon(kind, if (todo) Palette.TEXT_DIM else Palette.TEXT, dp(18)))
    scaleType = ImageView.ScaleType.CENTER
    background = rounded(Palette.DIVIDER, 7f, if (todo) Palette.OUTLINE else null, dashed = todo)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

internal fun SettingsActivity.chevron(): View = ImageView(this).apply {
    setImageDrawable(Icon(Icon.Kind.CHEVRON_RIGHT, Palette.TEXT_DIM, dp(16)))
    scaleType = ImageView.ScaleType.CENTER
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/** 小标签（.st），比如「强制」「每次批准」「固定」。 */
internal fun SettingsActivity.tag(value: String, color: Int = Palette.TEXT, border: Int = Palette.OUTLINE, dashed: Boolean = false): TextView =
    text(value, 11f, color).apply {
        maxLines = 1
        background = rounded(0, 999f, border, strokeDp = 1f, dashed = dashed)
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }

/** 「还没做」标签：灰色虚线。 */
internal fun SettingsActivity.todoTag(): TextView = tag("还没做", Palette.TEXT_DIM, Palette.OUTLINE, dashed = true)

/**
 * 一行设置（.it）。
 * - [todo]：还没做。标题变灰、图标格变虚线、右边出「还没做」，点了提示。
 * - [trailing]：右边放开关、按钮等；没有时显示 [value] 和（可点时）箭头。
 * - [key]：重建后找回焦点用的 tag，默认「row:标题」。
 */
internal fun SettingsActivity.row(
    title: CharSequence,
    subtitle: CharSequence? = null,
    icon: Icon.Kind? = null,
    value: CharSequence? = null,
    valueMono: Boolean = false,
    titleMono: Boolean = false,
    trailing: View? = null,
    todo: Boolean = false,
    selected: Boolean = false,
    minHeightDp: Int = 52,
    key: String? = null,
    onClick: (() -> Unit)? = null,
): LinearLayout = LinearLayout(this).apply {
    tag = key ?: "row:$title"
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = dp(minHeightDp)
    setPadding(dp(14), dp(6), dp(14), dp(6))
    if (icon != null) addView(iconTile(icon, todo), lp(dp(28), dp(28), end = dp(12)))
    val texts = column()
    texts.addView(text(title, if (titleMono) 13f else 14f, if (todo) Palette.TEXT_DIM else Palette.TEXT, mono = titleMono, bold = selected))
    if (subtitle != null) texts.addView(text(subtitle, 12f, Palette.TEXT_DIM), lp(top = dp(2)))
    addView(texts, lp(0, WRAP, 1f))
    // 值最多占屏宽的四成，放不下就在中间省略，不把标题挤成两行（系统字体调大时尤其明显）
    if (value != null) addView(text(value, 13f, Palette.TEXT_DIM, mono = valueMono).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        maxWidth = resources.displayMetrics.widthPixels * 2 / 5
    }, lp(WRAP, WRAP, start = dp(8)))
    when {
        trailing != null -> addView(trailing, lp(WRAP, WRAP, start = dp(10)))
        todo -> addView(todoTag(), lp(WRAP, WRAP, start = dp(8)))
        onClick != null -> addView(chevron(), lp(dp(16), dp(16), start = dp(4)))
    }
    val click = if (todo) ({ notYet(title.toString()) }) else onClick
    if (click != null) {
        background = pressable(null)
        setOnClickListener { click() }
    }
    isSelected = selected
    if (todo) contentDescription = "$title，还没做"
}

/**
 * 开关（.tg）：44×26 的轨道、20 的圆点，开 = 强调色。用平台 Switch，读屏能读出开 / 关。
 * 先设好状态再接监听，重建界面时不会误触发。切换后读屏念「已开启 / 已关闭」
 * （切换后整页重建，读屏焦点虽然会找回来，新状态不一定会被念出来）。
 */
internal fun SettingsActivity.toggle(checked: Boolean, label: String, onChange: (Boolean) -> Unit): Switch = Switch(this).apply {
    fun track(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(13).toFloat()
        setSize(dp(44), dp(26))
        // 左右各留 3dp，圆点不贴边（和设计稿一样）
        setPadding(dp(3), 0, dp(3), 0)
    }
    trackDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_checked), track(Palette.ACCENT))
        addState(intArrayOf(), track(Palette.BAR_BORDER))
    }
    thumbDrawable = InsetDrawable(GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Palette.TEXT)
        setSize(dp(20), dp(20))
    }, dp(3))
    // 去掉主题自带的着色，用上面画好的颜色
    thumbTintList = null
    trackTintList = null
    showText = false
    text = null
    switchMinWidth = dp(44)
    minimumHeight = dp(44)
    minHeight = dp(44)
    background = null
    isChecked = checked
    contentDescription = label
    tag = "switch:$label"
    setOnCheckedChangeListener { _, v ->
        // 开关本身在 toggleRow 里对读屏不可见，从窗口根视图念
        window.decorView.announceForAccessibility(if (v) "已开启" else "已关闭")
        onChange(v)
    }
}

/** 带开关的一行：点整行也能切换。 */
internal fun SettingsActivity.toggleRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
    val sw = toggle(checked, title, onChange).apply {
        // 读屏只停在整行上，整行报成一个开关（标题、说明、开 / 关一起读）
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        // 方向键也只停在整行上（按确认键切换），不在开关上多停一下
        isFocusable = false
    }
    return row(title, subtitle, trailing = sw).apply {
        background = pressable(null)
        setOnClickListener { sw.toggle() }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Switch::class.java.name
                info.isCheckable = true
                info.isChecked = sw.isChecked
            }
        }
    }
}

/** 分段控件的一段。[todo] 的段灰色、带「还没做」，点了提示。 */
internal class Seg(val label: String, val selected: Boolean, val todo: Boolean = false, val onClick: () -> Unit = {})

/** 分段控件（.seg）：选中段强调色底、深色字；还没做的段灰字、虚线框。 */
internal fun SettingsActivity.segmented(body: LinearLayout, description: String, segs: List<Seg>) {
    val bar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        background = rounded(Palette.BAR, 10f, Palette.OUTLINE)
        clipToOutline = true
        val pad = dp(1.5f)
        setPadding(pad, pad, pad, pad)
    }
    segs.forEachIndexed { i, s ->
        val cell = column().apply {
            tag = "seg:$description:${s.label}"
            gravity = Gravity.CENTER
            addView(text(s.label, 13f, when {
                s.selected -> Palette.ON_PRIMARY
                s.todo -> Palette.TEXT_DIM
                else -> Palette.TEXT
            }, bold = s.selected).apply { gravity = Gravity.CENTER; maxLines = 1 })
            if (s.todo) addView(text("还没做", 10f, Palette.TEXT_DIM).apply { gravity = Gravity.CENTER })
            isSelected = s.selected
            contentDescription = "$description：${s.label}" + (if (s.selected) "，已选" else "") + (if (s.todo) "，还没做" else "")
            background = when {
                s.selected -> ColorDrawable(Palette.ACCENT)
                // 和其他「还没做」一样的虚线框；往里缩 3dp，不被分段控件的圆角裁掉
                s.todo -> pressable(LayerDrawable(arrayOf(
                    ColorDrawable(Palette.BAR),
                    InsetDrawable(rounded(Palette.BAR, 8f, Palette.OUTLINE, dashed = true), dp(3)),
                )))
                else -> pressable(ColorDrawable(Palette.BAR))
            }
            setOnClickListener { if (s.todo) notYet(s.label) else if (!s.selected) s.onClick() }
        }
        if (i > 0) bar.addView(View(this).apply { setBackgroundColor(Palette.OUTLINE) }, lp(dp(1), MATCH))
        bar.addView(cell, lp(0, dp(44), 1f))
    }
    body.addView(bar, lp())
}

internal enum class BtnStyle { OUTLINE, PRIMARY, DANGER, DASHED }

/** 按钮（.act 和设计稿里的主按钮），高 44dp。 */
internal fun SettingsActivity.button(label: CharSequence, style: BtnStyle = BtnStyle.OUTLINE, sizeSp: Float = 13f, onClick: () -> Unit): TextView =
    text(label, sizeSp, when (style) {
        BtnStyle.PRIMARY -> Palette.ON_PRIMARY
        BtnStyle.DANGER -> Palette.ON_DANGER
        BtnStyle.DASHED -> Palette.TEXT_DIM
        BtnStyle.OUTLINE -> Palette.TEXT
    }, bold = style == BtnStyle.PRIMARY || style == BtnStyle.DANGER).apply {
        tag = "btn:$label"
        gravity = Gravity.CENTER
        minHeight = dp(44)
        minWidth = dp(44)
        maxLines = 1
        setPadding(dp(12), 0, dp(12), 0)
        background = pressable(when (style) {
            BtnStyle.PRIMARY -> rounded(Palette.PRIMARY, 10f)
            BtnStyle.DANGER -> rounded(Palette.DANGER, 10f)
            BtnStyle.DASHED -> rounded(Palette.BAR, 10f, Palette.OUTLINE, dashed = true)
            BtnStyle.OUTLINE -> rounded(Palette.BAR, 10f, Palette.OUTLINE)
        }, 10f)
        setOnClickListener { onClick() }
    }

/** 圆形单选标记（.rd）。 */
internal fun SettingsActivity.radio(selected: Boolean): View = View(this).apply {
    val ring = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Palette.BAR)
        setStroke(dp(2), if (selected) Palette.ACCENT_FG else Palette.BAR_BORDER)
    }
    // 选中：强调色外圈 + 中间实心点
    background = if (selected) LayerDrawable(arrayOf(
        ring,
        InsetDrawable(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.ACCENT_FG) }, dp(5)),
    )) else ring
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

// ---------- 对话框 / 底部面板 ----------

/**
 * 自己画的对话框（不用平台 AlertDialog，配色对不上）：平台 Dialog + 自己的内容 + 透明窗口背景。
 * [bottom] 为真时贴底、占满宽度（选项列表），否则居中（确认、输入）。
 */
internal class Sheet(private val activity: SettingsActivity, private val bottom: Boolean) {
    val dialog = Dialog(activity, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
    val content: LinearLayout = activity.column().apply {
        background = activity.rounded(Palette.BAR, 16f, Palette.BAR_BORDER)
        setPadding(activity.dp(16), activity.dp(16), activity.dp(16), activity.dp(12))
    }
    private var onCancel: (() -> Unit)? = null
    private var decided = false

    fun title(value: String, color: Int = Palette.TEXT): Sheet {
        content.addView(activity.text(value, 16f, color, bold = true).apply { isAccessibilityHeading = true }, lp(bottom = activity.dp(8)))
        return this
    }

    fun message(value: CharSequence): Sheet {
        content.addView(activity.text(value, 13f, Palette.TEXT_DIM).apply { setLineSpacing(0f, 1.3f) }, lp(bottom = activity.dp(8)))
        return this
    }

    /** 点外面、按返回键关掉时调用（比如把开关拨回去）。点了按钮再关的不算。 */
    fun onCancel(block: () -> Unit): Sheet { onCancel = block; return this }

    /** 按钮行，从左到右；最后一个通常是主按钮。点了会先关掉对话框。 */
    fun buttons(vararg items: Triple<String, BtnStyle, () -> Unit>): Sheet {
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        items.forEachIndexed { i, (label, style, action) ->
            row.addView(activity.button(label, style, 14f) { decided = true; dialog.dismiss(); action() },
                lp(0, WRAP, 1f, start = if (i > 0) activity.dp(8) else 0))
        }
        content.addView(row, lp(top = activity.dp(8)))
        return this
    }

    fun show(): Sheet {
        val pad = activity.dp(if (bottom) 8 else 24)
        val frame = ScrollView(activity).apply {
            isFillViewport = false
            addView(content)
            setPadding(pad, pad, pad, pad)
            clipToPadding = false
        }
        dialog.setContentView(frame)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            if (!decided) onCancel?.invoke()
            activity.dialogClosed(dialog)
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            if (bottom) setGravity(Gravity.BOTTOM)
            setDimAmount(0.5f)
        }
        activity.dialogOpened(dialog)
        dialog.show()
        dialog.window?.apply {
            val maxWidth = activity.dp(if (bottom) 560 else 440)
            val screen = activity.resources.displayMetrics.widthPixels
            setLayout(minOf(screen, maxWidth), WRAP)
        }
        return this
    }

    fun dismiss() { decided = true; dialog.dismiss() }
}

/** 选项列表（底部面板）：当前值打勾，点了就选。 */
internal fun SettingsActivity.choose(title: String, note: String?, options: List<String>, selected: Int, onPick: (Int) -> Unit) {
    val sheet = Sheet(this, bottom = true).title(title)
    if (note != null) sheet.message(note)
    val list = column()
    options.forEachIndexed { i, label ->
        val check = if (i == selected) ImageView(this).apply {
            setImageDrawable(Icon(Icon.Kind.CHECK, Palette.ACCENT_FG, dp(20)))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        } else null
        list.addView(row(label, trailing = check, selected = i == selected, minHeightDp = 48) {
            sheet.dismiss()
            if (i != selected) onPick(i)
        }.apply {
            if (i == selected) background = pressable(rounded(Palette.ACCENT_SOFT, 10f), 10f)
        }, lp(top = if (i > 0) dp(2) else 0))
    }
    sheet.content.addView(list, lp())
    sheet.buttons(Triple("取消", BtnStyle.OUTLINE) {})
    sheet.show()
}

/** 确认对话框。[danger] 时主按钮用危险色。 */
internal fun SettingsActivity.confirm(
    title: String, message: CharSequence, action: String, danger: Boolean = false,
    onCancel: () -> Unit = {}, onConfirm: () -> Unit,
) {
    Sheet(this, bottom = false)
        .title(title, if (danger) Palette.DANGER else Palette.TEXT)
        .message(message)
        .onCancel(onCancel)
        .buttons(
            Triple("取消", BtnStyle.OUTLINE, onCancel),
            Triple(action, if (danger) BtnStyle.DANGER else BtnStyle.PRIMARY, onConfirm),
        )
        .show()
}

/**
 * 十六进制颜色输入：校验用 [dev.antty.settings.Settings.parseHexColor]。
 * [overridden] 时多一个「恢复默认」。
 */
internal fun SettingsActivity.hexInput(
    title: String, current: Int, default: Int, overridden: Boolean,
    onSave: (Int) -> Unit, onReset: () -> Unit,
) {
    val sheet = Sheet(this, bottom = false).title(title)
    val hex = { c: Int -> dev.antty.settings.Settings.formatHexColor(c) }
    val swatch = View(this).apply { background = rounded(current, 8f, Palette.OUTLINE) }
    val error = text(null, 12f, Palette.DANGER).apply { visibility = View.GONE }
    val input = EditText(this).apply {
        setText(hex(current))
        setSelection(text.length)
        typeface = Fonts.mono(context)
        textSize = 15f
        setTextColor(Palette.TEXT)
        setHintTextColor(Palette.TEXT_DIM)
        hint = "#7aa2f7"
        highlightColor = Palette.ACCENT_SOFT
        textCursorDrawable = rounded(Palette.ACCENT_FG, 0f).apply { setSize(dp(2), 0) }
        background = rounded(Palette.SCREEN, 8f, Palette.ACCENT_FG)
        setPadding(dp(10), 0, dp(10), 0)
        minHeight = dp(44)
        isSingleLine = true
        filters = arrayOf(InputFilter.LengthFilter(7))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        contentDescription = "$title 的颜色，十六进制"
    }
    fun parsed(): Int? = dev.antty.settings.Settings.parseHexColor(input.text.toString())
    input.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: android.text.Editable?) {
            val c = parsed()
            if (c != null) swatch.background = rounded(c, 8f, Palette.OUTLINE)
            error.visibility = View.GONE
        }
    })
    val save = {
        val c = parsed()
        if (c == null) {
            error.text = "要写成 #RRGGBB，比如 #7aa2f7"
            error.visibility = View.VISIBLE
        } else {
            sheet.dismiss()
            onSave(c)
        }
    }
    input.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { save(); true } else false }

    sheet.content.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(swatch, lp(dp(44), dp(44), end = dp(10)))
        addView(input, lp(0, WRAP, 1f))
    }, lp())
    sheet.content.addView(error, lp(top = dp(6)))
    sheet.content.addView(text("默认 ${hex(default)}" + if (overridden) " · 现在是你改过的颜色" else "", 12f, Palette.TEXT_DIM, mono = false), lp(top = dp(6)))

    // 按钮自己排：「恢复默认」在左，「取消」「保存」在右；保存要先校验，不能一点就关
    val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    if (overridden) buttons.addView(button("恢复默认", BtnStyle.OUTLINE, 14f) { sheet.dismiss(); onReset() }, lp(0, WRAP, 1f, end = dp(8)))
    buttons.addView(button("取消", BtnStyle.OUTLINE, 14f) { sheet.dismiss() }, lp(0, WRAP, 1f, end = dp(8)))
    buttons.addView(button("保存", BtnStyle.PRIMARY, 14f) { save() }, lp(0, WRAP, 1f))
    sheet.content.addView(buttons, lp(top = dp(14)))

    // 输入框一出来就弹系统输入法（设置页允许系统输入法）
    sheet.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    input.requestFocus()
    sheet.show()
}
