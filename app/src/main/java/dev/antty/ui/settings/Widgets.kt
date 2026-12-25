package dev.antty.ui.settings

import dev.antty.ui.BtnStyle
import dev.antty.ui.styledButton
import dev.antty.ui.checkboxDrawable
import dev.antty.R
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import dev.antty.ui.Fonts
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.Themes
import dev.antty.ui.UiType
import dev.antty.ui.dp
import dev.antty.ui.rounded
import dev.antty.ui.surface
import dev.antty.ui.GlassTileDrawable
import dev.antty.ui.glassPanel

/*
 * 设置页的小部件（界面 v1.0，画布「antty 界面重设计」的「00 设计规范」）：
 * - 层次靠明度、不靠描边：分组是 RAISED 底、圆角 14，组内只有一条 1dp 的 FILL 细线（有图标的行从图标后面开始）。
 * - 设置项只有一种样子：分组 + 行（跳转 / 开关 / 滑条 / 还没做）；多选一用带预览的选项块（CursorOptions 的 optionCards）。
 * - 字号：页面标题 20/600，行标题 16，数值 15，分组标题 13/500，说明 13，注释 12。
 * - 强调色只做信号：主按钮、选中、开关开、焦点、运行中。「还没做」是灰字 + 半透明图标，点了提示。
 *
 * 可交互的行、开关、分段、按钮都带字符串 tag（默认按标题），整页重建后按 tag 找回输入焦点和读屏焦点，
 * 见 SettingsActivity.renderBody。同一页里 tag 要唯一，重名的行传 [row] 的 key。
 */

internal const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** 图标底、标签、提示条的色调。 */
internal enum class Tone { NEUTRAL, ACCENT, DANGER }

/** [bold] 是 600；[weight] 可以直接给 400 / 500 / 600。 */
internal fun SettingsActivity.text(
    value: CharSequence?,
    sizeSp: Float = 14f,
    color: Int = Palette.TEXT,
    bold: Boolean = false,
    mono: Boolean = false,
    weight: Int = if (bold) 600 else 400,
): TextView = TextView(this).apply {
    text = value
    textSize = sizeSp
    setTextColor(color)
    typeface = if (mono) (if (weight >= 600) Fonts.monoBold(context) else Fonts.mono(context)) else UiType.weight(weight)
}

/** 纵向排列的容器。 */
internal fun SettingsActivity.column(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

internal fun lp(width: Int = MATCH, height: Int = WRAP, weight: Float = 0f, top: Int = 0, start: Int = 0, end: Int = 0, bottom: Int = 0) =
    LinearLayout.LayoutParams(width, height, weight).apply {
        topMargin = top; marginStart = start; marginEnd = end; bottomMargin = bottom
    }

/**
 * 分组标题（13sp / 500，和分组里的文字对齐）。[anchor] 给 push 的 anchor 用：进页面后滚到这一节。
 * [action] 是标题右边的文字按钮（比如「恢复默认」），[trailing] 放别的（比如「还没做」）。
 */
internal fun SettingsActivity.section(
    body: LinearLayout,
    title: CharSequence,
    color: Int = Palette.TEXT_DIM,
    anchor: String? = null,
    top: Int = 24,
    action: Pair<String, () -> Unit>? = null,
    trailing: View? = null,
) {
    val label = text(title, 13f, color, weight = 500).apply { isAccessibilityHeading = true }
    val view: View = if (action == null && trailing == null) label else LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(label, lp(0, WRAP, 1f))
        if (trailing != null) addView(trailing, lp(WRAP, WRAP, start = dp(12)))
        if (action != null) addView(text(action.first, 13f, Palette.ACCENT_FG, weight = 500).apply {
            tag = "action:${action.first}"
            gravity = Gravity.CENTER
            minHeight = dp(36)
            setPadding(dp(8), 0, dp(8), 0)
            background = pressable(null, 10f)
            setOnClickListener { action.second() }
        }, lp(WRAP, WRAP, start = dp(8), end = -dp(8)))
    }
    view.tag = anchor ?: "section:$title"
    // 有文字按钮时上下各收一点，按钮的 36dp 点按区域不把分组推远
    val shrink = if (action != null) dp(9) else 0
    body.addView(view, lp(top = dp(top) - shrink, start = dp(16), end = dp(16), bottom = dp(8) - shrink))
}

/** 分组下面的注释（12sp，TEXT_3）。 */
internal fun SettingsActivity.note(body: LinearLayout, value: CharSequence, top: Int = 8) {
    body.addView(text(value, 12f, Palette.TEXT_3).apply {
        setLineSpacing(0f, 1.35f)
    }, lp(top = dp(top), start = dp(16), end = dp(16)))
}

/** 圆角分组：RAISED 底、圆角 14、没有边框。往里加行用 [addRow]。 */
internal fun SettingsActivity.group(body: LinearLayout, top: Int = 0): LinearLayout {
    val g = column().apply {
        background = surface(14f)
        clipToOutline = true
    }
    body.addView(g, lp(top = dp(top)))
    return g
}

/** 一行：记下有没有图标，分隔线从图标后面开始。 */
internal class RowLayout(context: Context) : LinearLayout(context) {
    var hasIcon = false
    var titleView: TextView? = null
    var valueView: TextView? = null

    /** 数值太长会把标题挤得从单词中间断开（英文、大字号）：先让数值缩短，标题里最长的词总要放得下。 */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val t = titleView ?: return
        val v = valueView ?: return
        val word = t.text.split(' ').maxOf { t.paint.measureText(it) }.toInt() + 1
        val lack = word - t.measuredWidth
        if (lack <= 0 || v.measuredWidth <= lack) return
        v.maxWidth = v.measuredWidth - lack
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** 图标格多大：Classic 32dp 方块，Liquid Glass 38dp 圆片 */
private val TILE get() = if (Palette.GLASS) 38 else 32

/** 行之间自动加 1dp 的细线：有图标的行从图标后面开始，没有图标的从文字开始（16dp）。 */
internal fun SettingsActivity.addRow(group: LinearLayout, row: View) {
    if (group.childCount > 0) {
        val inset = if ((row as? RowLayout)?.hasIcon == true) dp(16 + TILE + 14) else dp(16)
        group.addView(View(this).apply { setBackgroundColor(Palette.FILL) }, lp(height = dp(1), start = inset))
    }
    group.addView(row, lp())
}

/** 按下时的水波纹（行、按钮）。 */
internal fun SettingsActivity.pressable(base: Drawable?, radiusDp: Float = 0f): Drawable {
    val mask = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(radiusDp).toFloat() }
    return RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), base, mask)
}

/** 图标格：32dp、圆角 9，FILL 底、次要文字色的图标；强调色、危险色是对应的淡底。Liquid Glass 是 38dp 的小圆玻璃片。[todo] 半透明。 */
internal fun SettingsActivity.iconTile(kind: Icon.Kind, todo: Boolean = false, tone: Tone = Tone.NEUTRAL): View = ImageView(this).apply {
    val (bg, fg) = when (tone) {
        Tone.NEUTRAL -> Palette.FILL to if (Palette.GLASS) Palette.TEXT else Palette.TEXT_DIM
        Tone.ACCENT -> Palette.accentTint() to Palette.ACCENT_FG
        Tone.DANGER -> Palette.dangerTint() to Palette.DANGER
    }
    setImageDrawable(Icon(kind, fg, dp(18), strokeWidth = 1.75f))
    scaleType = ImageView.ScaleType.CENTER
    background = if (Palette.GLASS) GlassTileDrawable(resources.displayMetrics.density) else rounded(bg, 9f)
    if (todo) alpha = 0.5f
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

internal fun SettingsActivity.chevron(): View = ImageView(this).apply {
    setImageDrawable(Icon(Icon.Kind.CHEVRON_RIGHT, Palette.TEXT_3, dp(18), strokeWidth = 1.75f))
    scaleType = ImageView.ScaleType.CENTER
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/** 小标签：22dp 高、圆角 6、淡底，没有边框（「强制」「已安装」「4 项问题」）。 */
internal fun SettingsActivity.tag(value: String, tone: Tone = Tone.NEUTRAL): TextView {
    val (bg, fg) = when (tone) {
        Tone.NEUTRAL -> Palette.FILL to Palette.TEXT_DIM
        Tone.ACCENT -> Palette.accentTint() to Palette.ACCENT_FG
        Tone.DANGER -> Palette.dangerTint() to Palette.DANGER
    }
    return text(value, 12f, fg, weight = 500).apply {
        maxLines = 1
        gravity = Gravity.CENTER
        minHeight = dp(22)
        background = rounded(bg, 6f)
        setPadding(dp(8), 0, dp(8), 0)
    }
}

/** 「还没做」：灰色小字，不加框。 */
internal fun SettingsActivity.soon(label: String = getString(R.string.common_not_yet)): TextView = text(label, 12f, Palette.TEXT_3, weight = 500).apply { maxLines = 1 }

/**
 * 一行设置（最低 56dp，左右 16）。
 * - [todo]：还没做。标题变 TEXT_3、图标半透明、右边「还没做」，点了提示。
 * - [trailing]：右边放开关、按钮、标签等；没有时显示 [value] 和（可点时）箭头。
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
    minHeightDp: Int = 56,
    key: String? = null,
    iconTone: Tone = Tone.NEUTRAL,
    titleWeight: Int = 400,
    onClick: (() -> Unit)? = null,
): RowLayout = RowLayout(this).apply {
    tag = key ?: "row:$title"
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = dp(minHeightDp)
    setPadding(dp(16), dp(10), dp(16), dp(10))
    if (icon != null) {
        hasIcon = true
        addView(iconTile(icon, todo, iconTone), lp(dp(TILE), dp(TILE), end = dp(14)))
    }
    val texts = column()
    texts.addView(text(title, if (titleMono) 14f else 16f, if (todo) Palette.TEXT_3 else Palette.TEXT, mono = titleMono, weight = titleWeight).also { titleView = it })
    if (subtitle != null) texts.addView(text(subtitle, 13f, Palette.TEXT_DIM).apply { setLineSpacing(0f, 1.15f) }, lp(top = dp(2)))
    addView(texts, lp(0, WRAP, 1f))
    // 数值最多占内容列宽的四成多（随单栏限宽同步），放不下就在中间省略
    if (value != null && !todo) addView(text(value, if (valueMono) 13f else 15f, Palette.TEXT_DIM, mono = valueMono).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        maxWidth = dp(metrics.rowValueMaxWidthDp)
        fontFeatureSettings = "tnum"
    }.also { valueView = it }, lp(WRAP, WRAP, start = dp(12)))
    when {
        todo -> addView(soon(), lp(WRAP, WRAP, start = dp(12)))
        trailing != null -> addView(trailing, lp(WRAP, WRAP, start = dp(12)))
        onClick != null -> addView(chevron(), lp(dp(18), dp(18), start = dp(6), end = -dp(4)))
    }
    val click = if (todo) ({ notYet(title.toString()) }) else onClick
    if (click != null) {
        background = pressable(null)
        setOnClickListener { click() }
    }
    isSelected = selected
    if (todo) contentDescription = getString(R.string.settings_todo_desc, title)
}

/**
 * 开关：自绘的 [AnttySwitch]（48×28 轨道，开 = 强调色、圆点放大带勾），读屏读出开 / 关。
 * 先设好状态再接监听，重建界面时不会误触发。切换后读屏念「已开启 / 已关闭」。
 */
internal fun SettingsActivity.toggle(checked: Boolean, label: String, onChange: (Boolean) -> Unit): AnttySwitch = AnttySwitch(this).apply {
    isChecked = checked
    contentDescription = label
    tag = "switch:$label"
    setOnCheckedChangeListener { _, v ->
        // 开关本身在 toggleRow 里对读屏不可见，从窗口根视图念
        window.decorView.announceForAccessibility(getString(if (v) R.string.settings_announce_on else R.string.settings_announce_off))
        onChange(v)
    }
}

/** 带开关的一行：点整行也能切换。[enabled] 为 false 时整行变灰、不能点（比如「拖尾」要先开移动动画）。 */
internal fun SettingsActivity.toggleRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    icon: Icon.Kind? = null,
    iconTone: Tone = Tone.NEUTRAL,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
): RowLayout {
    val sw = toggle(checked, title, onChange).apply {
        // 读屏只停在整行上，整行报成一个开关（标题、说明、开 / 关一起读）
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        // 方向键也只停在整行上（按确认键切换），不在开关上多停一下
        isFocusable = false
        isEnabled = enabled
    }
    return row(title, subtitle, icon = icon, iconTone = iconTone, trailing = sw).apply {
        background = pressable(null)
        isEnabled = enabled
        if (enabled) setOnClickListener { sw.toggle() } else {
            alpha = 0.5f
            isFocusable = false
        }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Switch::class.java.name
                info.isCheckable = true
                info.isChecked = sw.isChecked
                info.isEnabled = enabled
            }
        }
    }
}

/** 设置页的按钮：共用样式（[styledButton]）加上重建后找回焦点用的 tag。 */
internal fun SettingsActivity.button(label: CharSequence, style: BtnStyle = BtnStyle.TONAL, sizeSp: Float = 15f, onClick: () -> Unit): TextView =
    styledButton(label, style, sizeSp, onClick).apply { tag = "btn:$label" }

/** 单选圈（22dp）：没选中是 2dp 的 STROKE 圈，选中是强调色圈加中间的实心点。 */
internal fun SettingsActivity.radio(selected: Boolean): View = View(this).apply {
    val ring = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.TRANSPARENT)
        setStroke(dp(2), if (selected) Palette.ACCENT_FG else Palette.STROKE)
    }
    background = if (selected) LayerDrawable(arrayOf(
        ring,
        InsetDrawable(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.ACCENT_FG) }, dp(6)),
    )) else ring
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/** 复选框（22dp，圆角 7）：没选中是 2dp 的 STROKE 框，选中是强调色实底加勾。 */
internal fun SettingsActivity.checkbox(checked: Boolean): View = View(this).apply {
    background = context.checkboxDrawable(checked)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/**
 * 滑条行（放在分组里）：标签和数值一行，滑条在下面，[scale] 是两头的说明（「0.4 秒」「3 秒」）。
 * 拖动时松手才存，方向键 / 读屏一格一格调时停 400ms 再存；[live] 拖动中每一格都调（更新预览）。
 * 拖动中、或者滑条有焦点时挡住整页重建（会把滑条换掉）。[leading] 放在标签左边（比如闪烁预览）。
 */
internal fun SettingsActivity.sliderRow(
    label: String,
    saveKey: String,
    min: Int,
    max: Int,
    current: Int,
    show: (Int) -> String,
    scale: Pair<String, String>? = null,
    leading: View? = null,
    enabled: Boolean = true,
    live: (Int) -> Unit = {},
    save: (Int) -> Unit,
): RowLayout {
    val value = text(show(current), 15f, if (enabled) Palette.TEXT_DIM else Palette.TEXT_3).apply {
        maxLines = 1
        fontFeatureSettings = "tnum"
    }
    var tracking = false
    val bar = SeekBar(this).apply {
        tag = "seek:$label"
        // 先换轨道再设范围和进度：反过来时最小值不为 0 的滑条（如 32..64）填充不刷新
        progressDrawable = sliderTrack()
        thumb = sliderThumb()
        this.min = min
        this.max = max
        progress = current.coerceIn(min, max)
        splitTrack = false
        minHeight = dp(4)
        maxHeight = dp(4)
        // 两边留出半个圆点，轨道两头和文字对齐（外边距抵掉）
        setPadding(dp(14), 0, dp(14), 0)
        isEnabled = enabled
        if (!enabled) alpha = 0.4f
        contentDescription = label
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                value.text = show(p)
                live(p)
                if (fromUser && !tracking) debounce(saveKey, 400) { save(p) }
            }
            override fun onStartTrackingTouch(sb: SeekBar) { tracking = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                tracking = false
                cancelDebounced(saveKey)
                save(sb.progress)
                releaseRender()
            }
        })
        setOnFocusChangeListener { _, has -> if (!has) { flushDebounced(saveKey); releaseRender() } }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun sendAccessibilityEvent(host: View, eventType: Int) {
                super.sendAccessibilityEvent(host, eventType)
                if (eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED) {
                    host.post { flushDebounced(saveKey); releaseRender() }
                }
            }
        }
    }
    // 拖动中或有焦点时挡住整页重建；和页面里已经登记的挡板合在一起
    val previous = holdRender
    holdRender = { previous?.invoke() == true || tracking || bar.isFocused || bar.isAccessibilityFocused }

    return RowLayout(this).apply {
        tag = "slider:$label"
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(8))
        clipToPadding = false // 滑到头时圆点有一半在内边距里
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            if (leading != null) addView(leading, lp(dp(44), dp(28), end = dp(12)))
            addView(text(label, 16f, if (enabled) Palette.TEXT else Palette.TEXT_3).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, lp(0, WRAP, 1f))
            addView(value, lp(WRAP, WRAP, start = dp(12)))
        }, lp())
        addView(bar, lp(height = dp(36), start = -dp(14), end = -dp(14)))
        if (scale != null) addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(text(scale.first, 12f, Palette.TEXT_3), lp(0, WRAP, 1f))
            addView(text(scale.second, 12f, Palette.TEXT_3))
        }, lp(top = -dp(4)))
    }
}

/** 滑条轨道：4dp、FILL_2 底，走过的部分是强调色。 */
private fun SettingsActivity.sliderTrack(): Drawable {
    val h = dp(4)
    val bg = GradientDrawable().apply { setColor(Palette.FILL_2); cornerRadius = h / 2f }
    val fg = ClipDrawable(GradientDrawable().apply { setColor(Palette.ACCENT); cornerRadius = h / 2f }, Gravity.START, ClipDrawable.HORIZONTAL)
    return LayerDrawable(arrayOf(bg, fg)).apply {
        setId(0, android.R.id.background)
        setId(1, android.R.id.progress)
    }
}

/** 滑条圆点：20dp 的正文色圆，外面一圈 4dp 的分组底色把它和轨道隔开。 */
private fun SettingsActivity.sliderThumb(): Drawable {
    val ring = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (Palette.GLASS) 0 else Palette.RAISED); setSize(dp(28), dp(28)) }
    val dot = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.TEXT) }
    return LayerDrawable(arrayOf(ring, InsetDrawable(dot, dp(4))))
}

/**
 * 提示条：左边一个图标，标题、说明、可选的文字按钮。危险的用危险色淡底（不描边），普通的就是分组底色。
 */
internal fun SettingsActivity.callout(
    tone: Tone,
    title: String,
    message: CharSequence,
    mono: Boolean = false,
    action: Pair<String, () -> Unit>? = null,
): View = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    background = surface(14f, tint = if (tone == Tone.DANGER) Palette.dangerTint(amount = 0.1f) else null)
    setPadding(dp(16), dp(14), dp(16), dp(if (action != null) 6 else 14))
    addView(ImageView(context).apply {
        setImageDrawable(Icon(if (tone == Tone.DANGER) Icon.Kind.ALERT else Icon.Kind.INFO,
            if (tone == Tone.DANGER) Palette.DANGER else Palette.TEXT_DIM, dp(20), strokeWidth = 1.75f))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, lp(dp(20), dp(20), top = dp(1), end = dp(12)))
    val texts = column()
    texts.addView(text(title, 15f, Palette.TEXT, weight = 600))
    if (message.isNotEmpty()) texts.addView(text(message, if (mono) 12f else 13f, if (mono) Palette.TEXT else Palette.TEXT_DIM, mono = mono).apply {
        setLineSpacing(0f, 1.3f)
    }, lp(top = dp(4)))
    if (action != null) texts.addView(button(action.first, BtnStyle.GHOST) { action.second() }, lp(WRAP, WRAP, top = dp(2), start = -dp(12)))
    addView(texts, lp(0, WRAP, 1f))
}

// ---------- 对话框 / 底部面板 ----------

/**
 * 自己画的对话框（平台 AlertDialog 配色对不上）：OVERLAY 底，背后半透明遮罩。
 * [bottom] 为真时贴底、顶上两个圆角 20 加一根拖动条（选项、取色），否则居中、圆角 20（确认、输入）。
 */
internal class Sheet(private val activity: SettingsActivity, bottom: Boolean) {
    /** 贴底（选项、取色）还是居中（确认、输入）。在 apply 里写 bottom 会变成 View.getBottom()，所以另起名字。 */
    private val docked = bottom
    val dialog = Dialog(activity, R.style.AnttyDialog)
    private var frameView: ScrollView? = null
    val content: LinearLayout = activity.column().apply {
        // 选中行的底往两边多出 8dp，别被内边距裁掉圆角
        clipToPadding = false
        if (docked) {
            setPadding(activity.dp(16), activity.dp(8), activity.dp(16), activity.dp(20))
            addView(View(activity).apply {
                background = activity.rounded(Palette.STROKE, 2f)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(activity.dp(36), activity.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = activity.dp(16)
            })
        } else {
            if (!Palette.GLASS) background = activity.rounded(Palette.OVERLAY, 20f)
            setPadding(activity.dp(24), activity.dp(24), activity.dp(24), activity.dp(20))
        }
    }
    private var onCancel: (() -> Unit)? = null
    private var decided = false

    fun title(value: String, color: Int = Palette.TEXT): Sheet {
        content.addView(activity.text(value, 18f, color, weight = 600).apply { isAccessibilityHeading = true }, lp())
        return this
    }

    fun message(value: CharSequence): Sheet {
        content.addView(activity.text(value, 14f, Palette.TEXT_DIM).apply { setLineSpacing(0f, 1.4f) }, lp(top = activity.dp(8)))
        return this
    }

    /** 点外面、按返回键关掉时调用（比如把开关拨回去）。点了按钮再关的不算。 */
    fun onCancel(block: () -> Unit): Sheet { onCancel = block; return this }

    /** 按钮行，从左到右等宽；最后一个通常是主按钮。点了会先关掉对话框。 */
    fun buttons(vararg items: Triple<String, BtnStyle, () -> Unit>): Sheet {
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        items.forEachIndexed { i, (label, style, action) ->
            row.addView(activity.button(label, style) { decided = true; dialog.dismiss(); action() },
                lp(0, WRAP, 1f, start = if (i > 0) activity.dp(8) else 0))
        }
        content.addView(row, lp(top = activity.dp(20)))
        return this
    }

    fun show(): Sheet {
        val frame = ScrollView(activity).apply {
            isFillViewport = false
            addView(content)
            clipToPadding = false
        }
        frameView = frame
        dialog.setContentView(frame)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            if (!decided) onCancel?.invoke()
            activity.sheetClosed(this)
            activity.dialogClosed(dialog)
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            if (docked) setGravity(Gravity.BOTTOM)
            setDimAmount(0.6f)
        }
        activity.dialogOpened(dialog)
        activity.sheetOpened(this)
        dialog.show()
        updateLayout()
        return this
    }

    /** 按当前窗口实时宽度更新面板宽度与圆角形态（宽屏底部面板四周圆角 20 悬浮，手机铺满贴底仅顶两角圆）。 */
    fun updateLayout() {
        if (Palette.GLASS) {
            // 悬浮的一整块玻璃：贴底的也离边 8dp、四角都圆
            val gap = activity.dp(if (docked) 8 else 24)
            val full = activity.window.decorView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
            val max = activity.dp(if (docked) dev.antty.ui.LayoutMetrics.SHEET_BOTTOM_MAX_WIDTH_DP else dev.antty.ui.LayoutMetrics.SHEET_CENTER_MAX_WIDTH_DP)
            dialog.glassPanel(minOf(full - 2 * gap, max), if (docked) gap else null)
            return
        }
        val maxDp = if (docked) dev.antty.ui.LayoutMetrics.SHEET_BOTTOM_MAX_WIDTH_DP else dev.antty.ui.LayoutMetrics.SHEET_CENTER_MAX_WIDTH_DP
        val floatingDocked = docked && activity.metrics.widthDp > maxDp
        if (docked) {
            val r = activity.dp(20).toFloat()
            content.background = GradientDrawable().apply {
                setColor(Palette.OVERLAY)
                cornerRadii = if (floatingDocked) floatArrayOf(r, r, r, r, r, r, r, r)
                else floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            content.setPadding(activity.dp(16), activity.dp(8), activity.dp(16), activity.dp(20))
            val bPad = if (floatingDocked) activity.dp(16) else 0
            frameView?.setPadding(0, 0, 0, bPad)
        } else {
            val pad = activity.dp(24)
            frameView?.setPadding(pad, pad, pad, pad)
        }
        val w = if (activity.metrics.widthDp > maxDp) activity.dp(maxDp) else MATCH
        dialog.window?.setLayout(w, WRAP)
    }

    fun dismiss() { decided = true; dialog.dismiss() }
}

/** 选项面板（贴底）：点一项就选中并收起；当前值有浅底和勾。点外面或返回键取消。 */
internal fun SettingsActivity.choose(title: String, note: String?, options: List<String>, selected: Int, onPick: (Int) -> Unit) {
    val sheet = Sheet(this, bottom = true).title(title)
    if (note != null) sheet.message(note)
    val list = column()
    options.forEachIndexed { i, label ->
        val current = i == selected
        list.addView(LinearLayout(this).apply {
            tag = "choice:$label"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            // 外面板圆角 20dp，列表净内缩 8dp，选中项圆角 12dp（20 - 8 = 12 同心），文字仍对齐标题 16dp
            setPadding(dp(8), 0, dp(8), 0)
            addView(text(label, 16f, Palette.TEXT, weight = if (current) 500 else 400), lp(0, WRAP, 1f))
            if (current) addView(ImageView(context).apply {
                setImageDrawable(Icon(Icon.Kind.CHECK, Palette.ACCENT_FG, dp(20), strokeWidth = 2.4f))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, lp(dp(20), dp(20)))
            background = pressable(if (current) rounded(if (Palette.GLASS) Palette.FILL else Themes.blend(Palette.OVERLAY, Palette.TEXT, 0.07f), 12f) else null, 12f)
            isSelected = current
            contentDescription = if (current) getString(R.string.settings_current_desc, label) else label
            setOnClickListener {
                sheet.dismiss()
                if (!current) onPick(i)
            }
        }, lp())
    }
    sheet.content.addView(list, lp(top = dp(12), start = -dp(8), end = -dp(8)))
    sheet.show()
}

/** 确认对话框（居中）。[danger] 时确认键用危险色。 */
internal fun SettingsActivity.confirm(
    title: String, message: CharSequence, action: String, danger: Boolean = false,
    onCancel: () -> Unit = {}, onConfirm: () -> Unit,
) {
    Sheet(this, bottom = false)
        .title(title)
        .message(message)
        .onCancel(onCancel)
        .buttons(
            Triple(getString(R.string.common_cancel), BtnStyle.TONAL, onCancel),
            Triple(action, if (danger) BtnStyle.DANGER else BtnStyle.PRIMARY, onConfirm),
        )
        .show()
}

/**
 * 十六进制颜色输入（居中）：校验用 [dev.antty.settings.Settings.parseHexColor]。
 * [overridden] 时多一个「恢复默认」。
 */
internal fun SettingsActivity.hexInput(
    title: String, current: Int, default: Int, overridden: Boolean,
    onSave: (Int) -> Unit, onReset: () -> Unit,
) {
    val sheet = Sheet(this, bottom = false).title(title)
    val hex = { c: Int -> dev.antty.settings.Settings.formatHexColor(c) }
    // 浅色主题上白色、浅色的色块会和底色混在一起，加一圈细边
    val edge: Int? = if (Palette.DARK) null else Palette.STROKE
    val swatch = View(this).apply { background = rounded(current, 12f, edge, strokeDp = 1f) }
    val error = text(null, 12f, Palette.DANGER).apply { visibility = View.GONE }
    val input = EditText(this).apply {
        setText(hex(current))
        setSelection(text.length)
        typeface = Fonts.mono(context)
        textSize = 15f
        setTextColor(Palette.TEXT)
        setHintTextColor(Palette.TEXT_3)
        hint = "#7aa2f7"
        highlightColor = Palette.accentTint(Palette.TERMINAL_BG)
        textCursorDrawable = rounded(Palette.ACCENT_FG, 0f).apply { setSize(dp(2), 0) }
        background = rounded(Palette.TERMINAL_BG, 12f, Palette.ACCENT_FG, strokeDp = 2f)
        setPadding(dp(12), 0, dp(12), 0)
        isSingleLine = true
        // setSingleLine 会把最小高度改回一行，所以放在它后面
        minHeight = dp(44)
        filters = arrayOf(InputFilter.LengthFilter(7))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        contentDescription = getString(R.string.settings_hex_desc, title)
    }
    fun parsed(): Int? = dev.antty.settings.Settings.parseHexColor(input.text.toString())
    input.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: android.text.Editable?) {
            val c = parsed()
            if (c != null) swatch.background = rounded(c, 12f, edge, strokeDp = 1f)
            error.visibility = View.GONE
        }
    })
    val save = {
        val c = parsed()
        if (c == null) {
            error.text = getString(R.string.settings_hex_error)
            error.visibility = View.VISIBLE
        } else {
            sheet.dismiss()
            onSave(c)
        }
    }
    input.onDone { save() }

    sheet.content.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(swatch, lp(dp(44), dp(44), end = dp(12)))
        addView(input, lp(0, WRAP, 1f))
    }, lp(top = dp(16)))
    sheet.content.addView(error, lp(top = dp(6)))
    sheet.content.addView(text(getString(R.string.settings_default_hex, hex(default)), 12f, Palette.TEXT_3), lp(top = dp(8)))

    // 按钮自己排：「恢复默认」在左，「取消」「保存」在右；保存要先校验，不能一点就关
    val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    if (overridden) buttons.addView(button(getString(R.string.settings_restore_default), BtnStyle.GHOST) { sheet.dismiss(); onReset() }, lp(WRAP, WRAP, start = -dp(12)))
    buttons.addView(View(this), lp(0, 0, 1f))
    buttons.addView(button(getString(R.string.common_cancel), BtnStyle.TONAL) { sheet.dismiss() }, lp(WRAP, WRAP, end = dp(8)))
    buttons.addView(button(getString(R.string.common_save), BtnStyle.PRIMARY) { save() }, lp(WRAP, WRAP))
    sheet.content.addView(buttons, lp(top = dp(20)))

    // 输入框一出来就弹系统输入法（设置页允许系统输入法）
    sheet.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    input.requestFocus()
    sheet.show()
}

/**
 * 一行文字输入（居中）：[message] 是输入框上面的说明（可空），[validate] 返回出错时显示的文字（null 表示能提交）。
 * 提交前先校验，不对就留在对话框里；[mono] 时用等宽字（镜像名这类）。
 */
internal fun SettingsActivity.textInput(
    title: String, message: CharSequence?, initial: String, hint: String, action: String,
    mono: Boolean = false, password: Boolean = false, validate: (String) -> String?, onSubmit: (String) -> Unit,
) {
    val sheet = Sheet(this, bottom = false).title(title)
    if (message != null) sheet.message(message)
    val error = text(null, 12f, Palette.DANGER).apply { visibility = View.GONE }
    val input = EditText(this).apply {
        setText(initial)
        setSelection(text.length)
        if (mono) typeface = Fonts.mono(context)
        textSize = 15f
        setTextColor(Palette.TEXT)
        setHintTextColor(Palette.TEXT_3)
        this.hint = hint
        highlightColor = Palette.accentTint(Palette.OVERLAY)
        textCursorDrawable = rounded(Palette.ACCENT_FG, 0f).apply { setSize(dp(2), 0) }
        background = rounded(Palette.FILL, 12f, Palette.ACCENT_FG, strokeDp = 2f)
        setPadding(dp(12), 0, dp(12), 0)
        isSingleLine = true
        // setSingleLine 会把最小高度改回一行，所以放在它后面
        minHeight = dp(44)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            (if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else if (mono) InputType.TYPE_TEXT_VARIATION_URI else 0)
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        contentDescription = title
        tag = "input:$title"
    }
    val submit = {
        val v = input.text.toString()
        val problem = validate(v)
        if (problem != null) {
            error.text = problem
            error.visibility = View.VISIBLE
        } else {
            sheet.dismiss()
            onSubmit(v)
        }
    }
    input.onDone { submit() }
    sheet.content.addView(input, lp(top = dp(16)))
    sheet.content.addView(error, lp(top = dp(6)))
    val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
    buttons.addView(button(getString(R.string.common_cancel), BtnStyle.TONAL) { sheet.dismiss() }, lp(0, WRAP, 1f))
    buttons.addView(button(action, BtnStyle.PRIMARY) { submit() }, lp(0, WRAP, 1f, start = dp(8)))
    sheet.content.addView(buttons, lp(top = dp(20)))
    sheet.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    input.requestFocus()
    sheet.show()
}

/**
 * 单行输入框的「完成」：软键盘的完成键（IME_ACTION_DONE），以及实体 / 蓝牙键盘的回车。
 * 软键盘的完成键 ev 是 null；实体键盘的回车 TextView 会带着按键事件回调两次（按下、抬起各一次，
 * 单行框的 imeOptions 是 DONE 时 id 也是 IME_ACTION_DONE），只在按下时执行，两次都吃掉。
 */
internal fun android.widget.TextView.onDone(action: () -> Unit) {
    setOnEditorActionListener { _, id, ev ->
        val isEnter = ev != null && (ev.keyCode == KeyEvent.KEYCODE_ENTER || ev.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
        when {
            ev == null -> if (id == EditorInfo.IME_ACTION_DONE) { action(); true } else false
            isEnter || id == EditorInfo.IME_ACTION_DONE || id == EditorInfo.IME_NULL -> {
                if (ev.action == KeyEvent.ACTION_DOWN) action()
                true
            }
            else -> false
        }
    }
}
