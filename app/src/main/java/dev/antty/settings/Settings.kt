package dev.antty.settings

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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
    )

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

    @Serializable
    data class Appearance(
        /** 主题编号，见 [dev.antty.ui.Themes.ALL]：night（默认）、storm、moon、Tern 的材质系列和浅色主题。 */
        val theme: String = "night",
        /** 强调色：`miku`（默认，#39C5BB）或 `theme`（跟随主题）。 */
        val accent: Accent = Accent.MIKU,
        /**
         * 终端颜色的逐项覆盖，键是 color0..color15、background、foreground、cursor，值是 #RRGGBB。
         * 不认识的键和不合法的颜色在 [normalized] 里丢掉。
         */
        val colors: Map<String, String> = emptyMap(),
    )

    @Serializable
    enum class Accent {
        @SerialName("miku") MIKU,
        @SerialName("theme") THEME,
    }

    @Serializable
    data class Keyboard(
        /** 默认屏蔽系统输入法（设计决定）：聚焦终端时不弹系统键盘，打字走内置键盘和实体键盘。 */
        val blockSystemIme: Boolean = true,
        /** 内置键盘按键振动。 */
        val haptics: Boolean = true,
        /** 打开 App 时展开内置键盘（默认收起，输出区占满）。 */
        val showOnStart: Boolean = false,
    )

    @Serializable
    data class Session(
        /** 关闭界面后会话继续运行（会话守护）。关掉的话，退出主屏时结束所有会话。 */
        val keepRunning: Boolean = true,
    )

    /** 把超出范围的值夹回去，丢掉不认识的颜色键和不合法的颜色。读进来之后、写出去之前都会调用。 */
    fun normalized(): Settings = copy(
        terminal = terminal.copy(
            scrollbackRows = terminal.scrollbackRows.coerceIn(SCROLLBACK_MIN, SCROLLBACK_MAX),
            fontSize = terminal.fontSize.coerceIn(FONT_SIZE_MIN, FONT_SIZE_MAX),
            font = terminal.font.takeIf { isSafeFontName(it) } ?: FONT_BUILTIN,
        ),
        appearance = appearance.copy(
            colors = appearance.colors
                .filterKeys { it in COLOR_KEYS }
                .mapNotNull { (k, v) -> parseHexColor(v)?.let { k to formatHexColor(it) } }
                .toMap(),
        ),
    )

    companion object {
        const val FONT_BUILTIN = "builtin"
        const val SCROLLBACK_MIN = 100
        const val SCROLLBACK_MAX = 50000
        const val FONT_SIZE_MIN = 6
        const val FONT_SIZE_MAX = 28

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

        /** 导入的字体只能是 fonts/ 目录里的一个普通文件名，不能带路径。 */
        fun isSafeFontName(name: String): Boolean =
            name == FONT_BUILTIN ||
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
