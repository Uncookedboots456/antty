package dev.antty.ui.settings

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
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
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.ui.BtnStyle
import dev.antty.R
import dev.antty.settings.Settings
import dev.antty.settings.SettingsStore
import dev.antty.ui.Fonts
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.TerminalCursor
import dev.antty.ui.TerminalImage
import dev.antty.ui.TerminalImageDrawable
import dev.antty.ui.Theme
import dev.antty.ui.Themes
import dev.antty.ui.dp
import dev.antty.ui.rounded
import dev.antty.ui.surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

/*
 * 外观（界面 v1.0，画布「antty 界面重设计」04 / 04b / 04c）：拆成「主题与配色」「光标」「字体」三页。
 * 三页顶部都有终端实时预览，用当前主题、16 色、字体和字号画。
 * 主题按深色 / 浅色分两组，用缩略图选；强调色可以跟随主题或自定义（取色面板：HSV + HEX + 最近 8 个，控件见 ColorPicker.kt）。
 */

// ---------- 预览 ----------

/**
 * 终端预览：提示符、带颜色的 ls、报错和光标。[badge] 是右上角的小标签。返回文字视图，字号滑条拖动时直接改它。
 * [maxSizeDp]：主题、光标页只为看颜色和光标，字号封顶，免得终端字号很大时预览折成好多行、标签压在字上；字体页不封顶。
 */
internal fun SettingsActivity.terminalPreview(body: LinearLayout, badge: String? = null, maxSizeDp: Int? = null): TextView {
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
    put("error:", ansi[1], bold = true); put(" " + getString(R.string.appearance_preview_failed) + "  "); put("warning:", ansi[3]); put(" 2\n")
    put("~/proj", ansi[4]); put(" $ ")
    // 光标占一格，按设置画（圆角和终端里一样）
    val at = sb.length
    sb.append(" ")
    sb.setSpan(PreviewCursorSpan(s.terminal.cursorStyle, Palette.CURSOR, resources.displayMetrics.density),
        at, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    val view = TextView(this).apply {
        text = sb
        typeface = Fonts.terminal(context, store, s.terminal.font)
        // 和终端一样按 dp 算字号，不跟系统字体缩放走
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, s.terminal.fontSize.coerceAtMost(maxSizeDp ?: Int.MAX_VALUE).toFloat())
        setLineSpacing(0f, 1.25f)
        setTextColor(Palette.TERMINAL_FG)
        background = rounded(Palette.TERMINAL_BG, 14f)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        contentDescription = getString(R.string.appearance_preview_cd)
    }
    if (badge == null) {
        body.addView(view, lp(top = dp(4)))
    } else {
        body.addView(FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(MATCH, WRAP))
            addView(tag(badge), FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply {
                // 外框圆角 14dp、角标圆角 6dp，边距 8dp 同心（14 - 8 = 6）
                topMargin = dp(8); marginEnd = dp(8)
            })
        }, lp(top = dp(4)))
    }
    return view
}

/**
 * 终端预览里的光标：占一格，画成圆角块 / 柔和（半透明、不描边）/ 竖线 / 下划线，圆角规则同 [TerminalCursor.cornerRadius]。
 * 自动在预览里画成块（shell 提示符没设过形状时就是块）。格子只占字的上下沿，不含行距放大的部分。
 */
private class PreviewCursorSpan(
    private val style: Settings.CursorStyle,
    private val color: Int,
    private val density: Float,
) : android.text.style.ReplacementSpan() {
    private val rect = android.graphics.RectF()

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return Math.round(paint.measureText("M"))
    }

    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val cw = paint.measureText("M")
        val fm = paint.fontMetrics
        val t = y + fm.ascent
        val b = y + fm.descent
        val thick = 2 * density
        var alpha = 1f
        when (style) {
            Settings.CursorStyle.AUTO, Settings.CursorStyle.BLOCK -> rect.set(x, t, x + cw, b)
            Settings.CursorStyle.SOFT -> { rect.set(x, t, x + cw, b); alpha = TerminalCursor.SOFT_FILL }
            Settings.CursorStyle.BAR -> rect.set(x, t, x + thick, b)
            Settings.CursorStyle.UNDERLINE -> rect.set(x, b - thick, x + cw, b)
        }
        val oldColor = paint.color
        val oldStyle = paint.style
        paint.style = Paint.Style.FILL
        paint.color = (color and 0xFFFFFF) or (Math.round(255 * alpha) shl 24)
        val r = TerminalCursor.cornerRadius(cw, rect.width(), rect.height())
        canvas.drawRoundRect(rect, r, r, paint)
        paint.color = oldColor
        paint.style = oldStyle
    }
}


/** 色块：圆角 7，浅色主题上加一圈细边，免得白色、浅色和底色混在一起。 */
private fun SettingsActivity.colorChip(c: Int, sizeDp: Int = 24): View = View(this).apply {
    background = rounded(c, 7f, Themes.blend(Palette.RAISED, Palette.TEXT, 0.16f), strokeDp = 1f)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    minimumWidth = dp(sizeDp)
}

/** 分段：页面里少数几个二选一（主题深浅）。选中的格 FILL_2 底。 */
private fun <T> SettingsActivity.segmented(body: LinearLayout, label: String, tagLabel: String, tagNames: List<String>, options: List<Pair<String, T>>, selected: T, onPick: (T) -> Unit) {
    val bar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        background = surface(12f)
        setPadding(dp(3), dp(3), dp(3), dp(3))
    }
    options.forEachIndexed { i, (name, v) ->
        val on = v == selected
        bar.addView(text(name, 14f, if (on) Palette.TEXT else Palette.TEXT_DIM, weight = 500).apply {
            tag = "seg:$tagLabel:${tagNames[i]}"
            gravity = Gravity.CENTER
            val r = dev.antty.ui.glassRadius(9f)
            background = pressable(if (on) rounded(Palette.FILL_2, r) else null, r)
            isSelected = on
            contentDescription = if (on) getString(R.string.appearance_seg_cd_selected, label, name) else getString(R.string.appearance_seg_cd, label, name)
            setOnClickListener { if (!on) onPick(v) }
        }, lp(0, dp(38), 1f, start = if (i > 0) dp(2) else 0))
    }
    body.addView(bar, lp())
}

// ---------- 主题与配色 ----------

internal fun SettingsActivity.buildAppearance(body: LinearLayout) {
    val s = store.settings.value
    val preview = terminalPreview(body, maxSizeDp = PREVIEW_MAX_DP)

    // 界面主题：主屏用什么材质，和下面的配色是两回事
    section(body, getString(R.string.appearance_section_interface))
    val ui = s.appearance.interfaceTheme
    fun material(name: String, id: String, v: Settings.InterfaceTheme) =
        OptCard(name, "", ui == v, { MiniPreview(it, MiniPreview.Look.Interface(v == Settings.InterfaceTheme.LIQUID_GLASS)) }, id) {
            updateSettings { it.copy(appearance = it.appearance.copy(interfaceTheme = v)) }
        }
    // 两个都是名字，不翻译
    optionCards(body, getString(R.string.appearance_section_interface), listOf(
        material("Classic", "classic", Settings.InterfaceTheme.CLASSIC),
        material("Liquid Glass", "liquid-glass", Settings.InterfaceTheme.LIQUID_GLASS),
    ))
    if (ui == Settings.InterfaceTheme.LIQUID_GLASS && s.terminal.engine != Settings.Engine.NEW) {
        note(body, getString(R.string.appearance_note_glass_engine))
    }

    group(body, top = 12).let { g ->
        addRow(g, toggleRow(getString(R.string.appearance_snow), getString(R.string.appearance_snow_sub), s.appearance.holidaySnow) { v ->
            updateSettings { it.copy(appearance = it.appearance.copy(holidaySnow = v)) }
        })
        if (s.appearance.holidaySnow) addRow(g, toggleRow(getString(R.string.appearance_snow_stop), null, s.appearance.snowStopsOnInput) { v ->
            updateSettings { it.copy(appearance = it.appearance.copy(snowStopsOnInput = v)) }
        })
    }
    if (s.appearance.holidaySnow) {
        fun flake(label: Int, id: String, v: Settings.SnowStyle) = OptCard(getString(label), "", s.appearance.snowStyle == v,
            { dev.antty.ui.SnowView(it, v, preview = true) }, id) {
            updateSettings { it.copy(appearance = it.appearance.copy(snowStyle = v)) }
        }
        optionCards(body, getString(R.string.appearance_snow_style), listOf(
            flake(R.string.appearance_snow_flakes, "flakes", Settings.SnowStyle.FLAKES),
            flake(R.string.appearance_snow_emoji, "emoji", Settings.SnowStyle.EMOJI),
            flake(R.string.appearance_snow_ascii, "ascii", Settings.SnowStyle.ASCII),
        ), top = 14, showLabel = true, tagKey = "snow_style")
    }

    imageSection(body, preview)

    // 主题：深色、浅色分两组，缩略图三列
    section(body, getString(R.string.appearance_section_theme))
    val current = Themes.byId(s.appearance.theme)
    val dark = themeTabDark ?: current.dark
    val darkCount = Themes.ALL.count { it.dark }
    val lightCount = Themes.ALL.count { !it.dark }
    segmented(body, getString(R.string.appearance_theme_mode), "theme_mode", listOf("dark", "light"), listOf(
        getString(R.string.appearance_dark_n, darkCount) to true,
        getString(R.string.appearance_light_n, lightCount) to false,
    ), dark) { themeTabDark = it; requestRender() }
    themeGrid(body, Themes.ALL.filter { it.dark == dark }, current)

    section(body, getString(R.string.appearance_section_accent))
    val custom = s.appearance.accent == Settings.Accent.CUSTOM
    val customColor = Settings.parseHexColor(s.appearance.accentColor) ?: Settings.parseHexColor(Settings.DEFAULT_ACCENT_COLOR)!!
    group(body).let { g ->
        addRow(g, toggleRow(getString(R.string.appearance_follow_theme), null, !custom) { on ->
            setAccent(if (on) Settings.Accent.THEME else Settings.Accent.CUSTOM)
        })
        addRow(g, row(getString(R.string.appearance_custom), value = hexUpper(customColor), valueMono = true, key = "row:accent_custom") { openAccentPicker() }.apply {
            addView(colorChip(customColor), 0, lp(dp(24), dp(24), end = dp(14)))
            contentDescription = getString(if (custom) R.string.appearance_custom_accent_cd_active else R.string.appearance_custom_accent_cd, hexUpper(customColor))
        })
    }

    val overrides = s.appearance.colors
    section(body, getString(R.string.appearance_section_term_colors), action = if (overrides.isEmpty()) null else getString(R.string.appearance_reset_defaults) to {
        confirm(getString(R.string.appearance_reset_all_title),
            resources.getQuantityString(R.plurals.appearance_reset_all_msg, overrides.size, overrides.size, Palette.current.name),
            getString(R.string.appearance_reset_defaults)) {
            updateSettings { it.copy(appearance = it.appearance.copy(colors = emptyMap())) }
        }
    })
    group(body).let { g ->
        addRow(g, ansiGrid(overrides))
        for (key in listOf("background", "foreground", "cursor")) addRow(g, colorRow(key, overrides))
    }
    note(body, getString(R.string.appearance_note_overrides))

    section(body, getString(R.string.appearance_section_color_depth))
    group(body).let { g ->
        addRow(g, toggleRow(getString(R.string.appearance_truecolor), getString(R.string.appearance_new_sessions), s.terminal.trueColor) { on ->
            updateSettings { it.copy(terminal = it.terminal.copy(trueColor = on)) }
        })
    }

    group(body, top = 24).let { g ->
        addRow(g, row(getString(R.string.appearance_open_config), subtitle = "~" + SettingsStore.ENV_CONFIG_PATH.removePrefix(dev.antty.sandbox.ProotCommand.HOME)) { openConfig() }.apply {
            // 说明是路径，用等宽字
            ((getChildAt(0) as LinearLayout).getChildAt(1) as TextView).apply { typeface = Fonts.mono(context); textSize = 12f }
        })
    }
}

// ---------- 背景图 ----------

private const val IMAGE_OPACITY_SAVE = "terminalImageOpacity"
private const val IMAGE_BLUR_SAVE = "terminalImageBlur"

private fun SettingsActivity.setImage(f: (Settings.TerminalImage) -> Settings.TerminalImage) =
    updateSettings { it.copy(appearance = it.appearance.copy(terminalImage = f(it.appearance.terminalImage))) }

/** 终端背景：主题底色 / 图片；用图时再选铺法、调不透明度和模糊。[preview] 是页顶的终端预览，跟着滑条变。 */
private fun SettingsActivity.imageSection(body: LinearLayout, preview: TextView) {
    val cfg = store.settings.value.appearance.terminalImage
    val has = store.imageFile.isFile
    val on = cfg.enabled && has
    val radius = dp(8).toFloat()
    // 所有画着图的预览：拖模糊滑条时一起换
    val live = ArrayList<TerminalImageDrawable>()
    fun picture(fit: Settings.ImageFit, r: Float, frame: (View, android.graphics.Rect, android.graphics.RectF) -> Unit = TerminalImageDrawable.LOCAL) =
        TerminalImageDrawable(Palette.TERMINAL_BG, r, frame).also { it.fit = fit; it.percent = cfg.opacity; live += it }

    section(body, getString(R.string.appearance_section_image))
    optionCards(body, getString(R.string.appearance_section_image), listOf(
        OptCard(getString(R.string.appearance_image_none), "", !on, { ImagePreview(it, null) }, "none") { setImage { c -> c.copy(enabled = false) } },
        OptCard(getString(R.string.appearance_image_picture), "", on,
            { c -> ImagePreview(c, if (has) picture(Settings.ImageFit.FILL, radius).apply { percent = 100 }.also { live -= it; imageThumb = it } else null, picture = true) }, "picture") {
            if (has) setImage { c -> c.copy(enabled = true) } else pickImage()
        },
    ), tagKey = "terminal_image")

    if (on) {
        preview.background = picture(cfg.fit, dp(14).toFloat(), TerminalImageDrawable.WINDOW_SLICE)
        fun fit(label: Int, id: String, v: Settings.ImageFit) = OptCard(getString(label), "", cfg.fit == v,
            { c -> ImagePreview(c, picture(v, 0f).apply { percent = 100 }, phone = true) }, id) { setImage { it.copy(fit = v) } }
        optionCards(body, getString(R.string.appearance_image_fit), listOf(
            fit(R.string.appearance_fit_fill, "fill", Settings.ImageFit.FILL),
            fit(R.string.appearance_fit_fit, "fit", Settings.ImageFit.FIT),
            fit(R.string.appearance_fit_stretch, "stretch", Settings.ImageFit.STRETCH),
        ), top = 14, showLabel = true, tagKey = "image_fit")
        group(body, top = 12).let { g ->
            addRow(g, sliderRow(getString(R.string.appearance_image_opacity), IMAGE_OPACITY_SAVE, 0, 100, cfg.opacity, { "$it%" },
                live = { p -> (preview.background as? TerminalImageDrawable)?.percent = p }) { p -> setImage { it.copy(opacity = p) } })
            addRow(g, sliderRow(getString(R.string.appearance_image_blur), IMAGE_BLUR_SAVE, 0, 100, cfg.blur,
                { if (it == 0) getString(R.string.common_off) else "$it%" }, live = { p -> loadPreviewImage(p, live) }) { p -> setImage { it.copy(blur = p) } })
            addRow(g, row(getString(R.string.appearance_image_replace), key = "row:image_replace") { pickImage() })
            addRow(g, row(getString(R.string.appearance_image_delete), key = "row:image_delete") {
                confirm(getString(R.string.appearance_image_delete_title), getString(R.string.appearance_image_delete_msg), getString(R.string.common_delete), danger = true) {
                    setImage { it.copy(enabled = false) }
                    store.imageFile.delete()
                    store.imageChanged()
                    requestRender()
                }
            })
        }
    }
    if (has) loadPreviewImage(cfg.blur, live, imageThumb)
}

/** 后台读预览用的小图，读好了放进 [into]。拖滑条时一次只读一张，读完再看有没有更新的值。 */
private fun SettingsActivity.loadPreviewImage(blur: Int, into: List<TerminalImageDrawable>, thumb: TerminalImageDrawable? = null) {
    previewBlur = blur
    if (previewJob?.isActive == true && thumb == null) return
    val before = previewJob
    previewJob = ui.launch {
        before?.join()
        if (thumb != null) thumb.image = withContext(Dispatchers.IO) { TerminalImage.load(store.imageFile, 0, TerminalImage.PREVIEW_SIDE) }?.bitmap
        do {
            val b = previewBlur
            val img = withContext(Dispatchers.IO) { TerminalImage.load(store.imageFile, b, TerminalImage.PREVIEW_SIDE) }
            into.forEach { it.image = img?.bitmap }
        } while (b != previewBlur)
    }
}

/** 选图：Android 13+ 用系统的照片选择器（不用申请权限），更老的用文件选择器。 */
private fun SettingsActivity.pickImage() {
    val file = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
    val intent = if (android.os.Build.VERSION.SDK_INT >= 33) Intent(android.provider.MediaStore.ACTION_PICK_IMAGES).setType("image/*") else file
    @Suppress("DEPRECATION")
    runCatching { startActivityForResult(intent, pickImageRequest) }
        .recoverCatching { startActivityForResult(file, pickImageRequest) }
        .onFailure { toast(getString(R.string.appearance_no_picker)) }
}

internal fun SettingsActivity.importImage(uri: Uri) {
    ui.launch {
        val ok = withContext(Dispatchers.IO) { runCatching { TerminalImage.import(contentResolver, uri, store.imageTmp, store.imageFile) } }
        if (ok.isFailure) return@launch toast(getString(R.string.appearance_image_failed))
        store.imageChanged()
        setImage { it.copy(enabled = true) }
        requestRender()
    }
}

/**
 * 背景卡片里的预览。[phone]：中间画一个和窗口同样长宽比的小屏幕，看得出裁切、留边、变形；
 * 否则整块就是 [image]（[picture] 而还没有图时画一个图片符号），没有就是终端底色。上面都有几行示意字。
 */
private class ImagePreview(context: Context, private val image: TerminalImageDrawable?, private val phone: Boolean = false, private val picture: Boolean = false) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        image?.callback = this
    }

    override fun verifyDrawable(who: android.graphics.drawable.Drawable) = who === image || super.verifyDrawable(who)

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()
        val r = android.graphics.RectF(0f, 0f, w, h)
        if (phone) {
            val ratio = (rootView.width.toFloat() / rootView.height.coerceAtLeast(1)).coerceIn(0.4f, 2f)
            val pw = minOf(h * ratio, w)
            r.set((w - pw) / 2, (h - pw / ratio) / 2, (w + pw) / 2, (h + pw / ratio) / 2)
        }
        if (image != null) {
            image.setBounds(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
            image.draw(canvas)
        } else {
            fill.color = Palette.TERMINAL_BG
            canvas.drawRoundRect(r, 8 * d, 8 * d, fill)
        }
        if (picture && image == null) {
            // 一座山一个太阳
            fill.color = Palette.TEXT_DIM
            val s = minOf(w, h) * 0.5f
            val x = (w - s) / 2
            val y = (h - s) / 2
            canvas.drawCircle(x + s * 0.28f, y + s * 0.25f, s * 0.11f, fill)
            canvas.drawPath(android.graphics.Path().apply {
                moveTo(x, y + s * 0.92f); lineTo(x + s * 0.34f, y + s * 0.5f); lineTo(x + s * 0.5f, y + s * 0.68f)
                lineTo(x + s * 0.72f, y + s * 0.36f); lineTo(x + s, y + s * 0.92f); close()
            }, fill)
            return
        }
        if (picture || phone) return
        val m = 10 * d
        val lh = 3 * d
        fill.color = (Palette.TERMINAL_FG and 0xFFFFFF) or (0x99 shl 24)
        for ((i, len) in floatArrayOf(0.45f, 0.7f, 0.3f).withIndex()) {
            val y = h / 2 + (i - 1) * 9 * d - lh / 2
            canvas.drawRoundRect(m, y, m + (w - 2 * m) * len, y + lh, lh / 2, lh / 2, fill)
        }
    }
}

/** 主题缩略图：按内容宽度自适应 2 / 3 / 4 列，高度随格宽维持约 1.8:1 的比例。 */
private fun SettingsActivity.themeGrid(body: LinearLayout, themes: List<Theme>, current: Theme) {
    val cols = metrics.themeColumns
    val shotH = dp(metrics.themeShotHeightDp)
    val gap = dp(dev.antty.ui.LayoutMetrics.THEME_GRID_GAP_DP)
    val grid = column()
    themes.chunked(cols).forEachIndexed { r, line ->
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (col in 0 until cols) {
            val t = line.getOrNull(col)
            if (t == null) { row.addView(View(this), lp(0, WRAP, 1f, start = if (col > 0) gap else 0)); continue }
            val on = t == current
            row.addView(column().apply {
                tag = "theme:${t.id}"
                isFocusable = true
                isClickable = true
                isSelected = on
                // 水波纹圆角与内部 14dp 选中外环一致，按下时不裁出更尖的角
                background = pressable(null, 14f)
                contentDescription = getString(if (on) R.string.appearance_theme_cd_current else R.string.appearance_theme_cd, t.name)
                // 选中：缩略图外面隔 2dp 一圈 2dp 强调色（10 + 2 + 2 = 14 同心）
                // 注意：background 含 InsetDrawable 会覆写 padding，必须先设 background 再设 setPadding(4dp)
                addView(FrameLayout(context).apply {
                    if (on) background = if (Palette.GLASS) rounded(0, 14f, Palette.ACCENT_FG, strokeDp = 2f)
                        else LayerDrawable(arrayOf(rounded(Palette.ACCENT_FG, 14f), InsetDrawable(rounded(Palette.SCREEN, 12f), dp(2))))
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    addView(ThemeShot(context, t), FrameLayout.LayoutParams(MATCH, shotH))
                }, lp())
                addView(text(t.name.removePrefix("Tokyo Night ").ifEmpty { t.name }, 13f, if (on) Palette.TEXT else Palette.TEXT_DIM, weight = 500).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, lp(top = dp(2), start = dp(6), end = dp(4)))
                setOnClickListener { if (!on) updateSettings { it.copy(appearance = it.appearance.copy(theme = t.id)) } }
            }, lp(0, WRAP, 1f, start = if (col > 0) gap else 0))
        }
        grid.addView(row, lp(top = if (r > 0) gap else 0))
    }
    body.addView(grid, lp(top = dp(10), start = -dp(4), end = -dp(4)))
}

/** 主题缩略图本身：终端底色、三行示意字。 */
private class ThemeShot(context: Context, private val t: Theme) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()
        paint.color = t.terminalBg
        canvas.drawRoundRect(0f, 0f, w, h, 10 * d, 10 * d, paint)
        // 很暗或很亮的底色和页面分不开：一圈很淡的边
        edge.strokeWidth = d
        edge.color = if (t.dark) 0x14FFFFFF else 0x1A000000
        canvas.drawRoundRect(d / 2, d / 2, w - d / 2, h - d / 2, 10 * d, 10 * d, edge)
        val lh = 5 * d
        val gap = 6 * d
        val x0 = 10 * d
        val span = w - 2 * x0
        var y = (h - (3 * lh + 2 * gap)) / 2
        fun seg(x: Float, frac: Float, color: Int): Float {
            paint.color = color
            val ww = span * frac
            canvas.drawRoundRect(x, y, x + ww, y + lh, lh / 2, lh / 2, paint)
            return x + ww + 4 * d
        }
        seg(seg(x0, 0.30f, t.ansi[4]), 0.38f, t.terminalFg); y += lh + gap
        seg(x0, 0.72f, t.terminalFg); y += lh + gap
        seg(seg(seg(x0, 0.24f, t.ansi[2]), 0.18f, t.ansi[3]), 0.14f, t.ansi[1])
    }
}

private val COLOR_NAMES = intArrayOf(
    R.string.appearance_color_0, R.string.appearance_color_1, R.string.appearance_color_2, R.string.appearance_color_3,
    R.string.appearance_color_4, R.string.appearance_color_5, R.string.appearance_color_6, R.string.appearance_color_7,
    R.string.appearance_color_8, R.string.appearance_color_9, R.string.appearance_color_10, R.string.appearance_color_11,
    R.string.appearance_color_12, R.string.appearance_color_13, R.string.appearance_color_14, R.string.appearance_color_15,
)

private fun SettingsActivity.colorName(key: String): String = when (key) {
    "background" -> getString(R.string.appearance_color_background)
    "foreground" -> getString(R.string.appearance_color_foreground)
    "cursor" -> getString(R.string.appearance_color_cursor)
    else -> getString(COLOR_NAMES[key.removePrefix("color").toInt()])
}

/** 主题给的默认值（不算用户覆盖）。 */
private fun defaultColor(key: String): Int = when (key) {
    "background" -> Palette.current.terminalBg
    "foreground" -> Palette.current.terminalFg
    "cursor" -> Palette.current.cursor
    else -> Palette.current.ansi[key.removePrefix("color").toInt()]
}

/** 现在实际用的颜色（主题 + 覆盖）。 */
private fun currentColor(key: String): Int = when (key) {
    "background" -> Palette.TERMINAL_BG
    "foreground" -> Palette.TERMINAL_FG
    "cursor" -> Palette.CURSOR
    else -> Palette.ANSI[key.removePrefix("color").toInt()]
}

/** 16 色：两行八格（常规一行、高亮一行），高度随格宽维持近似方格，改过的右上角一个小白点。点了改十六进制。 */
private fun SettingsActivity.ansiGrid(overrides: Map<String, String>): View = column().apply {
    val hPad = dp(metrics.ansiPaddingDp)
    val gap = dp(metrics.ansiGapDp)
    val cellH = dp(metrics.ansiCellHeightDp)
    setPadding(hPad, dp(14), hPad, dp(14))
    for (r in 0..1) {
        val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (col in 0..7) {
            val i = r * 8 + col
            val key = "color$i"
            val c = currentColor(key)
            val changed = key in overrides
            line.addView(FrameLayout(context).apply {
                tag = "color:$key"
                background = pressable(rounded(c, 8f, Themes.blend(Palette.RAISED, Palette.TEXT, 0.12f), strokeDp = 1f), 8f)
                contentDescription = getString(if (changed) R.string.appearance_ansi_cd_changed else R.string.appearance_ansi_cd, key, colorName(key), Settings.formatHexColor(c))
                if (changed) addView(View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.WHITE)
                        setStroke(dp(1), 0x59000000)
                    }
                }, FrameLayout.LayoutParams(dp(7), dp(7), Gravity.TOP or Gravity.END).apply { topMargin = dp(4); marginEnd = dp(4) })
                setOnClickListener { editColor(key) }
            }, lp(0, cellH, 1f, start = if (col > 0) gap else 0))
        }
        addView(line, lp(top = if (r > 0) gap else 0))
    }
}

/** 背景 / 文字 / 光标一行：色块、名字、十六进制。 */
private fun SettingsActivity.colorRow(key: String, overrides: Map<String, String>): View {
    val c = currentColor(key)
    val changed = key in overrides
    return row(colorName(key), subtitle = if (changed) getString(R.string.appearance_changed_default, Settings.formatHexColor(defaultColor(key))) else null,
        value = Settings.formatHexColor(c), valueMono = true, key = "color:$key") { editColor(key) }.apply {
        addView(colorChip(c), 0, lp(dp(24), dp(24), end = dp(14)))
        contentDescription = getString(if (changed) R.string.appearance_color_cd_changed else R.string.appearance_color_cd_default, colorName(key), Settings.formatHexColor(c))
    }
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

private fun SettingsActivity.setAccent(a: Settings.Accent) =
    updateSettings { it.copy(appearance = it.appearance.copy(accent = a)) }

private fun hexUpper(c: Int) = Settings.formatHexColor(c).uppercase()

/** 写强调色：accent = 自定义、accentColor、最近使用（[Settings.pushAccentHistory]）。强调色一变，设置页整页按新颜色重建。 */
private fun SettingsActivity.commitAccent(c: Int) {
    val hex = Settings.formatHexColor(c)
    updateSettings { cur ->
        cur.copy(appearance = cur.appearance.copy(
            accent = Settings.Accent.CUSTOM,
            accentColor = hex,
            accentHistory = Settings.pushAccentHistory(cur.appearance.accentHistory, hex),
        ))
    }
}

/**
 * 取色面板（贴底）：饱和度 / 亮度方块、色相条、色块 + HEX 输入 + RGB、最近用过 8 个，下面「取消」「应用」。
 * 面板里怎么拖都只是预览，点「应用」才写设置（写了整页按新强调色重建）。
 */
private fun SettingsActivity.openAccentPicker() {
    val s = store.settings.value
    val saved = Settings.parseHexColor(s.appearance.accentColor) ?: Themes.MIKU
    val hsv = Hsv(FloatArray(3).also { Color.colorToHSV(saved, it) })
    var live = saved
    var settingText = false
    val sheet = Sheet(this, bottom = true).title(getString(R.string.appearance_section_accent))

    val edge: Int? = if (Palette.DARK) null else Palette.STROKE
    val swatch = View(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    val rgb = text(null, 12f, Palette.TEXT_3, mono = true).apply {
        maxLines = 3
        gravity = Gravity.END
    }
    val error = text(null, 12f, Palette.DANGER).apply { visibility = View.GONE }
    val input = EditText(this)
    lateinit var sv: SvSquare
    lateinit var hue: HueBar

    fun show(c: Int, fromHex: Boolean) {
        live = c
        swatch.background = rounded(c, 12f, edge, strokeDp = 1f)
        rgb.text = "${Color.red(c)}\n${Color.green(c)}\n${Color.blue(c)}"
        rgb.contentDescription = getString(R.string.appearance_rgb_cd, Color.red(c), Color.green(c), Color.blue(c))
        if (!fromHex) {
            settingText = true
            input.setText(hexUpper(c))
            settingText = false
            error.visibility = View.GONE
        }
    }
    val listener = object : ColorPickerListener {
        override fun onLive() { show(hsv.color(), false); sv.invalidate(); hue.invalidate() }
        override fun onCommit() { show(hsv.color(), false) }
        override fun onStep() { show(hsv.color(), false); sv.invalidate(); hue.invalidate() }
    }
    sv = SvSquare(this, hsv, listener)
    hue = HueBar(this, hsv, listener)

    // 方块和色相条的画布四周多留了一圈给滑块，用负外边距抵掉，看得见的部分和面板内容对齐
    val svInset = dp(SvSquare.INSET_DP)
    sheet.content.addView(sv, lp(height = dp(metrics.colorPickerSvHeightDp) + 2 * svInset, top = dp(14) - svInset, bottom = -svInset, start = -svInset, end = -svInset))
    val hueInset = (dp(HueBar.HEIGHT_DP) - dp(14)) / 2
    val thumbInset = dp(11)
    sheet.content.addView(hue, lp(height = dp(HueBar.HEIGHT_DP), top = dp(16) - hueInset, bottom = -hueInset, start = -thumbInset, end = -thumbInset))

    input.apply {
        id = View.generateViewId()
        tag = "picker:hex"
        typeface = Fonts.mono(context)
        textSize = 15f
        setTextColor(Palette.TEXT)
        setHintTextColor(Palette.TEXT_3)
        hint = "#39C5BB"
        highlightColor = Palette.accentTint(Palette.TERMINAL_BG)
        textCursorDrawable = rounded(Palette.ACCENT_FG, 0f).apply { setSize(dp(2), 0) }
        background = null
        setPadding(0, 0, 0, 0)
        isSingleLine = true
        filters = arrayOf(InputFilter.LengthFilter(7))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
    }
    val hexLabel = text("HEX", 13f, Palette.TEXT_3, mono = true).apply { labelFor = input.id }
    show(saved, false)
    input.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(t: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(t: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(e: Editable?) {
            if (settingText) return
            error.visibility = View.GONE
            val c = Settings.parseHexColor(e?.toString().orEmpty()) ?: return
            Color.colorToHSV(c, hsv.values)
            show(c, true)
            sv.refresh(); hue.refresh()
        }
    })
    input.onDone {
        if (Settings.parseHexColor(input.text.toString()) == null) {
            error.text = getString(R.string.appearance_hex_error)
            error.visibility = View.VISIBLE
        } else {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
        }
    }
    sheet.content.addView(LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(swatch, lp(dp(44), dp(44)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Palette.TERMINAL_BG, 12f, Palette.ACCENT_FG, strokeDp = 2f)
            setPadding(dp(12), 0, dp(12), 0)
            addView(hexLabel)
            addView(input, lp(0, WRAP, 1f, start = dp(8)))
            setOnClickListener { input.requestFocus() }
        }, lp(0, dp(44), 1f, start = dp(12)))
        addView(rgb, lp(WRAP, WRAP, start = dp(12)))
    }, lp(top = dp(16)))
    sheet.content.addView(error, lp(top = dp(6)))

    // 最近用过：32dp 圆点，左右两端与上方色块/下方按钮齐平，中间均匀留空
    val history = s.appearance.accentHistory.mapNotNull { h -> Settings.parseHexColor(h) }
    if (history.isNotEmpty()) {
        sheet.content.addView(text(getString(R.string.appearance_recent), 13f, Palette.TEXT_DIM, weight = 500), lp(top = dp(16)))
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val slotW = dp(38)
        for (i in 0 until Settings.ACCENT_HISTORY_MAX) {
            if (i > 0) line.addView(View(this), lp(0, 0, 1f))
            val c = history.getOrNull(i)
            if (c != null) {
                line.addView(FrameLayout(this).apply {
                    tag = "accent:" + Settings.formatHexColor(c)
                    addView(View(context).apply { background = rounded(c, 16f, edge, strokeDp = 1f) },
                        FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
                    background = pressable(null, 19f)
                    contentDescription = getString(if (c == saved) R.string.appearance_recent_cd_current else R.string.appearance_recent_cd, hexUpper(c))
                    setOnClickListener {
                        Color.colorToHSV(c, hsv.values)
                        show(c, false)
                        sv.refresh(); hue.refresh()
                    }
                }, lp(slotW, dp(44)))
            } else {
                line.addView(View(this), lp(slotW, dp(44)))
            }
        }
        // 首尾格比圆点宽 6dp（单侧 3dp），用 -3dp 抵掉让首尾圆点外沿和上方色块/下方按钮严格对齐
        sheet.content.addView(line, lp(top = dp(4), start = -dp(3), end = -dp(3)))
    }
    sheet.buttons(
        Triple(getString(R.string.common_cancel), BtnStyle.TONAL) {},
        Triple(getString(R.string.common_apply), BtnStyle.PRIMARY) {
            val now = store.settings.value.appearance
            if (live != Settings.parseHexColor(now.accentColor) || now.accent != Settings.Accent.CUSTOM) commitAccent(live)
        },
    )
    sheet.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    sheet.show()
}

// ---------- 光标 ----------

/** 主题、光标页预览的字号上限（dp）。 */
private const val PREVIEW_MAX_DP = 16
private const val TRAIL_LENGTH_SAVE = "cursorTrailLength"
private const val GLOW_SAVE = "cursorGlow"
private const val BLINK_SAVE = "cursorBlinkPeriodMs"

internal fun SettingsActivity.buildCursor(body: LinearLayout) {
    val s = store.settings.value
    val t = s.terminal
    terminalPreview(body, badge = getString(if (t.engine == Settings.Engine.NEW) R.string.appearance_engine_new else R.string.appearance_engine_classic), maxSizeDp = PREVIEW_MAX_DP)

    section(body, getString(R.string.appearance_section_shape))
    val cursor = t.cursorStyle
    // 预览已经画出形状（「自动」在块和竖线之间切换），不再配说明
    fun shape(label: Int, id: String, v: Settings.CursorStyle) =
        OptCard(getString(label), "", cursor == v, CursorPreview.Look.Shape(v), id) { setCursor(v) }
    optionCards(body, getString(R.string.appearance_cursor_shape), listOf(
        shape(R.string.appearance_shape_auto, "auto", Settings.CursorStyle.AUTO),
        shape(R.string.appearance_shape_block, "block", Settings.CursorStyle.BLOCK),
        shape(R.string.appearance_shape_soft, "soft", Settings.CursorStyle.SOFT),
        shape(R.string.appearance_shape_bar, "bar", Settings.CursorStyle.BAR),
        shape(R.string.appearance_shape_underline, "underline", Settings.CursorStyle.UNDERLINE),
    ), tagKey = "cursor_shape")

    section(body, getString(R.string.appearance_section_blink))
    group(body).let { g ->
        addRow(g, toggleRow(getString(R.string.appearance_cursor_blink), null, t.cursorBlink) { on ->
            updateSettings { it.copy(terminal = it.terminal.copy(cursorBlink = on)) }
        })
        // 一格 100ms；左边是 0.4 秒一次（快），右边是 3 秒一次（慢）
        val preview = CursorPreview(this, CursorPreview.Look.Blink(cursor, t.cursorBlinkPeriodMs.toLong()))
        addRow(g, sliderRow(getString(R.string.appearance_blink_period), BLINK_SAVE, Settings.BLINK_PERIOD_MIN / 100, Settings.BLINK_PERIOD_MAX / 100,
            t.cursorBlinkPeriodMs / 100, { getString(R.string.appearance_seconds, it / 10f) },
            scale = getString(R.string.appearance_seconds, 0.4f) to getString(R.string.appearance_seconds_int, 3), leading = preview, enabled = t.cursorBlink,
            live = { preview.blinkPeriodMs = it * 100L },
        ) { p -> updateSettings { it.copy(terminal = it.terminal.copy(cursorBlinkPeriodMs = p * 100)) } })
    }

    section(body, getString(R.string.appearance_section_move))
    val animated = t.cursorAnimation
    group(body).let { g ->
        addRow(g, toggleRow(getString(R.string.appearance_move_animation), null, animated) { on ->
            updateSettings { it.copy(terminal = it.terminal.copy(cursorAnimation = on)) }
        })
        // 拖尾依赖移动动画：动画关着时不可用
        addRow(g, toggleRow(getString(R.string.appearance_trail), if (animated) null else getString(R.string.appearance_need_move_animation),
            t.cursorTrail && animated, enabled = animated) { on ->
            updateSettings { it.copy(terminal = it.terminal.copy(cursorTrail = on)) }
        })
        addRow(g, sliderRow(getString(R.string.appearance_trail_length), TRAIL_LENGTH_SAVE, 0, 100, t.cursorTrailLength, { "$it%" },
            scale = getString(R.string.appearance_short) to getString(R.string.appearance_long), enabled = animated && t.cursorTrail,
        ) { p -> updateSettings { it.copy(terminal = it.terminal.copy(cursorTrailLength = p)) } })
    }

    section(body, getString(R.string.appearance_section_effect))
    val effect = t.cursorEffect
    fun fx(label: Int, id: String, v: Settings.CursorEffect) =
        OptCard(getString(label), "", effect == v, CursorPreview.Look.Effect(cursor, v), id) { setCursorEffect(v) }
    optionCards(body, getString(R.string.appearance_cursor_effect), listOf(
        fx(R.string.appearance_effect_none, "none", Settings.CursorEffect.NONE),
        fx(R.string.appearance_effect_rainbow, "rainbow", Settings.CursorEffect.RAINBOW),
        fx(R.string.appearance_effect_pulse, "pulse", Settings.CursorEffect.PULSE),
    ), tagKey = "cursor_effect")
    // 光晕和特效分开调，默认关（0）
    group(body, top = 12).let { g ->
        addRow(g, sliderRow(getString(R.string.appearance_glow), GLOW_SAVE, 0, 100, t.cursorGlow, { if (it == 0) getString(R.string.common_off) else "$it%" },
            scale = getString(R.string.common_off) to getString(R.string.appearance_strong)) { p ->
            updateSettings { it.copy(terminal = it.terminal.copy(cursorGlow = p)) }
        })
    }

    section(body, getString(R.string.appearance_section_color))
    group(body).let { g ->
        val c = currentColor("cursor")
        val changed = "cursor" in s.appearance.colors
        addRow(g, row(getString(R.string.appearance_cursor_color), subtitle = if (changed) getString(R.string.appearance_changed_default, Settings.formatHexColor(defaultColor("cursor"))) else null,
            value = Settings.formatHexColor(c), valueMono = true, key = "row:cursor_color") { editColor("cursor") }.apply {
            addView(colorChip(c), 0, lp(dp(24), dp(24), end = dp(14)))
            contentDescription = getString(if (changed) R.string.appearance_color_cd_changed else R.string.appearance_color_cd_default, getString(R.string.appearance_cursor_color), Settings.formatHexColor(c))
        })
    }
    // 只在经典引擎上提示：它不支持移动、特效和光晕
    if (t.engine != Settings.Engine.NEW) note(body, getString(R.string.appearance_note_classic))
}

private fun SettingsActivity.setCursor(c: Settings.CursorStyle) =
    updateSettings { it.copy(terminal = it.terminal.copy(cursorStyle = c)) }

private fun SettingsActivity.setCursorEffect(v: Settings.CursorEffect) =
    updateSettings { it.copy(terminal = it.terminal.copy(cursorEffect = v)) }

// ---------- 字体 ----------

internal fun SettingsActivity.buildFont(body: LinearLayout) {
    val s = store.settings.value
    val preview = terminalPreview(body)
    val current = s.terminal.font

    section(body, getString(R.string.appearance_section_font))
    group(body).let { g ->
        // 导入的文件没了时当作 JetBrains Mono 选中（和终端实际用的一致）
        val effective = if (Settings.isBuiltinFont(current) || store.fontFile(current) != null) current else Settings.FONT_BUILTIN
        Fonts.Builtin.entries.forEach { f ->
            addRow(g, fontRow(f.label, getString(R.string.appearance_font_builtin), f.id == effective, null, f.id) { selectFont(f.id) })
        }
        store.importedFonts().forEach { name ->
            addRow(g, fontRow(name.substringBeforeLast('.'), getString(R.string.appearance_font_imported), name == effective, name, name) { selectFont(name) })
        }
        addRow(g, row(getString(R.string.appearance_import_font), ".ttf / .otf / .zip") { pickFont() }.apply {
            // 一个强调色的加号，名字也用强调色：这是个动作，不是一项设置
            addView(ImageView(context).apply {
                setImageDrawable(Icon(Icon.Kind.PLUS, Palette.ACCENT_FG, dp(20)))
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, 0, lp(dp(22), dp(22), end = dp(14)))
            ((getChildAt(1) as LinearLayout).getChildAt(0) as TextView).setTextColor(Palette.ACCENT_FG)
            removeViewAt(childCount - 1) // 动作不要箭头
        })
    }
    if (!Settings.isBuiltinFont(current) && store.fontFile(current) == null) {
        note(body, getString(R.string.appearance_font_missing, current))
    }

    section(body, getString(R.string.appearance_font_size))
    group(body).let { g ->
        addRow(g, sliderRow(getString(R.string.appearance_font_size), FONT_SIZE_SAVE, Settings.FONT_SIZE_MIN, Settings.FONT_SIZE_MAX, s.terminal.fontSize, { "$it" },
            scale = "${Settings.FONT_SIZE_MIN}" to "${Settings.FONT_SIZE_MAX}",
            live = { preview.setTextSize(TypedValue.COMPLEX_UNIT_DIP, it.toFloat()) },
        ) { p -> saveFontSize(p) })
    }
}

private const val FONT_SIZE_SAVE = "fontSize"

private fun SettingsActivity.saveFontSize(p: Int) =
    updateSettings { it.copy(terminal = it.terminal.copy(fontSize = p)) }

private fun SettingsActivity.selectFont(name: String) =
    updateSettings { it.copy(terminal = it.terminal.copy(font = name)) }

/** 字体一行：单选圈、名字（用这款字体写，就是预览）、说明；导入的字体右边有删除按钮。 */
private fun SettingsActivity.fontRow(title: String, subtitle: String, selected: Boolean, file: String?, fontId: String, onClick: () -> Unit): View {
    val delete = file?.let { name ->
        ImageButton(this).apply {
            setImageDrawable(Icon(Icon.Kind.TRASH, Palette.TEXT_DIM, dp(20), strokeWidth = 1.75f))
            scaleType = ImageView.ScaleType.CENTER
            background = pressable(null, 12f)
            contentDescription = getString(R.string.appearance_delete_font_cd, title)
            setOnClickListener { deleteFont(name, title) }
        }
    }
    return row(title, subtitle, trailing = delete, selected = selected) { if (!selected) onClick() }.apply {
        addView(radio(selected), 0, lp(dp(22), dp(22), end = dp(14)))
        ((getChildAt(1) as LinearLayout).getChildAt(0) as TextView).apply {
            typeface = Fonts.terminal(context, store, fontId)
            // 各家字体的行高差很多（OpenMono 高一截），固定行高让每行一样高
            includeFontPadding = false
            lineHeight = (textSize * 1.3f).toInt()
        }
        if (delete != null) {
            (delete.layoutParams as LinearLayout.LayoutParams).apply { width = dp(44); height = dp(44); marginEnd = -dp(10) }
        } else {
            removeViewAt(childCount - 1) // 单选行不要箭头
        }
        contentDescription = getString(if (selected) R.string.appearance_font_cd_current else R.string.appearance_font_cd, title, subtitle)
    }
}

private fun SettingsActivity.deleteFont(name: String, title: String) {
    confirm(getString(R.string.appearance_delete_font_title, title), if (store.settings.value.terminal.font == name) getString(R.string.appearance_delete_font_in_use) else name, getString(R.string.common_delete), danger = true) {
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
    }.onFailure { toast(getString(R.string.appearance_no_picker)) }
}

/** 导入失败：[res] 是给人看的原因（字符串资源），在有 Context 的地方再取字。 */
private class ImportError(val res: Int) : IOException()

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
        toast(getString(R.string.appearance_imported_using, name.substringBeforeLast('.')))
    }.onFailure {
        toast(if (it is ImportError) getString(it.res) else getString(R.string.appearance_import_failed, it.message ?: it.javaClass.simpleName))
    }
    requestRender()
}

private fun SettingsActivity.importFontZip(uri: Uri) {
    ui.launch {
        val tmpZip = File(cacheDir, "font-import-${System.nanoTime()}.zip.tmp")
        val scan = withContext(Dispatchers.IO) {
            runCatching {
                val input = contentResolver.openInputStream(uri) ?: throw ImportError(R.string.appearance_err_read)
                input.use { ins -> copyBounded(ins, tmpZip, MAX_ZIP_BYTES, R.string.appearance_err_zip_large) }
                scanZipFonts(tmpZip).also {
                    if (it.isEmpty()) throw ImportError(R.string.appearance_err_zip_empty)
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
        .title(getString(R.string.appearance_pick_font_title))
        .message(resources.getQuantityString(R.plurals.appearance_pick_font_msg, entries.size, entries.size))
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
    sheet.buttons(Triple(getString(R.string.common_cancel), BtnStyle.TONAL) {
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
            val ze = zip.getEntry(entry.entryName) ?: throw ImportError(R.string.appearance_err_zip_missing)
            zip.getInputStream(ze).use { ins ->
                copyBounded(ins, tmp, MAX_FONT_BYTES, R.string.appearance_err_font_large)
            }
        }
    }
}

private fun SettingsActivity.copyFont(uri: Uri, display: String): String {
    val name = safeFontName(display) ?: throw ImportError(R.string.appearance_err_type)
    val dir = store.fontsDir.apply { mkdirs() }
    return validateAndSaveFont(dir, name) { tmp ->
        val input = contentResolver.openInputStream(uri) ?: throw ImportError(R.string.appearance_err_read)
        input.use { ins -> copyBounded(ins, tmp, MAX_FONT_BYTES, R.string.appearance_err_font_large) }
    }
}

private fun copyBounded(ins: InputStream, dst: File, maxBytes: Long, tooLargeMsg: Int) {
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
        runCatching { Font.Builder(tmp).build() }.getOrElse { throw ImportError(R.string.appearance_err_not_font) }
        val target = uniqueFile(dir, name)
        if (!tmp.renameTo(target)) throw ImportError(R.string.appearance_err_save)
        if (runCatching { Typeface.createFromFile(target) }.isFailure) {
            target.delete()
            throw ImportError(R.string.appearance_err_load)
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
