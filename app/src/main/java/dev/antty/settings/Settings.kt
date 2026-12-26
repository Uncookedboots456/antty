package dev.antty.settings

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNames

/**
 * 用户设置（设计稿 08 设置首页：所有设置都能落到配置文件）。纯 Kotlin，有单元测试。
 *
 * 这份是**普通设置**：外观、终端、键盘、会话守护。它存在 `files/config/settings.json`，
 * 同时绑进环境里的 `~/.config/antty/settings.json`，人可以在终端里用 vi 改，改完 App 自动重新读。
 * Agent 也能改它，所以这里**不放任何和审批有关的项**：那些在 [BridgeConfig]，只存在 App 私有目录，
 * 只能在设置界面里改（安全底线 2：没有绕过审批的路径）。
 *
 * 读的时候宽松（未知字段忽略、超出范围的值夹回去、坏颜色丢掉），写的时候带上所有默认值，方便人照着改。
 */
@Serializable
data class Settings(
    val terminal: Terminal = Terminal(),
    val appearance: Appearance = Appearance(),
    val keyboard: Keyboard = Keyboard(),
    val session: Session = Session(),
) {
    @Serializable
    data class Terminal(
        /** 回滚行数，新开的会话生效（Termux 的上下限 100..50000）。 */
        val scrollbackRows: Int = 5000,
        /** 终端字号，单位 dp，不跟系统字体缩放走。双指缩放也会改它。 */
        val fontSize: Int = 11,
        /** 终端字体：`builtin` 是自带的 JetBrains Mono，否则是导入到 files/fonts/ 里的文件名。 */
        val font: String = FONT_BUILTIN,
        /** 光标形状，默认 auto（跟程序走），见 [CursorStyle]。光标由 App 自己画（ui/TerminalCursor）。 */
        val cursorStyle: CursorStyle = CursorStyle.AUTO,
        /** 光标闪烁：平滑渐隐渐现（照 Tern），打字时常亮。 */
        val cursorBlink: Boolean = true,
        /** 闪烁速度：一个完整闪烁周期的毫秒数，[BLINK_PERIOD_MIN]..[BLINK_PERIOD_MAX]，设置页是连续滑条（步长 100ms）。 */
        val cursorBlinkPeriodMs: Int = BLINK_PERIOD_DEFAULT,
        /** 移动动画（只对新引擎有效）：光标平滑滑过去；关掉直接跳到位。 */
        val cursorAnimation: Boolean = true,
        /** 拖尾（只对新引擎有效）：前导角快、拖尾角慢，光标被拉长。 */
        val cursorTrail: Boolean = true,
        /** 拖尾长度 0..100（%）。 */
        val cursorTrailLength: Int = 60,
        /** 光标特效（只对新引擎有效）：彩虹、脉冲。只改颜色和节奏，光晕另由 [cursorGlow] 调。 */
        val cursorEffect: CursorEffect = CursorEffect.NONE,
        /** 光晕强度 0..100（只对新引擎有效），0 是关（默认）。 */
        val cursorGlow: Int = 0,
        /**
         * 真彩色：新开的会话设 `COLORTERM=truecolor`，告诉程序可以用 24 位颜色。
         * 关掉后程序会退回 256 色。只对新会话生效。
         */
        val trueColor: Boolean = true,
        /**
         * 终端引擎：`new`（libghostty-vt + GLES 3，2026-12-21 起默认）或 `classic`（Termux）。只对新开的会话生效。
         * 新引擎起不来时 MainActivity 回退到经典。已有的 settings.json 里写着 classic 的保持不变。
         */
        val engine: Engine = Engine.NEW,
        /**
         * 终端大小：`auto` 跟随屏幕（默认），`80x24` 这样的「列x行」是固定。固定后转屏、弹键盘、改字号都不通知程序改尺寸，
         * 屏幕放不下就缩小或移动着看。只对新引擎有效。
         */
        val size: String = SIZE_AUTO,
        /** [size] 管谁：只当新会话的默认值，还是所有会话都用它。主屏上改大小时，前者只改当前会话。 */
        val sizeScope: SizeScope = SizeScope.SESSION,
        /** 跟随屏幕时，全屏程序（vim、yazi 这类）至少要有几列：字号太大放不下就自动用小一点的字，0 是不管。只对新引擎有效。 */
        val fullscreenCols: Int = FULLSCREEN_COLS_DEFAULT,
        /** 双指捏合做什么（新引擎）。已经点开放大时，捏合总是调放大倍数。 */
        val pinch: Pinch = Pinch.ZOOM_FIXED,
        /** 画面比屏幕大时，单指拖动做什么（新引擎）。双指拖动总是移动画面。 */
        val zoomDrag: ZoomDrag = ZoomDrag.PAN,
    ) {
        /** 固定的大小，null 是跟随屏幕 */
        val gridSize: GridSize? get() = GridSize.parse(size)
    }

    @Serializable
    enum class SizeScope {
        @SerialName("session") SESSION,
        @SerialName("all") ALL,
    }

    /** `font`：调字号；`zoom-fixed`：终端大小固定时放大画面，否则调字号；`zoom`：总是放大画面。 */
    @Serializable
    enum class Pinch {
        @SerialName("font") FONT,
        @SerialName("zoom-fixed") ZOOM_FIXED,
        @SerialName("zoom") ZOOM,
    }

    /** `pan`：先移动画面，到边了再滚动内容；`scroll`：上下总是滚动内容。 */
    @Serializable
    enum class ZoomDrag {
        @SerialName("pan") PAN,
        @SerialName("scroll") SCROLL,
    }

    /** 终端引擎（新旧并存期间由用户在设置里切换，新开的会话生效）。 */
    @Serializable
    enum class Engine {
        @SerialName("classic") CLASSIC,
        @SerialName("new") NEW,
    }

    /**
     * 光标形状（参考 Tern 的 Shape 设置）。
     * - auto：终端里默认是块，程序可以自己换（DECSCUSR）：shell 在提示符处要竖线，Vim 按模式切换。
     * - block：实心块，块里的字反色重画；soft：半透明块加细描边，字照常可见；
     *   bar：竖线；underline：下划线。固定形状时忽略程序的要求。
     */
    @Serializable
    enum class CursorStyle {
        @SerialName("auto") AUTO,
        @SerialName("block") BLOCK,
        @SerialName("soft") SOFT,
        @SerialName("bar") BAR,
        @SerialName("underline") UNDERLINE,
    }

    /** 光标特效（新引擎）。早先的 `neon`（霓虹）改成了独立的光晕强度 [Terminal.cursorGlow]，旧值读成 none。 */
    @Serializable
    enum class CursorEffect {
        @SerialName("none") NONE,
        @SerialName("rainbow") RAINBOW,
        @SerialName("pulse") PULSE,
    }

    @Serializable
    data class Appearance(
        /** 界面主题：主屏用什么材质。和配色主题 [theme] 是两回事。 */
        val interfaceTheme: InterfaceTheme = InterfaceTheme.CLASSIC,
        /** 主题编号，见 [dev.antty.ui.Themes.ALL]：night（默认）、storm、moon、Tern 的材质系列和浅色主题。 */
        val theme: String = "night",
        /** 强调色：`custom`（默认，用 [accentColor]，出厂是 Miku #39C5BB）或 `theme`（跟随主题）。 */
        val accent: Accent = Accent.CUSTOM,
        /** 自定义强调色 `#rrggbb`，[accent] 是 `custom` 时用。不合法时回到 Miku。 */
        val accentColor: String = DEFAULT_ACCENT_COLOR,
        /**
         * 取色器里「最近使用（保留 8 个）」：最新的在前，去重，最多 [ACCENT_HISTORY_MAX] 个。
         * 出厂是设计稿上的 8 个颜色（Miku 和 Tokyo Night 的几种强调色）。
         */
        val accentHistory: List<String> = DEFAULT_ACCENT_HISTORY,
        /**
         * 终端颜色的逐项覆盖，键是 color0..color15、background、foreground、cursor，值是 #RRGGBB。
         * 不认识的键和不合法的颜色在 [normalized] 里丢掉。
         */
        val colors: Map<String, String> = emptyMap(),
        /** 终端背景图 */
        val terminalImage: TerminalImage = TerminalImage(),
        /** 圣诞彩蛋，12 月 18 日到 1 月 2 日：打开 App 时飘雪，新会话打印红鼻子驯鹿 */
        val holidaySnow: Boolean = true,
        /** 飘的是什么 */
        val snowStyle: SnowStyle = SnowStyle.FLAKES,
        /** 输入第一个字符就停；关掉就一直飘 */
        val snowStopsOnInput: Boolean = true,
        /** 界面语言：`system`（默认，跟随系统）、`en`、`zh-Hans`、`zh-Hant`；别的值读成 `system`。 */
        val language: String = LANGUAGE_SYSTEM,
    )

    /** `flakes`：雪花（默认）；`emoji`：圣诞树、礼物这些；`ascii`：字符画的星星、花环、圣诞老人。 */
    @Serializable
    enum class SnowStyle {
        @SerialName("flakes") FLAKES,
        @SerialName("emoji") EMOJI,
        @SerialName("ascii") ASCII,
    }

    /** 终端背景图怎么铺。图本身在 App 私有目录里（[SettingsStore.imageFile]），这里没有路径：环境里的程序能改这份文件。 */
    @Serializable
    data class TerminalImage(
        val enabled: Boolean = false,
        val fit: ImageFit = ImageFit.FILL,
        /** 图的不透明度 0..100（%），剩下的是终端底色 */
        val opacity: Int = IMAGE_OPACITY_DEFAULT,
        /** 模糊 0..100，0 是不糊 */
        val blur: Int = 0,
    )

    /** `fill`：铺满，多出来的裁掉（默认）；`fit`：整张看得见，两边留底色；`stretch`：拉伸到铺满，会变形。 */
    @Serializable
    enum class ImageFit {
        @SerialName("fill") FILL,
        @SerialName("fit") FIT,
        @SerialName("stretch") STRETCH,
    }

    /** `classic`（默认）；`liquid-glass`：顶栏、批准卡片、输入行是玻璃，只在新终端引擎的会话上生效。 */
    @Serializable
    enum class InterfaceTheme {
        @SerialName("classic") CLASSIC,
        @SerialName("liquid-glass") LIQUID_GLASS,
    }

    /**
     * 强调色模式（设计稿 04a：分段控件「自定义 / 跟随主题」）。
     * 旧版本写的 `miku` 读成 [CUSTOM]（出厂的自定义颜色就是 Miku），写出时用新名字。
     */
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    enum class Accent {
        @SerialName("custom") @JsonNames("miku") CUSTOM,
        @SerialName("theme") THEME;

        companion object {
            /** 旧名字。自定义颜色的出厂值就是 Miku。 */
            @Deprecated("Accent is now custom / theme", ReplaceWith("Settings.Accent.CUSTOM"))
            val MIKU: Accent get() = CUSTOM
        }
    }

    @Serializable
    data class Keyboard(
        /** 键盘布局：编程（QWERTY）、紧凑（暂未开放）、实体键盘（仅功能键行）。 */
        val layout: KeyboardLayout = KeyboardLayout.QWERTY,
        /** 接入蓝牙 / USB / 平板实体键盘时自动切换为实体键盘模式。 */
        val autoPhysicalKeyboard: Boolean = true,
        /** 实体键盘 CapsLock 映射：保持不变 / Ctrl / Esc。 */
        val capsLockAction: CapsLockAction = CapsLockAction.NONE,
        /** 实体键盘 Meta / Win 键处理：透传 Super / 映射为 Alt / 忽略。 */
        val metaKeyMode: MetaKeyMode = MetaKeyMode.SUPER,
        /** 右 Alt 作为 AltGr 组合输入特殊字符（欧洲等布局）。 */
        val rightAltAsAltGr: Boolean = true,
        /** 系统返回键（Back）映射为终端 Esc。 */
        val backAsEscape: Boolean = false,
        /** 启用平板外接键盘快捷键（复制粘贴、缩放、切标签等）。 */
        val appShortcuts: Boolean = true,
        /** 默认屏蔽系统输入法（设计决定）：聚焦终端时不弹系统键盘，打字走内置键盘和实体键盘。 */
        val blockSystemIme: Boolean = true,
        /** 内置键盘按键振动。 */
        val haptics: Boolean = true,
        /** 打开 App 时展开内置键盘（默认收起，输出区占满）。 */
        val showOnStart: Boolean = false,
        /** 按键预览：按下时在键上方浮出 T 形气泡，显示实际发出的字符或组合（a、A、^C、M-x）。 */
        val keyPreview: Boolean = true,
        /** 内置键盘上方的「输入法」按钮（收起时浮在终端右下角，点它展开成输入法输入行）。 */
        val imeButton: ImeButton = ImeButton(),
    )

    /**
     * 「输入法」按钮的样子（2026-12-21 用户要求可调）。数值读的时候再夹到范围里（[sizeDpClamped]、[radiusClamped]），
     * 人手改坏了也不崩。
     */
    @Serializable
    data class ImeButton(
        val icon: ImeIcon = ImeIcon.GLOBE,
        val color: ImeColor = ImeColor.ACCENT,
        /** 边长，dp（[SIZE_MIN]..[SIZE_MAX]） */
        val sizeDp: Int = 44,
        /** 圆角，占边长的百分比（0..50，50 是圆） */
        val radius: Int = 30,
        val corner: CornerCurve = CornerCurve.SMOOTH,
    ) {
        val sizeDpClamped: Int get() = sizeDp.coerceIn(SIZE_MIN, SIZE_MAX)
        val radiusClamped: Int get() = radius.coerceIn(0, 50)

        companion object {
            const val SIZE_MIN = 32
            const val SIZE_MAX = 64
        }
    }

    @Serializable
    enum class ImeIcon {
        @SerialName("globe") GLOBE,
        @SerialName("keyboard") KEYBOARD,
    }

    /** 按钮颜色：强调色实底（默认）/ 中性（分组底色） */
    @Serializable
    enum class ImeColor {
        @SerialName("accent") ACCENT,
        @SerialName("neutral") NEUTRAL,
    }

    /** 转角曲线：圆弧（四分之一圆）/ 平滑（连续曲率，像超椭圆） */
    @Serializable
    enum class CornerCurve {
        @SerialName("circular") CIRCULAR,
        @SerialName("smooth") SMOOTH,
    }

    /** 键盘布局。 */
    @Serializable
    enum class KeyboardLayout {
        @SerialName("qwerty") QWERTY,
        @SerialName("compact") COMPACT,
        @SerialName("physical") PHYSICAL,
    }

    /** 实体键盘 CapsLock 映射。 */
    @Serializable
    enum class CapsLockAction {
        @SerialName("none") NONE,
        @SerialName("ctrl") CTRL,
        @SerialName("esc") ESC,
    }

    /** 实体键盘 Meta / Win 键处理方式。 */
    @Serializable
    enum class MetaKeyMode {
        @SerialName("super") SUPER,
        @SerialName("alt") ALT,
        @SerialName("ignore") IGNORE,
    }

    @Serializable
    data class Session(
        /** 关闭界面后会话继续运行（会话守护）。关掉的话，退出主屏时结束所有会话。 */
        val keepRunning: Boolean = true,
        /** 「+」点按开的默认环境（files/envs 下的 id）。不在了就退回内置的 debian（见 EnvStore.defaultEnv）。 */
        val defaultEnv: String = "debian",
    )

    /** 把超出范围的值夹回去，丢掉不认识的颜色键和不合法的颜色。读进来之后、写出去之前都会调用。 */
    fun normalized(): Settings = copy(
        terminal = terminal.copy(
            scrollbackRows = terminal.scrollbackRows.coerceIn(SCROLLBACK_MIN, SCROLLBACK_MAX),
            fontSize = terminal.fontSize.coerceIn(FONT_SIZE_MIN, FONT_SIZE_MAX),
            font = terminal.font.takeIf { isSafeFontName(it) } ?: FONT_BUILTIN,
            cursorBlinkPeriodMs = terminal.cursorBlinkPeriodMs.coerceIn(BLINK_PERIOD_MIN, BLINK_PERIOD_MAX),
            cursorTrailLength = terminal.cursorTrailLength.coerceIn(0, 100),
            cursorGlow = terminal.cursorGlow.coerceIn(0, 100),
            size = terminal.gridSize?.toString() ?: SIZE_AUTO,
            fullscreenCols = terminal.fullscreenCols.let { if (it <= 0) 0 else it.coerceIn(FULLSCREEN_COLS_MIN, FULLSCREEN_COLS_MAX) },
        ),
        appearance = appearance.copy(
            accentColor = normalizeHexColor(appearance.accentColor) ?: DEFAULT_ACCENT_COLOR,
            accentHistory = normalizeAccentHistory(appearance.accentHistory),
            language = appearance.language.takeIf { it in LANGUAGES } ?: LANGUAGE_SYSTEM,
            colors = appearance.colors
                .filterKeys { it in COLOR_KEYS }
                .mapNotNull { (k, v) -> parseHexColor(v)?.let { k to formatHexColor(it) } }
                .toMap(),
            terminalImage = appearance.terminalImage.copy(
                opacity = appearance.terminalImage.opacity.coerceIn(0, 100),
                blur = appearance.terminalImage.blur.coerceIn(0, 100),
            ),
        ),
        session = session.copy(defaultEnv = session.defaultEnv.takeIf { ENV_ID.matches(it) } ?: "debian"),
    )

    companion object {
        /** 环境 id 的样子（和 SandboxDirs.isValidId 一致）。 */
        private val ENV_ID = Regex("[a-z0-9][a-z0-9-]{0,31}")
        const val LANGUAGE_SYSTEM = "system"
        const val SIZE_AUTO = "auto"
        /** 默认字号在手机竖屏上差不多就是这么多列：大字号时不会比它放得更少 */
        const val FULLSCREEN_COLS_DEFAULT = 50
        const val FULLSCREEN_COLS_MIN = 30
        const val FULLSCREEN_COLS_MAX = 100
        val LANGUAGES = setOf(LANGUAGE_SYSTEM, "en", "zh-Hans", "zh-Hant")
        /** 内置字体（2026-12-21 加 Maple Mono、OpenMono）：`builtin` 是 JetBrains Mono，沿用旧值，老配置不用改 */
        const val FONT_BUILTIN = "builtin"
        const val FONT_MAPLE = "builtin:maple-mono"
        const val FONT_OPENMONO = "builtin:openmono"
        val BUILTIN_FONTS = listOf(FONT_BUILTIN, FONT_MAPLE, FONT_OPENMONO)
        fun isBuiltinFont(name: String) = name in BUILTIN_FONTS
        /** 背景图默认的不透明度：看得出是什么图，字也还清楚 */
        const val IMAGE_OPACITY_DEFAULT = 35
        const val SCROLLBACK_MIN = 100
        const val SCROLLBACK_MAX = 50000
        const val FONT_SIZE_MIN = 6
        const val FONT_SIZE_MAX = 28
        /** 光标闪烁周期（毫秒）：默认 1.2 秒，和 [dev.antty.ui.CursorBlink] 的基准一致 */
        const val BLINK_PERIOD_DEFAULT = 1200
        const val BLINK_PERIOD_MIN = 400
        const val BLINK_PERIOD_MAX = 3000

        /** 自定义强调色的出厂值：Miku。 */
        const val DEFAULT_ACCENT_COLOR = "#39c5bb"
        const val ACCENT_HISTORY_MAX = 8

        /** 「最近使用」的出厂内容（设计稿 04a 的 8 个色块）。 */
        val DEFAULT_ACCENT_HISTORY: List<String> = listOf(
            "#39c5bb", "#7aa2f7", "#bb9af7", "#f7768e", "#ff9e64", "#e0af68", "#9ece6a", "#7dcfff",
        )

        /** 把 [color] 放到「最近使用」最前面（已有的挪上来），去重，最多 8 个。[color] 不合法时只整理原列表。 */
        fun pushAccentHistory(history: List<String>, color: String): List<String> {
            val c = normalizeHexColor(color) ?: return normalizeAccentHistory(history)
            return normalizeAccentHistory(listOf(c) + history)
        }

        /** 只留合法颜色，统一成小写 `#rrggbb`，去重，保留前 8 个。 */
        fun normalizeAccentHistory(history: List<String>): List<String> =
            history.mapNotNull { normalizeHexColor(it) }.distinct().take(ACCENT_HISTORY_MAX)

        /** 合法颜色 → 小写 `#rrggbb`；不合法返回 null。 */
        fun normalizeHexColor(s: String): String? = parseHexColor(s)?.let { formatHexColor(it) }

        /** 终端颜色可以覆盖的键，顺序就是设置页色板的顺序。 */
        val COLOR_KEYS: List<String> = (0..15).map { "color$it" } + listOf("background", "foreground", "cursor")

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            prettyPrint = true
            coerceInputValues = true
        }

        /** 解析配置文件。格式错了返回 failure，调用方保留上一份能用的设置。空文件当作全默认。 */
        fun parse(text: String): Result<Settings> =
            if (text.isBlank()) Result.success(Settings())
            else runCatching { json.decodeFromString(serializer(), text).normalized() }

        fun encode(settings: Settings): String = json.encodeToString(serializer(), settings.normalized()) + "\n"

        /** 内置字体的 id，或导入的字体：只能是 fonts/ 目录里的一个普通文件名，不能带路径。 */
        fun isSafeFontName(name: String): Boolean =
            isBuiltinFont(name) ||
                (name.length in 1..128 && name.none { it == '/' || it == '\\' || it.code < 0x20 } &&
                    '.' in name && name.substringBeforeLast('.').isNotEmpty() &&
                    name.substringAfterLast('.').lowercase() in setOf("ttf", "otf"))

        /** `#RRGGBB` 或 `RRGGBB`（大小写都行）→ 不透明的 ARGB；其他写法返回 null。 */
        fun parseHexColor(s: String): Int? {
            val h = s.trim().removePrefix("#")
            if (h.length != 6 || h.any { it !in '0'..'9' && it.lowercaseChar() !in 'a'..'f' }) return null
            return (0xFF000000.toInt()) or h.toInt(16)
        }

        fun formatHexColor(c: Int): String = String.format("#%06x", c and 0xFFFFFF)
    }
}
