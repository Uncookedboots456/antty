package dev.antty.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import dev.antty.settings.Settings
import dev.antty.settings.SettingsStore

/**
 * 界面配色，取自设计稿 v0.4「Tokyo Night × Miku」（画布右侧「配色 v0.4」便签，01 / 01b / 04 屏）。
 * 默认主题 Tokyo Night（night），全应用只有一个强调色 Miku #39C5BB：
 * 主按钮、选中态、光标、焦点、运行中状态点。主按钮上的文字用 #1a1b26。
 *
 * 值跟着设置里的主题走（[apply]）。界面在创建时读这些值，换主题后 Activity 要重建（比较 [version]）。
 */
object Palette {
    @Volatile private var theme: Theme = Themes.NIGHT
    @Volatile private var accentMode: Settings.Accent = Settings.Accent.MIKU
    @Volatile private var overrides: Map<String, Int> = emptyMap()

    /** 每次配色真的变了就加一。Activity 记下建界面时的值，不一样了就 recreate()。 */
    @Volatile var version: Int = 0
        private set

    /** 按设置更新配色；和当前一样时什么也不做（不会白白触发重建）。 */
    @Synchronized
    fun apply(appearance: Settings.Appearance) {
        val t = Themes.byId(appearance.theme)
        val o = appearance.colors.mapNotNull { (k, v) -> Settings.parseHexColor(v)?.let { k to it } }.toMap()
        if (t == theme && appearance.accent == accentMode && o == overrides) return
        theme = t
        accentMode = appearance.accent
        overrides = o
        version++
    }

    val current: Theme get() = theme
    val DARK: Boolean get() = theme.dark

    val SCREEN: Int get() = theme.screen
    val BAR: Int get() = theme.bar
    val BAR_BORDER: Int get() = theme.barBorder
    val DIVIDER: Int get() = theme.divider
    val TEXT: Int get() = theme.text
    val TEXT_DIM: Int get() = theme.textDim
    val CHIP_BORDER: Int get() = theme.barBorder
    val TERMINAL_BG: Int get() = overrides["background"] ?: theme.terminalBg
    val TERMINAL_FG: Int get() = overrides["foreground"] ?: theme.terminalFg
    val KEY: Int get() = theme.bar
    val KEY_BORDER: Int get() = theme.outline
    val KEY_SPECIAL: Int get() = theme.keySpecial
    val KEY_PRESSED: Int get() = theme.keyPressed
    val KEYBOARD_PANEL: Int get() = theme.terminalBg
    val CODE_BG: Int get() = theme.terminalBg
    val OUTLINE: Int get() = theme.outline

    /** 强调色：Miku，或跟随主题。 */
    val ACCENT: Int get() = if (accentMode == Settings.Accent.MIKU) Themes.MIKU else theme.accent
    /** 强调色的深底（选中的标签、记住范围、锁定的修饰键）。night + Miku 用设计稿给的 #1F3B40。 */
    val ACCENT_SOFT: Int get() =
        if (theme == Themes.NIGHT && accentMode == Settings.Accent.MIKU) 0xFF1F3B40.toInt()
        else Themes.blend(theme.screen, ACCENT, if (theme.dark) 0.2f else 0.25f)
    val PRIMARY: Int get() = ACCENT
    /** 主按钮上的字：Miku 上照设计稿用 #1a1b26；其他强调色按亮度选深浅。 */
    val ON_PRIMARY: Int get() = if (Themes.luminance(ACCENT) > 0.3) 0xFF1A1B26.toInt() else 0xFFFFFFFF.toInt()

    /**
     * 强调色当前景用（文字、图标、描边、选中圈、光标）。深色主题就是 [ACCENT]；
     * 浅色主题上 Miku 太浅（对比度不到 2:1），往深里混到在面板、页面和终端底色上都 ≥ 4.5:1。
     * 按钮、分段控件、开关轨道这类填充仍用 [ACCENT]。
     */
    val ACCENT_FG: Int get() =
        if (theme.dark) ACCENT else Themes.readable(ACCENT, listOf(theme.bar, theme.screen, TERMINAL_BG), 4.5, dark = false)

    /** 语义色：危险 / 高风险，终端提示行。 */
    val DANGER: Int get() = theme.danger
    /** 危险色按钮上的字：按危险色自己的亮度选深浅（不能跟着强调色走）。 */
    val ON_DANGER: Int get() = onFill(DANGER)

    /** 填充色上的文字：深色字和白字里挑对比度高的那个。 */
    private fun onFill(fill: Int): Int {
        val dark = 0xFF1A1B26.toInt(); val light = 0xFFFFFFFF.toInt()
        return if (Themes.contrast(dark, fill) >= Themes.contrast(light, fill)) dark else light
    }
    val PROMPT: Int get() = theme.prompt

    /** 终端 16 色（主题原版 + 用户覆盖）。 */
    val ANSI: IntArray get() = IntArray(16) { overrides["color$it"] ?: theme.ansi[it] }
    /** 终端光标：用户覆盖，否则用主题自己的光标色（不强制 Miku，2026-12-06 用户定）。 */
    val CURSOR: Int get() = overrides["cursor"] ?: theme.cursor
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

    @Volatile private var imported: Pair<String, Typeface>? = null

    /**
     * 终端字体（设置里的 terminal.font）：自带的 JetBrains Mono，或导入到 files/fonts/ 的文件。
     * 导入的文件不存在或读不了时退回自带字体。键盘始终用自带字体。
     */
    fun terminal(context: Context, store: SettingsStore, name: String): Typeface {
        val file = store.fontFile(name) ?: return mono(context)
        imported?.let { (key, tf) -> if (key == file.path + ":" + file.lastModified()) return tf }
        val tf = runCatching { Typeface.createFromFile(file) }.getOrNull() ?: return mono(context)
        imported = file.path + ":" + file.lastModified() to tf
        return tf
    }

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
