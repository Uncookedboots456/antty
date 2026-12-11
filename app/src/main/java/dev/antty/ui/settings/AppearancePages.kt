package dev.antty.ui.settings

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.fonts.Font
import android.net.Uri
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import dev.antty.settings.Settings
import dev.antty.settings.SettingsStore
import dev.antty.sandbox.ProotCommand
import dev.antty.ui.Fonts
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.Theme
import dev.antty.ui.Themes
import dev.antty.ui.dp
import dev.antty.ui.rounded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

/*
 * 外观（画布 04，2026-12-08 打磨稿 04a / 04b）：拆成「主题与配色」和「字体」两页。
 * 两页顶部都有终端实时预览，用当前主题、16 色、字体和字号画。
 * 强调色可以自定义（HSV 取色 + HEX + 最近 8 个，控件见 ColorPicker.kt）或跟随主题；颜色深度管 COLORTERM。
 */

// ---------- 预览 ----------

/** 终端预览：提示符、带颜色的 ls、报错和光标。返回文字视图，字号滑条拖动时直接改它。 */
internal fun SettingsActivity.terminalPreview(body: LinearLayout): TextView {
    val s = store.settings.value
    val ansi = Palette.ANSI
    val sb = SpannableStringBuilder()
    fun put(t: String, color: Int = Palette.TERMINAL_FG, bold: Boolean = false, bg: Int? = null) {
        val start = sb.length
        sb.append(t)
        sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (bold) sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (bg != null) sb.setSpan(BackgroundColorSpan(bg), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    put("~/proj", ansi[4]); put(" main", ansi[5]); put(" ●", ansi[2]); put(" $ ls\n")
    put("README.md  "); put("src/", ansi[12], bold = true); put("  "); put("build/", ansi[12], bold = true); put("  "); put("run.sh\n", ansi[10])
    put("~/proj", ansi[4]); put(" $ make test\n")
    put("error:", ansi[1], bold = true); put(" 1 个测试失败  "); put("warning:", ansi[3]); put(" 2\n")
    put("~/proj", ansi[4]); put(" $ ")
    when (s.terminal.cursorStyle) {
        // 自动：shell 提示符没设过形状时是块
        Settings.CursorStyle.AUTO,
        Settings.CursorStyle.BLOCK -> put(" ", bg = Palette.CURSOR)
        Settings.CursorStyle.SOFT -> put(" ", bg = Themes.blend(Palette.TERMINAL_BG, Palette.CURSOR, 0.3f))
        Settings.CursorStyle.BAR -> put("▏", Palette.CURSOR)
        Settings.CursorStyle.UNDERLINE -> put("_", Palette.CURSOR)
    }
    val view = TextView(this).apply {
        text = sb
        typeface = Fonts.terminal(context, store, s.terminal.font)
        // 和终端一样按 dp 算字号，不跟系统字体缩放走
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, s.terminal.fontSize.toFloat())
        setLineSpacing(0f, 1.25f)
        setTextColor(Palette.TERMINAL_FG)
        background = rounded(Palette.TERMINAL_BG, 10f)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        contentDescription = "终端预览"
    }
    body.addView(view, lp(top = dp(12)))
    return view
}

// ---------- 主题与配色 ----------

internal fun SettingsActivity.buildAppearance(body: LinearLayout) {
    val s = store.settings.value
    terminalPreview(body)

    group(body).let { g ->
        (g.layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        addRow(g, row("字体", icon = Icon.Kind.FONT, value = fontLabel(s)) { push(Screen.FONT) })
    }

    // 主题：按深色、浅色两组排（参考 Tern）
    for ((label, dark) in listOf("深色" to true, "浅色" to false)) {
        section(body, "主题 · $label")
        group(body).let { g ->
            Themes.ALL.filter { it.dark == dark }.forEach { t -> addRow(g, themeRow(t, t.id == s.appearance.theme)) }
        }
    }
    // 设计稿里主题列表最后一项
    group(body).let { g ->
        (g.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        addRow(g, row("导入配色方案", "iTerm2 / Alacritty 等配色文件", todo = true))
    }

    section(body, "强调色")
    val custom = s.appearance.accent == Settings.Accent.CUSTOM
    val customColor = Settings.parseHexColor(s.appearance.accentColor) ?: Settings.parseHexColor(Settings.DEFAULT_ACCENT_COLOR)!!
    val themeColor = Palette.current.accent
    optionCards(body, "强调色", listOf(
        OptCard("自定义", hexUpper(customColor), custom, { MiniPreview(it, MiniPreview.Look.Accent(customColor)) }) {
            setAccent(Settings.Accent.CUSTOM)
        },
        OptCard("跟随主题", Palette.current.name, !custom, { MiniPreview(it, MiniPreview.Look.Accent(themeColor)) }) {
            setAccent(Settings.Accent.THEME)
        },
    ), top = 0, showLabel = false)
    if (custom) accentPicker(body, s)
    note(body, "全应用只有一个强调色：主按钮、选中态、焦点、运行中、键盘功能键和按键预览。光标用主题自己的光标色。" +
        if (custom) "" else "现在用「${Palette.current.name}」自带的强调色。")

    section(body, "终端 16 色")
    colorCard(body, s)

    section(body, "颜色深度")
    group(body).let { g ->
        addRow(g, toggleRow("24 位真彩色", "设 COLORTERM=truecolor，程序可直接用任意 RGB 颜色", s.terminal.trueColor) { on ->
            updateSettings { it.copy(terminal = it.terminal.copy(trueColor = on)) }
        })
        addRow(g, colorDepthBands())
    }
    note(body, "只对新开的会话生效，已经开着的会话不变。")

    section(body, "背景")
    fun bg(label: String, caption: String, kind: MiniPreview.Bg, todo: Boolean) =
        OptCard(label, caption, !todo, { MiniPreview(it, MiniPreview.Look.Background(kind)) }, todo)
    optionCards(body, "背景", listOf(
        bg("纯色", "主题底色", MiniPreview.Bg.SOLID, todo = false),
        bg("图片", "还没做", MiniPreview.Bg.IMAGE, todo = true),
        bg("透明", "还没做", MiniPreview.Bg.TRANSPARENT, todo = true),
    ), top = 0, showLabel = false)
    group(body).let { g ->
        (g.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        addRow(g, row("不透明度", value = "100%", todo = true))
    }

    section(body, "光标")
    val cursor = s.terminal.cursorStyle
    fun shape(label: String, caption: String, v: Settings.CursorStyle) =
        OptCard(label, caption, cursor == v, CursorPreview.Look.Shape(v)) { setCursor(v) }
    optionCards(body, "光标样式", listOf(
        shape("自动", "跟程序", Settings.CursorStyle.AUTO),
        shape("块", "实心", Settings.CursorStyle.BLOCK),
        shape("柔和", "半透明", Settings.CursorStyle.SOFT),
        shape("竖线", "细线", Settings.CursorStyle.BAR),
        shape("下划线", "底线", Settings.CursorStyle.UNDERLINE),
    ), top = 0)
    note(body, when (cursor) {
        Settings.CursorStyle.AUTO -> "由终端程序决定形状：没设过时是块，Vim 插入模式等会换成竖线。"
        Settings.CursorStyle.SOFT -> "半透明的块，加一圈细边，块里的字照常看得见。"
        else -> "固定形状，不管程序怎么要求。"
    })
    group(body).let { g ->
        (g.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        addRow(g, toggleRow("光标闪烁", "平滑渐隐，打字时常亮", s.terminal.cursorBlink) { on ->
            updateSettings { it.copy(terminal = it.terminal.copy(cursorBlink = on)) }
        })
    }
    if (s.terminal.cursorBlink) {
        // 往右越快：滑条值 0..26 对应周期 3.0..0.4 秒，步长 0.1 秒
        val period = s.terminal.cursorBlinkPeriodMs
        val preview = CursorPreview(this, CursorPreview.Look.Blink(cursor, period.toLong()))
        fun toPeriod(p: Int) = Settings.BLINK_PERIOD_MAX - p * 100
        slider(body, "闪烁速度", BLINK_SAVE, (Settings.BLINK_PERIOD_MAX - period) / 100,
            max = (Settings.BLINK_PERIOD_MAX - Settings.BLINK_PERIOD_MIN) / 100,
            unit = "秒一次", leading = preview,
            show = { "%.1f 秒".format(java.util.Locale.ROOT, toPeriod(it) / 1000f) },
            live = { preview.blinkPeriodMs = toPeriod(it).toLong() },
        ) { p -> updateSettings { it.copy(terminal = it.terminal.copy(cursorBlinkPeriodMs = toPeriod(p))) } }
    }
    val animated = s.terminal.cursorAnimation
    group(body).let { g ->
        (g.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        addRow(g, toggleRow("移动动画", "平滑滑到新位置，关掉则直接跳", animated) { on ->
            updateSettings { it.copy(terminal = it.terminal.copy(cursorAnimation = on)) }
        })
        // 拖尾依赖移动动画：动画关着时不可用（读屏读成「不可用」）
        addRow(g, toggleRow("拖尾", if (animated) "前导角快、拖尾角慢，光标被拉长" else "要先打开移动动画",
            s.terminal.cursorTrail && animated) { on ->
            updateSettings { it.copy(terminal = it.terminal.copy(cursorTrail = on)) }
        }.apply {
            if (!animated) {
                isEnabled = false
                alpha = 0.5f
                isFocusable = false
                contentDescription = "拖尾，不可用，要先打开移动动画"
            }
        })
    }
    if (animated && s.terminal.cursorTrail) {
        percentSlider(body, "拖尾长度", TRAIL_LENGTH_SAVE, s.terminal.cursorTrailLength, { "$it%" }) { p ->
            updateSettings { it.copy(terminal = it.terminal.copy(cursorTrailLength = p)) }
        }
    }
    group(body).let { g ->
        (g.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        val c = currentColor("cursor")
        val swatch = View(this).apply {
            background = rounded(c, 6f, Palette.OUTLINE, strokeDp = 1f)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val changed = "cursor" in s.appearance.colors
        addRow(g, row("光标颜色", subtitle = if (changed) "改过的颜色" else "主题默认", value = Settings.formatHexColor(c),
            valueMono = true, trailing = swatch, minHeightDp = 48, key = "row:光标颜色") { editColor("cursor") }.apply {
            (getChildAt(childCount - 1).layoutParams as LinearLayout.LayoutParams).apply { width = dp(28); height = dp(28) }
            contentDescription = "光标颜色 ${Settings.formatHexColor(c)}，" + (if (changed) "改过" else "主题默认") + "，点按修改"
        })
    }
    val effect = s.terminal.cursorEffect
    section(body, "光标特效")
    fun fx(label: String, caption: String, v: Settings.CursorEffect) =
        OptCard(label, caption, effect == v, CursorPreview.Look.Effect(cursor, v)) { setCursorEffect(v) }
    optionCards(body, "光标特效", listOf(
        fx("无", "光标本色", Settings.CursorEffect.NONE),
        fx("彩虹", "色相轮转", Settings.CursorEffect.RAINBOW),
        fx("脉冲", "亮度呼吸", Settings.CursorEffect.PULSE),
    ), top = 0, showLabel = false)
    // 光晕和特效分开调，默认关（0）
    percentSlider(body, "光晕", GLOW_SAVE, s.terminal.cursorGlow, { if (it == 0) "关" else "$it%" }) { p ->
        updateSettings { it.copy(terminal = it.terminal.copy(cursorGlow = p)) }
    }
    note(body, "光标外一圈柔和的光晕，移动时更亮。0 是关。")
    note(body, "拖尾、移动动画和特效只在新引擎上有效；经典引擎只跟形状、闪烁和颜色。")
}

private const val TRAIL_LENGTH_SAVE = "cursorTrailLength"
private const val GLOW_SAVE = "cursorGlow"
private const val BLINK_SAVE = "cursorBlinkPeriodMs"


private fun SettingsActivity.setCursorEffect(v: Settings.CursorEffect) =
    updateSettings { it.copy(terminal = it.terminal.copy(cursorEffect = v)) }

/** 0–100% 的滑条（拖尾长度、光晕）。 */
private fun SettingsActivity.percentSlider(
    body: LinearLayout,
    label: String,
    saveKey: String,
    current: Int,
    show: (Int) -> String,
    save: (Int) -> Unit,
) = slider(body, label, saveKey, current, max = 100, unit = "百分比", show = show, save = save)

/**
 * 0..[max] 的滑条，写法照字号滑条：拖动时松手才存，方向键 / 读屏一格一格调时停 400ms 再存。
 * [saveKey] 是防抖用的键，[show] 把数值变成显示的文字，[live] 拖动中每一格都调（更新预览），[save] 写设置；
 * [leading] 放在标题左边（比如闪烁预览）。
 */
private fun SettingsActivity.slider(
    body: LinearLayout,
    label: String,
    saveKey: String,
    current: Int,
    max: Int,
    unit: String,
    show: (Int) -> String,
    leading: View? = null,
    live: (Int) -> Unit = {},
    save: (Int) -> Unit,
) {
    val value = text(show(current), 14f, Palette.TEXT, mono = true).apply { gravity = Gravity.END }
    var tracking = false
    val tint = android.content.res.ColorStateList.valueOf(Palette.ACCENT_FG)
    val bar = SeekBar(this).apply {
        tag = "seek:$label"
        min = 0
        this.max = max
        progress = current.coerceIn(0, max)
        progressTintList = tint
        thumbTintList = tint
        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Palette.BAR_BORDER)
        contentDescription = "$label，$unit"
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
    // 拖动中或有焦点时挡住整页重建；和取色器等已经登记的挡板合在一起
    val previous = holdRender
    holdRender = { previous?.invoke() == true || tracking || bar.isFocused || bar.isAccessibilityFocused }
    body.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(Palette.BAR, 12f, Palette.BAR_BORDER)
        setPadding(dp(14), 0, dp(14), 0)
        if (leading != null) addView(leading, lp(dp(44), dp(30), end = dp(10)))
        addView(text(label, 14f, Palette.TEXT))
        addView(bar, lp(0, dp(44), 1f, start = dp(8), end = dp(8)))
        addView(value.apply { maxLines = 1 }, lp(dp(56), WRAP))
    }, lp(top = dp(8)))
}

private fun SettingsActivity.setAccent(a: Settings.Accent) =
    updateSettings { it.copy(appearance = it.appearance.copy(accent = a)) }

// ---------- 强调色 · 自定义（打磨稿 04a，便签：RGB 选择图或直接输入 16 进制，保留最近 8 个） ----------

/**
 * 上一次取色器里的 HSV 和它对应的颜色。写设置后整页按新强调色重建，颜色没变就沿用这份 HSV：
 * 灰色、黑色换算回 HSV 会丢掉色相（和饱和度），不沿用的话滑块会跳回红色 / 左边。
 */
private var pickerMemory: Pair<Int, FloatArray>? = null

/**
 * 上一次拖动 / 方向键写进去的颜色和时间。连着微调的几次在「最近使用」里只占一格
 * （每次松手都往前插的话，调几下就把别的颜色挤掉了）；点历史色、HEX 保存不合并。
 */
private var lastDragCommit: Pair<String, Long>? = null

private const val ACCENT_SAVE = "accent"
private const val DRAG_MERGE_MS = 60_000L

private fun hexUpper(c: Int) = Settings.formatHexColor(c).uppercase()

/**
 * 写强调色：accent = 自定义、accentColor、最近使用（[Settings.pushAccentHistory]）。
 * 强调色一变 Palette.version 就变，设置页整页重建（所以拖动中只更新预览，松手才写）。
 * [drag] 是拖动 / 方向键 / 读屏调出来的颜色，[hsv] 是取色器里对应的 HSV（点历史色、HEX 时为空或照算）。
 */
private fun SettingsActivity.commitAccent(c: Int, hsv: FloatArray?, drag: Boolean) {
    cancelDebounced(ACCENT_SAVE)
    pickerMemory = hsv?.let { c to it.copyOf() }
    val hex = Settings.formatHexColor(c)
    val now = android.os.SystemClock.elapsedRealtime()
    val prev = lastDragCommit?.takeIf { drag && now - it.second < DRAG_MERGE_MS }?.first
    lastDragCommit = if (drag) hex to now else null
    updateSettings { cur ->
        var history = cur.appearance.accentHistory
        // 上一次微调的结果还在最前面：换掉它，不再往前插一个
        if (prev != null && prev != hex && history.firstOrNull() == prev) history = history.drop(1)
        cur.copy(appearance = cur.appearance.copy(
            accent = Settings.Accent.CUSTOM,
            accentColor = hex,
            accentHistory = Settings.pushAccentHistory(history, hex),
        ))
    }
}

/**
 * 取色卡片：饱和度 / 亮度方块、色相条、色块 + HEX 输入 + RGB 数值、最近使用 8 个。
 * 拖动时只改卡片里的预览，松手 / HEX 保存 / 点历史色才写设置；方向键、读屏一步一步调时停 600ms 再写。
 * 拖动中、或者方块 / 色相条 / HEX 框有焦点（读屏焦点）时挡住整页重建，免得控件被换掉。
 */
private fun SettingsActivity.accentPicker(body: LinearLayout, s: Settings) {
    val saved = Settings.parseHexColor(s.appearance.accentColor) ?: Themes.MIKU
    val hsv = Hsv(pickerMemory?.takeIf { it.first == saved }?.second?.copyOf() ?: FloatArray(3).also { Color.colorToHSV(saved, it) })
    var live = saved
    var tracking = false
    var settingText = false

    val card = column().apply {
        background = rounded(Palette.BAR, 12f, Palette.BAR_BORDER)
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }
    // 浅色主题上白色、浅色的色块会和面板混在一起，加一圈细边
    val edge: Int? = if (Palette.DARK) null else Palette.OUTLINE
    val swatch = View(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    val rgb = text(null, 12f, Palette.TEXT_DIM, mono = true).apply {
        maxLines = 1
        gravity = Gravity.END
        // 按最宽的「255 255 255」占位，拖动时数字变长变短不带着 HEX 框抖
        minWidth = kotlin.math.ceil(paint.measureText("255 255 255")).toInt()
    }
    val error = text(null, 12f, Palette.DANGER).apply { visibility = View.GONE }
    val input = EditText(this)
    lateinit var sv: SvSquare
    lateinit var hue: HueBar

    fun show(c: Int, fromHex: Boolean) {
        live = c
        swatch.background = rounded(c, 10f, edge, strokeDp = 1f)
        rgb.text = "${Color.red(c)} ${Color.green(c)} ${Color.blue(c)}"
        rgb.contentDescription = "RGB ${Color.red(c)}、${Color.green(c)}、${Color.blue(c)}"
        if (!fromHex) {
            settingText = true
            input.setText(hexUpper(c))
            settingText = false
            error.visibility = View.GONE
        }
    }

    val listener = object : ColorPickerListener {
        override fun onLive() { show(hsv.color(), false); sv.invalidate(); hue.invalidate() }
        override fun onCommit() { show(hsv.color(), false); commitAccent(live, hsv.values, drag = true) }
        override fun onStep() {
            show(hsv.color(), false); sv.invalidate(); hue.invalidate()
            debounce(ACCENT_SAVE, 600) { commitAccent(live, hsv.values, drag = true) }
        }
        override fun onTracking(tracking: Boolean) = setTracking(tracking)
        private fun setTracking(t: Boolean) { tracking = t; if (!t) releaseRender() }
    }
    sv = SvSquare(this, hsv, listener)
    hue = HueBar(this, hsv, listener)

    // 方块和色相条的画布四周多留了一圈给滑块，用负外边距抵掉，看得见的部分和卡片内容对齐
    val svInset = dp(SvSquare.INSET_DP)
    card.addView(sv, lp(height = dp(150) + 2 * svInset, top = -svInset, bottom = -svInset, start = -svInset, end = -svInset))
    val hueInset = (dp(HueBar.HEIGHT_DP) - dp(14)) / 2
    val thumbInset = dp(11)
    card.addView(hue, lp(height = dp(HueBar.HEIGHT_DP), top = dp(12) - hueInset, bottom = -hueInset, start = -thumbInset, end = -thumbInset))

    // 色块 + HEX 输入 + RGB
    val hexLabel = text("HEX", 12f, Palette.TEXT_DIM)
    input.apply {
        id = View.generateViewId()
        tag = "picker:hex"
        typeface = Fonts.mono(context)
        textSize = 14f
        setTextColor(Palette.TEXT)
        setHintTextColor(Palette.TEXT_DIM)
        hint = "#39C5BB"
        highlightColor = Palette.ACCENT_SOFT
        textCursorDrawable = rounded(Palette.ACCENT_FG, 0f).apply { setSize(dp(2), 0) }
        background = null
        setPadding(0, 0, 0, 0)
        isSingleLine = true
        filters = arrayOf(InputFilter.LengthFilter(7))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
    }
    hexLabel.labelFor = input.id
    show(saved, false)

    fun currentAccent(): Int? = Settings.parseHexColor(store.settings.value.appearance.accentColor)
    fun hideIme() = getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)

    input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(t: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(t: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(e: Editable?) {
            if (settingText) return
            error.visibility = View.GONE
            // 打对了就预览（方块、色相条、色块跟着变），保存才写设置
            val c = Settings.parseHexColor(e?.toString().orEmpty()) ?: return
            Color.colorToHSV(c, hsv.values)
            show(c, true)
            sv.refresh(); hue.refresh()
        }
    })
    input.setOnEditorActionListener { _, id, _ ->
        if (id != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
        val c = Settings.parseHexColor(input.text.toString())
        if (c == null) {
            error.text = "要写成 #RRGGBB，比如 #39C5BB"
            error.visibility = View.VISIBLE
        } else {
            hideIme()
            input.clearFocus()
            if (c != currentAccent()) commitAccent(c, hsv.values, drag = false)
        }
        true
    }
    input.setOnFocusChangeListener { _, has ->
        if (has) return@setOnFocusChangeListener
        hideIme()
        // 没按「完成」就离开：打对了照样保存，没打对就退回现在的颜色
        val c = Settings.parseHexColor(input.text.toString())
        if (c != null) {
            if (c != currentAccent()) commitAccent(c, hsv.values, drag = false)
        } else {
            val cur = currentAccent() ?: saved
            Color.colorToHSV(cur, hsv.values)
            show(cur, false)
            sv.refresh(); hue.refresh()
        }
        releaseRender()
    }

    card.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(swatch, lp(dp(44), dp(44)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Palette.SCREEN, 10f, Palette.ACCENT_FG)
            setPadding(dp(12), 0, dp(12), 0)
            addView(hexLabel)
            addView(input, lp(0, WRAP, 1f, start = dp(6)))
            // 点框里任何地方都进输入
            setOnClickListener { input.requestFocus() }
        }, lp(0, dp(44), 1f, start = dp(10)))
        addView(rgb, lp(WRAP, WRAP, start = dp(10)))
    }, lp(top = dp(12)))
    card.addView(error, lp(top = dp(6)))

    // 最近使用：32dp 圆点，当前色加一圈文字色。整格 44dp 高好点；左右各伸出 4dp，圆点大致贴着两边（设计稿 space-between）
    val history = s.appearance.accentHistory.mapNotNull { h -> Settings.parseHexColor(h) }
    if (history.isNotEmpty()) {
        card.addView(text("最近使用（保留 ${Settings.ACCENT_HISTORY_MAX} 个）", 12f, Palette.TEXT_DIM), lp(top = dp(12)))
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        history.forEach { c ->
            val current = c == saved
            line.addView(FrameLayout(this).apply {
                tag = "accent:" + Settings.formatHexColor(c)
                addView(View(context).apply {
                    background = if (current) rounded(c, 16f, Palette.TEXT, strokeDp = 3f) else rounded(c, 16f, edge, strokeDp = 1f)
                }, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
                background = pressable(null, 22f)
                isSelected = current
                contentDescription = "最近使用 ${hexUpper(c)}" + if (current) "，当前" else ""
                setOnClickListener { if (!current) commitAccent(c, null, drag = false) }
            }, lp(0, dp(44), 1f))
        }
        repeat(Settings.ACCENT_HISTORY_MAX - history.size) { line.addView(View(this), lp(0, dp(44), 1f)) }
        card.addView(line, lp(top = dp(2), start = -dp(4), end = -dp(4)))
    }
    body.addView(card, lp(top = dp(8)))

    // 方向键 / 读屏离开方块、色相条时：先把还在等的保存做掉，再补上被挡住的重画
    for (v in listOf<View>(sv, hue)) {
        v.setOnFocusChangeListener { _, has -> if (!has) { flushDebounced(ACCENT_SAVE); releaseRender() } }
        v.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun sendAccessibilityEvent(host: View, eventType: Int) {
                super.sendAccessibilityEvent(host, eventType)
                if (eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED) {
                    host.post { flushDebounced(ACCENT_SAVE); releaseRender() }
                }
            }
        }
    }
    holdRender = {
        tracking || input.isFocused || sv.isFocused || hue.isFocused || sv.isAccessibilityFocused || hue.isAccessibilityFocused
    }
}

/** 颜色深度的参照色带：彩虹和灰阶两条（App 自己画的，用来和终端里的真彩色测试对比）。 */
private fun SettingsActivity.colorDepthBands(): View = column().apply {
    setPadding(dp(14), dp(10), dp(14), dp(12))
    fun band(colors: IntArray) = View(context).apply {
        background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply { cornerRadius = dp(4).toFloat() }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    addView(band(intArrayOf(0xFFFF0000.toInt(), 0xFFFFFF00.toInt(), 0xFF00FF00.toInt(), 0xFF00FFFF.toInt(),
        0xFF0000FF.toInt(), 0xFFFF00FF.toInt(), 0xFFFF0000.toInt())), lp(height = dp(14)))
    addView(band(intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())), lp(height = dp(14), top = dp(6)))
    // 这两条是 App 画的，不经过终端，本身说明不了终端支不支持真彩色：要和终端里的测试对比
    addView(text("上面两条是参照。在终端里跑一个真彩色测试（比如 24-bit-color.sh），" +
        "和这里一样平滑 = 真彩色生效；出现台阶 = 被降到了 256 色。", 12f, Palette.TEXT_DIM).apply {
        setLineSpacing(0f, 1.3f)
    }, lp(top = dp(6)))
}

private fun SettingsActivity.setCursor(c: Settings.CursorStyle) =
    updateSettings { it.copy(terminal = it.terminal.copy(cursorStyle = c)) }

/** 主题一行：单选圈、名字、一小条色板。 */
private fun SettingsActivity.themeRow(t: Theme, selected: Boolean): View {
    val strip = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(t.terminalBg, 6f, t.outline, strokeDp = 1f)
        setPadding(dp(5), dp(5), dp(5), dp(5))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        listOf(t.terminalFg, t.ansi[1], t.ansi[2], t.ansi[3], t.ansi[4], t.ansi[5], t.ansi[6]).forEachIndexed { i, c ->
            addView(View(context).apply { background = rounded(c, 2f) }, lp(dp(9), dp(14), start = if (i > 0) dp(3) else 0))
        }
    }
    return row(t.name, subtitle = if (t == Themes.NIGHT) "默认" else null, trailing = strip, selected = selected) {
        if (!selected) updateSettings { it.copy(appearance = it.appearance.copy(theme = t.id)) }
    }.apply {
        addView(radio(selected), 0, lp(dp(18), dp(18), end = dp(12)))
        contentDescription = t.name + if (selected) "，当前主题" else ""
    }
}

private val ANSI_NAMES = listOf("黑", "红", "绿", "黄", "蓝", "品红", "青", "白")

private fun colorName(key: String): String = when (key) {
    "background" -> "背景"
    "foreground" -> "文字"
    "cursor" -> "光标"
    else -> key.removePrefix("color").toInt().let { i -> (if (i >= 8) "亮" else "") + ANSI_NAMES[i % 8] }
}

/** 主题给的默认值（不算用户覆盖）。光标默认用强调色（前景用的那个，和 Palette.CURSOR 一致）。 */
private fun defaultColor(key: String): Int = when (key) {
    "background" -> Palette.current.terminalBg
    "foreground" -> Palette.current.terminalFg
    "cursor" -> Palette.ACCENT_FG
    else -> Palette.current.ansi[key.removePrefix("color").toInt()]
}

/** 现在实际用的颜色（主题 + 覆盖）。 */
private fun currentColor(key: String): Int = when (key) {
    "background" -> Palette.TERMINAL_BG
    "foreground" -> Palette.TERMINAL_FG
    "cursor" -> Palette.CURSOR
    else -> Palette.ANSI[key.removePrefix("color").toInt()]
}

/** 在终端底色和终端字色里挑一个和 [c] 对比更强的，写色块上的编号。 */
private fun labelOn(c: Int): Int {
    fun contrast(a: Int, b: Int): Double {
        val la = Themes.luminance(a); val lb = Themes.luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }
    val dark = Palette.current.terminalBg
    val light = Palette.current.terminalFg
    return if (contrast(c, dark) >= contrast(c, light)) dark else light
}

/**
 * 16 色色板 + 背景 / 文字 / 光标，点色块改十六进制。
 * 色板每行 4 块（4×4：0–3、4–7、8–11、12–15），手机上每块也有 44dp 以上宽，好点。
 */
private fun SettingsActivity.colorCard(body: LinearLayout, s: Settings) {
    val overrides = s.appearance.colors
    val card = column().apply {
        background = rounded(Palette.BAR, 12f, Palette.BAR_BORDER)
        setPadding(dp(10), dp(10), dp(10), dp(10))
    }
    for (r in 0..3) {
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (col in 0..3) {
            val i = r * 4 + col
            val key = "color$i"
            val c = currentColor(key)
            val changed = key in overrides
            line.addView(text(if (changed) "$i•" else "$i", 10f, labelOn(c), mono = true, bold = changed).apply {
                tag = "color:$key"
                gravity = Gravity.CENTER
                background = pressable(rounded(c, 6f, Palette.OUTLINE, strokeDp = 1f), 6f)
                contentDescription = "$key ${colorName(key)} ${Settings.formatHexColor(c)}" + if (changed) "，改过" else ""
                setOnClickListener { editColor(key) }
            }, lp(0, dp(44), 1f, start = if (col > 0) dp(4) else 0))
        }
        card.addView(line, lp(top = if (r > 0) dp(4) else 0))
    }
    val extra = column()
    for (key in listOf("background", "foreground", "cursor")) {
        val c = currentColor(key)
        val swatch = View(this).apply {
            background = rounded(c, 6f, Palette.OUTLINE, strokeDp = 1f)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val changed = key in overrides
        extra.addView(row(colorName(key), subtitle = key + if (changed) " · 改过" else "", value = Settings.formatHexColor(c), valueMono = true,
            trailing = swatch, minHeightDp = 48, key = "color:$key") { editColor(key) }.apply {
            setPadding(dp(4), dp(2), dp(4), dp(2))
            (getChildAt(childCount - 1).layoutParams as LinearLayout.LayoutParams).apply { width = dp(28); height = dp(28) }
        }, lp())
    }
    card.addView(extra, lp(top = dp(8)))
    card.addView(text("带 • 的是改过的颜色。改过的颜色对所有主题都生效。", 12f, Palette.TEXT_DIM), lp(top = dp(6), start = dp(4)))
    if (overrides.isNotEmpty()) {
        card.addView(button("全部恢复默认", BtnStyle.OUTLINE) {
            confirm("全部恢复默认？", "清除 ${overrides.size} 项颜色覆盖，回到「${Palette.current.name}」原来的配色。", "恢复默认") {
                updateSettings { it.copy(appearance = it.appearance.copy(colors = emptyMap())) }
            }
        }, lp(top = dp(10)))
    }
    card.addView(button(configButtonLabel(), BtnStyle.OUTLINE) { openConfig() }, lp(top = dp(8)))
    body.addView(card, lp())
}

private fun SettingsActivity.configButtonLabel(): CharSequence {
    val sb = SpannableStringBuilder("打开配置文件  ")
    val start = sb.length
    // 环境里的 HOME 就是 /root，显示成 ~ 短一些，按钮里放得下
    sb.append("~" + SettingsStore.ENV_CONFIG_PATH.removePrefix(ProotCommand.HOME))
    sb.setSpan(ForegroundColorSpan(Palette.TEXT_DIM), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    sb.setSpan(android.text.style.TypefaceSpan(Fonts.mono(this)), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    return sb
}

private fun SettingsActivity.editColor(key: String) {
    val overridden = key in store.settings.value.appearance.colors
    hexInput("${colorName(key)} · $key", currentColor(key), defaultColor(key), overridden,
        onSave = { c ->
            updateSettings { it.copy(appearance = it.appearance.copy(colors = it.appearance.colors + (key to Settings.formatHexColor(c)))) }
        },
        onReset = {
            updateSettings { it.copy(appearance = it.appearance.copy(colors = it.appearance.colors - key)) }
        },
    )
}

// ---------- 字体 ----------

internal fun SettingsActivity.buildFont(body: LinearLayout) {
    val s = store.settings.value
    val preview = terminalPreview(body)
    val current = s.terminal.font

    section(body, "字体")
    group(body).let { g ->
        val builtin = current == Settings.FONT_BUILTIN || store.fontFile(current) == null
        addRow(g, fontRow("JetBrains Mono", "内置 · OFL-1.1", builtin, null) { selectFont(Settings.FONT_BUILTIN) })
        store.importedFonts().forEach { name ->
            addRow(g, fontRow(name.substringBeforeLast('.'), "导入的字体 · $name", name == current, name) { selectFont(name) })
        }
    }
    if (current != Settings.FONT_BUILTIN && store.fontFile(current) == null) {
        note(body, "找不到配置文件里写的字体「$current」，终端用的是内置字体。")
    }
    body.addView(button("+ 导入字体 (.ttf / .otf / .zip)", BtnStyle.DASHED) { pickFont() }, lp(top = dp(10)))
    note(body, "等宽字体效果最好；用 Nerd Font 可以显示提示符里的图标。")

    section(body, "字号")
    val value = text("${s.terminal.fontSize}", 14f, Palette.TEXT, mono = true).apply { gravity = Gravity.END }
    var tracking = false
    val bar = SeekBar(this).apply {
        tag = "seek:字号"
        min = Settings.FONT_SIZE_MIN
        max = Settings.FONT_SIZE_MAX
        progress = s.terminal.fontSize
        // 进度条和滑块是细线 / 小圆点，当前景用：浅色主题下用加深过的强调色
        progressTintList = android.content.res.ColorStateList.valueOf(Palette.ACCENT_FG)
        thumbTintList = android.content.res.ColorStateList.valueOf(Palette.ACCENT_FG)
        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Palette.BAR_BORDER)
        contentDescription = "字号"
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                value.text = "$p"
                preview.setTextSize(TypedValue.COMPLEX_UNIT_DIP, p.toFloat())
                // 读屏、方向键一格一格调，没有拖动过程：先只改预览和数字，停 400ms 再保存；
                // 拖动时松手再保存。都是免得一路写文件、一路重建页面
                if (fromUser && !tracking) debounce(FONT_SIZE_SAVE, 400) { saveFontSize(p) }
            }
            override fun onStartTrackingTouch(sb: SeekBar) { tracking = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                tracking = false
                cancelDebounced(FONT_SIZE_SAVE)
                saveFontSize(sb.progress)
                releaseRender()
            }
        })
        // 失去焦点 / 读屏焦点时：先把还在等的保存做掉，再补上被挡住的重画
        setOnFocusChangeListener { _, has -> if (!has) { flushDebounced(FONT_SIZE_SAVE); releaseRender() } }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun sendAccessibilityEvent(host: View, eventType: Int) {
                super.sendAccessibilityEvent(host, eventType)
                if (eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED) {
                    host.post { flushDebounced(FONT_SIZE_SAVE); releaseRender() }
                }
            }
        }
    }
    // 拖动中、或者滑条有焦点 / 读屏焦点时不重建这一页（会把滑条换掉，拖动中断、焦点丢掉）。
    // 预览和数字由滑条自己更新；别的状态变了，等松手 / 焦点离开再补画
    holdRender = { tracking || bar.isFocused || bar.isAccessibilityFocused }
    body.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(Palette.BAR, 12f, Palette.BAR_BORDER)
        setPadding(dp(14), 0, dp(14), 0)
        addView(text("字号", 14f, Palette.TEXT))
        addView(bar, lp(0, dp(44), 1f, start = dp(8), end = dp(8)))
        addView(value, lp(dp(28), WRAP))
    }, lp())
    note(body, "在终端里双指缩放也能调字号。")
}

private const val FONT_SIZE_SAVE = "fontSize"

private fun SettingsActivity.saveFontSize(p: Int) =
    updateSettings { it.copy(terminal = it.terminal.copy(fontSize = p)) }

private fun SettingsActivity.selectFont(name: String) =
    updateSettings { it.copy(terminal = it.terminal.copy(font = name)) }

/** 字体一行：单选圈、名字、说明；导入的字体右边有删除按钮。 */
private fun SettingsActivity.fontRow(title: String, subtitle: String, selected: Boolean, file: String?, onClick: () -> Unit): View {
    val delete = file?.let { name ->
        ImageButton(this).apply {
            setImageDrawable(Icon(Icon.Kind.CLOSE, Palette.TEXT_DIM, dp(18)))
            scaleType = ImageView.ScaleType.CENTER
            background = pressable(null, 22f)
            contentDescription = "删除字体 $title"
            setOnClickListener { deleteFont(name, title) }
        }
    }
    return row(title, subtitle, trailing = delete, selected = selected) { if (!selected) onClick() }.apply {
        addView(radio(selected), 0, lp(dp(18), dp(18), end = dp(12)))
        delete?.let { (it.layoutParams as LinearLayout.LayoutParams).apply { width = dp(44); height = dp(44) } }
        contentDescription = "$title，$subtitle" + if (selected) "，当前字体" else ""
    }
}

private fun SettingsActivity.deleteFont(name: String, title: String) {
    confirm("删除字体「$title」？", "删掉 $name。" + if (store.settings.value.terminal.font == name) "它正在用，删掉后终端退回内置字体。" else "", "删除", danger = true) {
        if (store.settings.value.terminal.font == name) selectFont(Settings.FONT_BUILTIN)
        ui.launch {
            withContext(Dispatchers.IO) { store.fontFile(name)?.delete() }
            requestRender()
        }
    }
}

private fun SettingsActivity.pickFont() {
    // 字体文件的 MIME 类型各家不一致（font/ttf、application/x-font-ttf、application/octet-stream…），
    // 所以不按类型过滤，选完按扩展名和能不能加载来判断
    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
    runCatching {
        @Suppress("DEPRECATION")
        startActivityForResult(intent, pickFontRequest)
    }.onFailure { toast("没有可用的文件选择器") }
}

private class ImportError(message: String) : IOException(message)

private data class ZipFontEntry(
    val entryName: String,
    val fileName: String,
    val safeName: String,
    val folder: String?,
)

/** 导入字体：支持单文件 .ttf/.otf 与包含多个字体的 .zip 压缩包。IO 在后台线程。 */
internal fun SettingsActivity.importFont(uri: Uri) {
    ui.launch {
        val display = withContext(Dispatchers.IO) { resolveDisplayName(uri) }
        if (display.substringAfterLast('.', "").lowercase() == "zip") {
            importFontZip(uri)
            return@launch
        }
        val result = withContext(Dispatchers.IO) { runCatching { copyFont(uri, display) } }
        finishFontImport(result)
    }
}

private fun SettingsActivity.finishFontImport(result: Result<String>) {
    result.onSuccess { name ->
        selectFont(name)
        toast("已导入并使用 ${name.substringBeforeLast('.')}")
    }.onFailure {
        toast(if (it is ImportError) it.message.orEmpty() else "导入失败：${it.message ?: it.javaClass.simpleName}")
    }
    requestRender()
}

private fun SettingsActivity.importFontZip(uri: Uri) {
    ui.launch {
        val tmpZip = File(cacheDir, "font-import-${System.nanoTime()}.zip.tmp")
        val scan = withContext(Dispatchers.IO) {
            runCatching {
                val input = contentResolver.openInputStream(uri) ?: throw ImportError("读不了这个文件")
                input.use { ins -> copyBounded(ins, tmpZip, MAX_ZIP_BYTES, "压缩包太大（超过 128 MB）") }
                scanZipFonts(tmpZip).also {
                    if (it.isEmpty()) throw ImportError("压缩包里没有 .ttf / .otf 字体文件")
                }
            }
        }
        scan.onFailure {
            withContext(Dispatchers.IO) { tmpZip.delete() }
            finishFontImport(Result.failure(it))
            return@launch
        }
        val entries = scan.getOrThrow()
        if (entries.size == 1) {
            val result = withContext(Dispatchers.IO) {
                try {
                    runCatching { extractZipFont(tmpZip, entries.first()) }
                } finally {
                    tmpZip.delete()
                }
            }
            finishFontImport(result)
            return@launch
        }
        pickZipFont(tmpZip, entries)
    }
}

private fun SettingsActivity.pickZipFont(tmpZip: File, entries: List<ZipFontEntry>) {
    var picked = false
    val sheet = Sheet(this, bottom = true)
        .title("选择要导入的字体")
        .message("压缩包里有 ${entries.size} 个字体，选一个导入并使用（终端推荐带 Regular / Mono 的常规字重）。")
        .onCancel { ui.launch(Dispatchers.IO) { tmpZip.delete() } }
    val list = column()
    entries.forEachIndexed { i, entry ->
        val sub = listOfNotNull(entry.folder, entry.safeName.substringAfterLast('.').uppercase()).joinToString(" · ")
        list.addView(row(entry.fileName.substringBeforeLast('.'), sub, minHeightDp = 48) {
            picked = true
            sheet.dismiss()
            ui.launch {
                val result = withContext(Dispatchers.IO) {
                    try {
                        runCatching { extractZipFont(tmpZip, entry) }
                    } finally {
                        tmpZip.delete()
                    }
                }
                finishFontImport(result)
            }
        }, lp(top = if (i > 0) dp(2) else 0))
    }
    sheet.content.addView(list, lp())
    sheet.buttons(Triple("取消", BtnStyle.OUTLINE) {
        if (!picked) ui.launch(Dispatchers.IO) { tmpZip.delete() }
    })
    sheet.show()
}

private const val MAX_FONT_BYTES = 64L * 1024 * 1024
private const val MAX_ZIP_BYTES = 128L * 1024 * 1024
private const val MAX_ZIP_ENTRIES = 500

private fun SettingsActivity.resolveDisplayName(uri: Uri): String = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: ""

private fun scanZipFonts(zipFile: File): List<ZipFontEntry> =
    ZipFile(zipFile).use { zip ->
        val out = mutableListOf<ZipFontEntry>()
        val enum = zip.entries()
        var scanned = 0
        while (enum.hasMoreElements() && scanned < MAX_ZIP_ENTRIES) {
            val e = enum.nextElement()
            scanned++
            if (e.isDirectory) continue
            val name = e.name
            if (name.startsWith("__MACOSX/") || name.contains("/__MACOSX/")) continue
            val base = name.substringAfterLast('/')
            if (base.startsWith("._")) continue
            val safe = safeFontName(base) ?: continue
            if (e.size > MAX_FONT_BYTES) continue
            val folder = name.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
            out.add(ZipFontEntry(name, base, safe, folder))
        }
        out.sortedWith(compareBy<ZipFontEntry>({ fontWeightScore(it.fileName) }, { it.fileName.lowercase() }, { it.entryName.lowercase() }))
    }

/** 终端偏好：Mono + Regular 最前，其次 Regular（非斜体），其次 Mono，其余按字母序。 */
private fun fontWeightScore(fileName: String): Int {
    val lower = fileName.lowercase()
    val isRegular = "regular" in lower
    val isMono = "mono" in lower
    val isItalic = "italic" in lower || "oblique" in lower
    return when {
        isMono && isRegular && !isItalic -> 0
        isRegular && !isItalic -> 1
        isMono && !isItalic -> 2
        !isItalic -> 3
        else -> 4
    }
}

private fun SettingsActivity.extractZipFont(zipFile: File, entry: ZipFontEntry): String {
    val dir = store.fontsDir.apply { mkdirs() }
    return validateAndSaveFont(dir, entry.safeName) { tmp ->
        ZipFile(zipFile).use { zip ->
            val ze = zip.getEntry(entry.entryName) ?: throw ImportError("压缩包里找不到这个字体")
            zip.getInputStream(ze).use { ins ->
                copyBounded(ins, tmp, MAX_FONT_BYTES, "字体文件太大（超过 64 MB）")
            }
        }
    }
}

private fun SettingsActivity.copyFont(uri: Uri, display: String): String {
    val name = safeFontName(display) ?: throw ImportError("只支持 .ttf / .otf / .zip 文件")
    val dir = store.fontsDir.apply { mkdirs() }
    return validateAndSaveFont(dir, name) { tmp ->
        val input = contentResolver.openInputStream(uri) ?: throw ImportError("读不了这个文件")
        input.use { ins -> copyBounded(ins, tmp, MAX_FONT_BYTES, "字体文件太大（超过 64 MB）") }
    }
}

private fun copyBounded(ins: InputStream, dst: File, maxBytes: Long, tooLargeMsg: String) {
    dst.outputStream().use { out ->
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw ImportError(tooLargeMsg)
            out.write(buf, 0, n)
        }
    }
}

private fun validateAndSaveFont(dir: File, name: String, writeTo: (File) -> Unit): String {
    val tmp = File(dir, ".import.tmp")
    try {
        writeTo(tmp)
        // 先用平台的字体解析器严格检查一遍，再按终端的方式加载
        runCatching { Font.Builder(tmp).build() }.getOrElse { throw ImportError("这个文件不是能用的字体") }
        val target = uniqueFile(dir, name)
        if (!tmp.renameTo(target)) throw ImportError("保存字体失败")
        if (runCatching { Typeface.createFromFile(target) }.isFailure) {
            target.delete()
            throw ImportError("这个字体加载不了")
        }
        return target.name
    } finally {
        tmp.delete()
    }
}

/** 清理成 [Settings.isSafeFontName] 能通过的文件名；不是 ttf / otf 返回 null。 */
private fun safeFontName(display: String): String? {
    val ext = display.substringAfterLast('.', "").lowercase()
    if (ext != "ttf" && ext != "otf") return null
    val base = display.substringBeforeLast('.')
        .map { if (it == '/' || it == '\\' || it == ':' || it.code < 0x20) '_' else it }
        .joinToString("")
        .trim()
        .trimStart('.')
        .take(100)
        .ifEmpty { "font" }
    return "$base.$ext".takeIf { Settings.isSafeFontName(it) }
}

/** 同名文件已存在时加编号：「名字 (2).ttf」。 */
private fun uniqueFile(dir: File, name: String): File {
    var f = File(dir, name)
    var n = 2
    while (f.exists()) {
        f = File(dir, "${name.substringBeforeLast('.')} ($n).${name.substringAfterLast('.')}")
        n++
    }
    return f
}
