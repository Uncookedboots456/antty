package dev.antty.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import dev.antty.settings.Settings
import dev.antty.settings.SettingsStore
import java.io.File

/**
 * 界面配色，取自设计稿 v0.4「Tokyo Night × Miku」和 2026-12-08 的界面打磨稿（「配色（代码里的值）」便签）。
 * 默认主题 Tokyo Night（night），全应用只有一个强调色，出厂是 Miku #39C5BB（可以自定义或跟随主题）：
 * 主按钮、选中态、焦点、运行中。主按钮上的文字用 #1a1b26。
 *
 * 值跟着设置里的主题走（[apply]）。界面在创建时读这些值，换主题或强调色后 Activity 要重建（比较 [version]）。
 */
object Palette {
    @Volatile private var theme: Theme = Themes.NIGHT
    @Volatile private var accentMode: Settings.Accent = Settings.Accent.CUSTOM
    @Volatile private var accentColor: Int = Themes.MIKU
    @Volatile private var overrides: Map<String, Int> = emptyMap()
    @Volatile private var keys: KeyColors = Themes.NIGHT_KEYS

    /** 界面主题是 Liquid Glass：分组、按钮、弹层用玻璃材质（见 Glass.kt），底色类的颜色变成半透明 */
    @Volatile var GLASS: Boolean = false
        private set

    /** 每次配色真的变了就加一。Activity 记下建界面时的值，不一样了就 recreate()。 */
    @Volatile var version: Int = 0
        private set

    /** 按设置更新配色；和当前一样时什么也不做（不会白白触发重建）。 */
    @Synchronized
    fun apply(appearance: Settings.Appearance) {
        val t = Themes.byId(appearance.theme)
        val o = appearance.colors.mapNotNull { (k, v) -> Settings.parseHexColor(v)?.let { k to it } }.toMap()
        val a = Settings.parseHexColor(appearance.accentColor) ?: Themes.MIKU
        // 「最近使用」变了不算：界面上看不出来，不该触发重建
        val g = appearance.interfaceTheme == Settings.InterfaceTheme.LIQUID_GLASS
        if (t == theme && appearance.accent == accentMode && a == accentColor && o == overrides && g == GLASS) return
        GLASS = g
        theme = t
        accentMode = appearance.accent
        accentColor = a
        overrides = o
        keys = Themes.keyColors(t)
        version++
    }

    val current: Theme get() = theme
    val DARK: Boolean get() = theme.dark

    val SCREEN: Int get() = theme.screen
    val BAR: Int get() = theme.bar
    val TEXT: Int get() = onGlass(theme.text, 4.5)
    val TEXT_DIM: Int get() = onGlass(theme.textDim, 4.5)
    val TERMINAL_BG: Int get() = overrides["background"] ?: theme.terminalBg
    val TERMINAL_FG: Int get() = overrides["foreground"] ?: theme.terminalFg
    val KEY: Int get() = theme.bar
    val KEY_PRESSED: Int get() = theme.keyPressed
    val KEYBOARD_PANEL: Int get() = theme.terminalBg
    val CODE_BG: Int get() = theme.terminalBg

    /** 强调色：自定义的颜色（出厂 Miku），或跟随主题。 */
    val ACCENT: Int get() = if (accentMode == Settings.Accent.CUSTOM) accentColor else theme.accent
    /** 强调色的深底（选中的标签、记住范围、锁定的修饰键）。night + Miku 用设计稿给的 #1F3B40。 */
    val ACCENT_SOFT: Int get() =
        if (theme == Themes.NIGHT && ACCENT == Themes.MIKU) 0xFF1F3B40.toInt()
        else Themes.blend(theme.screen, ACCENT, if (theme.dark) 0.2f else 0.25f)
    val PRIMARY: Int get() = ACCENT
    /** 主按钮上的字：Miku 上照设计稿用 #1a1b26；其他强调色在 #1a1b26 和白字里挑对比度高的。 */
    val ON_PRIMARY: Int get() = onFill(ACCENT)

    /**
     * 强调色当前景用（文字、图标、描边、选中圈、光标）。深色主题就是 [ACCENT]；
     * 浅色主题上 Miku 太浅（对比度不到 2:1），往深里混到在面板、页面和终端底色上都 ≥ 4.5:1。
     * 按钮、分段控件、开关轨道这类填充仍用 [ACCENT]。
     */
    val ACCENT_FG: Int get() =
        onGlass(Themes.readable(ACCENT, listOf(theme.bar, theme.screen, TERMINAL_BG), 4.5, dark = theme.dark), 3.0)

    /** 语义色：危险 / 高风险，终端提示行。 */
    val DANGER: Int get() = onGlass(theme.danger, 3.0)
    /** 危险色按钮上的字：按危险色自己的亮度选深浅（不能跟着强调色走）。 */
    val ON_DANGER: Int get() = onFill(DANGER)

    /** 填充色上的文字：深色字（默认 #1a1b26）和白字里挑对比度高的那个。 */
    private fun onFill(fill: Int, dark: Int = 0xFF1A1B26.toInt()): Int {
        val light = 0xFFFFFFFF.toInt()
        return if (Themes.contrast(dark, fill) >= Themes.contrast(light, fill)) dark else light
    }
    val PROMPT: Int get() = theme.prompt

    /** 终端 16 色（主题原版 + 用户覆盖）。 */
    val ANSI: IntArray get() = IntArray(16) { overrides["color$it"] ?: theme.ansi[it] }
    /** 终端光标：用户覆盖，否则用主题自己的光标色（不强制 Miku，2026-12-06 用户定）。 */
    val CURSOR: Int get() = overrides["cursor"] ?: theme.cursor

    // ---- 内置键盘（打磨稿 01b，参考 xime）：键盘底仍是 [KEYBOARD_PANEL] ----

    /** 字母、数字键的色块（night #2A2E42）。 */
    val KEY_CAP: Int get() = keys.cap
    /** 符号行的色块，比字母键稍暗（night #222536）。 */
    val KEY_SYMBOL: Int get() = keys.symbol
    /** 键帽下沿 2dp 的阴影（night #0B0B10）。 */
    val KEY_SHADOW: Int get() = keys.shadow
    /** 键上的字（night #E1E6FA）。 */
    val KEY_TEXT: Int get() = keys.text
    /** 提示字，如「空格」（night #8C95BE）。 */
    val KEY_HINT: Int get() = keys.hint
    /** 工具行的字（night #9AA5CE）。 */
    val KEY_TOOL_TEXT: Int get() = keys.toolText
    /** 功能键（⇧ ⌫ ⇥ ↵，强调色实底）的阴影：强调色压暗，Miku 上正好是设计稿的 #1F6E68。 */
    val KEY_FN_SHADOW: Int get() = Themes.blend(ACCENT, 0xFF000000.toInt(), 0.44f)
    /** 强调色实底的键和按键预览上的字：Miku 上照设计稿用 #14151E，其他强调色挑看得清的。 */
    val ON_ACCENT_KEY: Int get() = onFill(ACCENT, dark = 0xFF14151E.toInt())

    // ---- 界面 v1.0（2026-12-12 重设计，画布「antty 界面重设计」的「00 设计规范」）----
    // 层次靠明度、不靠描边：SCREEN → RAISED（分组）→ OVERLAY（浮层），终端是 TERMINAL_BG。
    // 每个值都由主题字段推出，12 个主题通用。

    private const val WHITE = 0xFFFFFFFF.toInt()

    /** 分组、卡片、输入框：深色主题取页面和面板的中间（night 照设计稿 #1F2335），浅色主题面板往白里混一半。 */
    val RAISED: Int get() = when {
        theme == Themes.NIGHT -> 0xFF1F2335.toInt()
        theme.dark -> Themes.blend(theme.screen, theme.bar, 0.5f)
        else -> Themes.blend(theme.bar, WHITE, 0.5f)
    }
    /** 浮层：批准卡片、面板、选单、对话框。 */
    val OVERLAY: Int get() = if (theme.dark) theme.bar else Themes.blend(theme.bar, WHITE, 0.8f)
    /** 图标底、组内分隔线、标签底。 */
    val FILL: Int get() = if (GLASS) veil(0x1A) else theme.divider
    /** 次要按钮、滑条轨道、修饰键（night #353A50）。 */
    val FILL_2: Int get() = if (GLASS) GLASS_FILL else Themes.blend(theme.bar, theme.text, if (theme.dark) 0.12f else 0.1f)
    /** 只给没选中的复选框、单选框画圈。 */
    val STROKE: Int get() = if (GLASS) veil(0x59) else theme.barBorder
    /** 注释、占位、「还没做」：次要文字往页面底色收一点，再保证在页面、分组、浮层上都 ≥ 4.5:1。 */
    val TEXT_3: Int get() =
        Themes.readable(Themes.blend(theme.textDim, theme.screen, 0.15f), listOf(theme.screen, RAISED, OVERLAY) + if (GLASS) glassGrounds else emptyList(), 4.5, theme.dark)
    /** 强调色的淡底（分组里的标签、图标底、选中的工具键）：画在 [base] 上。 */
    fun accentTint(base: Int = RAISED): Int = if (GLASS) (ACCENT and 0xFFFFFF) or (0x33 shl 24) else Themes.blend(base, ACCENT, if (theme.dark) 0.16f else 0.2f)
    /** 危险色的淡底（高风险标签、图标底、危险提示条）。 */
    fun dangerTint(base: Int = RAISED, amount: Float = 0.14f): Int =
        if (GLASS) (DANGER and 0xFFFFFF) or ((amount * 1.4f * 255).toInt().coerceAtMost(255) shl 24) else Themes.blend(base, DANGER, amount)
    /** 内置键盘的修饰键（⇧ ⌫ ⇥）：比字母键亮一档的中性色，只有 ↵ 用强调色。 */
    val KEY_MOD: Int get() = Themes.blend(KEY_CAP, KEY_TEXT, if (theme.dark) 0.08f else 0.12f)
    /** 玻璃上的次要底（按钮、当前标签）：半透明的字色，深浅主题都看得出。 */
    val GLASS_FILL: Int get() = veil(0x26)
    private fun veil(a: Int) = (theme.text and 0xFFFFFF) or (a shl 24)
    /** 玻璃片里掺的底色：上面的字靠它 */
    val GLASS_VEIL: Int get() = if (theme.dark) (theme.screen and 0xFFFFFF) or (0x70 shl 24) else 0x8CFFFFFF.toInt()
    /** 彩色底图上最亮（浅色主题最深）的几处，直接写在底图上的字按它们保证对比度 */
    internal val glassGrounds: List<Int> get() = listOf(ACCENT, ANSI[4], ANSI[5]).map { Themes.blend(TERMINAL_BG, it, GlassBackdrop.STRENGTH * 0.75f) }
    /** Liquid Glass 时把字色往亮（浅色主题往暗）推到在底图上看得清 */
    private fun onGlass(c: Int, min: Double): Int = if (GLASS) Themes.readable(c, glassGrounds, min, theme.dark) else c
    /** 按下时的水波纹颜色。 */
    val RIPPLE: Int get() = Themes.blend(RAISED, theme.text, 0.14f)
}

/**
 * 界面字体（设计规范 v1.0）：系统无衬线，只用 400 / 500 / 600 三个字重。
 * 页面标题 600，分组标题和强调的标签 500，其余 400。
 */
object UiType {
    @Volatile private var cache = HashMap<Int, Typeface>()

    fun weight(w: Int): Typeface = cache[w] ?: Typeface.create(Typeface.DEFAULT, w, false).also {
        cache = HashMap(cache).apply { put(w, it) }
    }

    val REGULAR: Typeface get() = weight(400)
    val MEDIUM: Typeface get() = weight(500)
    val SEMIBOLD: Typeface get() = weight(600)
}

/**
 * 终端用自带的 JetBrains Mono（设计稿指定，OFL-1.1，见 NOTICE）；内置键盘的键名用自带的 Roboto 粗体（打磨稿 01b）。
 * 不用系统 monospace：有的系统（比如开了全局粗体）会把它加粗，小写 l、i 糊成方块。
 * 从文件加载的字体不受系统字重调整影响。
 */
object Fonts {
    @Volatile private var regular: Typeface? = null
    @Volatile private var bold: Typeface? = null
    @Volatile private var keys: Typeface? = null

    fun mono(context: Context): Typeface =
        regular ?: load(context, "fonts/JetBrainsMono-Regular.ttf", Typeface.MONOSPACE).also { regular = it }

    fun monoBold(context: Context): Typeface =
        bold ?: load(context, "fonts/JetBrainsMono-Bold.ttf", Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)).also { bold = it }

    /** 内置键盘的键名：自带的 Roboto Bold（OFL-1.1，见 NOTICE），不跟终端字体走。读不到时退回系统无衬线粗体。 */
    fun keyboard(context: Context): Typeface =
        keys ?: load(context, "fonts/Roboto-Bold.ttf", Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)).also { keys = it }

    /** 内置的终端字体（设置值 → 显示名、资源文件）。产物由 tools/fonts/build-fonts.sh 生成，来源和许可见 NOTICE。 */
    enum class Builtin(val id: String, val label: String, val regular: String, val bold: String) {
        JETBRAINS_MONO(Settings.FONT_BUILTIN, "JetBrains Mono", "fonts/JetBrainsMono-Regular.ttf", "fonts/JetBrainsMono-Bold.ttf"),
        MAPLE_MONO(Settings.FONT_MAPLE, "Maple Mono", "fonts/MapleMono-Regular.ttf", "fonts/MapleMono-Bold.ttf"),
        OPENMONO(Settings.FONT_OPENMONO, "OpenMono", "fonts/OpenMono-Regular.ttf", "fonts/OpenMono-Bold.ttf");

        companion object {
            fun of(id: String): Builtin? = entries.firstOrNull { it.id == id }
        }
    }

    /** Nerd Fonts 的纯图标字体：排在每个终端字体后面（内置和导入的都是），提示符里的图标才不是方块 */
    private const val SYMBOLS = "fonts/SymbolsNerdFontMono-Regular.ttf"

    /** 建好的终端字体：键（内置 id 或 文件路径:修改时间）→ 常规、粗体。字体页每行用自己的字体写名字，所以留几份 */
    private val terminalCache = object : LinkedHashMap<String, Pair<Typeface, Typeface>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Typeface, Typeface>>) = size > 6
    }
    @Volatile private var symbols: Font? = null

    /**
     * 终端字体（设置里的 terminal.font）：内置的三款之一，或导入到 files/fonts/ 的文件；
     * 回退顺序是 它 → Nerd 图标 → 系统（CJK、emoji…）。导入的文件不存在或读不了时退回 JetBrains Mono。键盘不跟它走（见 [keyboard]）。
     */
    fun terminal(context: Context, store: SettingsStore, name: String): Typeface = terminalPair(context, store, name).first

    /** 终端字体的粗体：内置字体用自带的粗体文件，导入的字体由系统合成 */
    fun terminalBold(context: Context, store: SettingsStore, name: String): Typeface = terminalPair(context, store, name).second

    /** 设置值对应的显示名（导入的字体是文件名去掉扩展名；文件没了显示 JetBrains Mono） */
    fun terminalLabel(store: SettingsStore, name: String): String =
        Builtin.of(name)?.label ?: store.fontFile(name)?.let { name.substringBeforeLast('.') } ?: Builtin.JETBRAINS_MONO.label

    private fun terminalPair(context: Context, store: SettingsStore, name: String): Pair<Typeface, Typeface> {
        val file = if (Builtin.of(name) == null) store.fontFile(name) else null
        val builtin = Builtin.of(name) ?: if (file == null) Builtin.JETBRAINS_MONO else null
        val key = builtin?.id ?: (file!!.path + ":" + file.lastModified())
        synchronized(terminalCache) { terminalCache[key] }?.let { return it }
        val pair = runCatching { buildTerminal(context, builtin, file) }.getOrNull()
            ?: runCatching { buildTerminal(context, Builtin.JETBRAINS_MONO, null) }.getOrNull()
            ?: (mono(context) to monoBold(context))
        synchronized(terminalCache) { terminalCache[key] = pair }
        return pair
    }

    private fun buildTerminal(context: Context, builtin: Builtin?, file: File?): Pair<Typeface, Typeface> {
        val am = context.assets
        val family = if (builtin != null) {
            FontFamily.Builder(Font.Builder(am, builtin.regular).setWeight(400).build())
                .addFont(Font.Builder(am, builtin.bold).setWeight(700).build()).build()
        } else {
            FontFamily.Builder(Font.Builder(file!!).build()).build()
        }
        val icons = symbols ?: Font.Builder(am, SYMBOLS).build().also { symbols = it }
        val symbols = FontFamily.Builder(icons).build()
        fun build(weight: Int) = Typeface.CustomFallbackBuilder(family)
            .addCustomFallback(symbols)
            .setSystemFallback("monospace")
            .setStyle(FontStyle(weight, FontStyle.FONT_SLANT_UPRIGHT))
            .build()
        return build(FontStyle.FONT_WEIGHT_NORMAL) to build(FontStyle.FONT_WEIGHT_BOLD)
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
