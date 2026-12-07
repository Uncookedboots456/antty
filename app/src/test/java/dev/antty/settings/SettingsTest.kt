package dev.antty.settings

import dev.antty.settings.Settings.CursorStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {
    private fun parseOk(text: String): Settings {
        val r = Settings.parse(text)
        assertTrue("解析失败：${r.exceptionOrNull()}", r.isSuccess)
        return r.getOrThrow()
    }

    @Test fun blankTextIsDefaults() {
        // 空文件（或者只有空白）当作全默认
        assertEquals(Settings(), parseOk(""))
        assertEquals(Settings(), parseOk("  \n\t\n"))
        assertEquals(Settings(), parseOk("{}"))
    }

    @Test fun unknownFieldsAreIgnored() {
        // 以后的版本加了字段、或者人手写错了键名，都不能让整份设置失效
        val s = parseOk("""{"foo": 1, "terminal": {"bar": "x", "fontSize": 14}, "plugins": {"a": [1, 2]}}""")
        assertEquals(14, s.terminal.fontSize)
        assertEquals(Settings().copy(terminal = Settings.Terminal(fontSize = 14)), s)
    }

    @Test fun missingFieldsFallBackToDefaults() {
        val s = parseOk("""{"terminal": {"scrollbackRows": 2000}, "keyboard": {"haptics": false}}""")
        assertEquals(2000, s.terminal.scrollbackRows)
        assertEquals(Settings.Terminal().fontSize, s.terminal.fontSize)
        assertEquals(Settings.FONT_BUILTIN, s.terminal.font)
        assertEquals(CursorStyle.AUTO, s.terminal.cursorStyle)
        assertFalse(s.keyboard.haptics)
        assertTrue(s.keyboard.blockSystemIme)
        assertEquals(Settings.Appearance(), s.appearance)
        assertEquals(Settings.Session(), s.session)
    }

    @Test fun outOfRangeNumbersAreClamped() {
        val low = parseOk("""{"terminal": {"scrollbackRows": 1, "fontSize": 0}}""")
        assertEquals(Settings.SCROLLBACK_MIN, low.terminal.scrollbackRows)
        assertEquals(Settings.FONT_SIZE_MIN, low.terminal.fontSize)

        val high = parseOk("""{"terminal": {"scrollbackRows": 99999999, "fontSize": 200}}""")
        assertEquals(Settings.SCROLLBACK_MAX, high.terminal.scrollbackRows)
        assertEquals(Settings.FONT_SIZE_MAX, high.terminal.fontSize)

        // 负数也夹回去
        val neg = parseOk("""{"terminal": {"scrollbackRows": -5, "fontSize": -1}}""")
        assertEquals(Settings.SCROLLBACK_MIN, neg.terminal.scrollbackRows)
        assertEquals(Settings.FONT_SIZE_MIN, neg.terminal.fontSize)

        // 设置页走的 normalized() 也一样
        val n = Settings(terminal = Settings.Terminal(scrollbackRows = 10, fontSize = 99)).normalized()
        assertEquals(Settings.SCROLLBACK_MIN, n.terminal.scrollbackRows)
        assertEquals(Settings.FONT_SIZE_MAX, n.terminal.fontSize)
    }

    @Test fun badColorsAreDroppedAndGoodOnesLowercased() {
        val s = parseOk(
            """
            {"appearance": {"colors": {
                "color1": "#F7768E",
                "background": "ABCDEF",
                "cursor": "red",
                "foreground": "#fff",
                "color16": "#000000",
                "accent": "#39C5BB",
                "color15": "  #C0CAF5  "
            }}}
            """.trimIndent(),
        )
        assertEquals(
            mapOf("color1" to "#f7768e", "background" to "#abcdef", "color15" to "#c0caf5"),
            s.appearance.colors,
        )
    }

    @Test fun colorKeysCoverAnsiAndSpecials() {
        assertEquals(19, Settings.COLOR_KEYS.size)
        assertEquals("color0", Settings.COLOR_KEYS.first())
        assertTrue("color15" in Settings.COLOR_KEYS)
        assertTrue(Settings.COLOR_KEYS.containsAll(listOf("background", "foreground", "cursor")))
    }

    @Test fun cursorStyleUsesLowercaseNames() {
        assertEquals(CursorStyle.BAR, parseOk("""{"terminal": {"cursorStyle": "bar"}}""").terminal.cursorStyle)
        assertEquals(CursorStyle.UNDERLINE, parseOk("""{"terminal": {"cursorStyle": "underline"}}""").terminal.cursorStyle)

        val text = Settings.encode(Settings(terminal = Settings.Terminal(cursorStyle = CursorStyle.BAR)))
        assertTrue(text, "\"bar\"" in text)
        assertFalse(text, "BAR" in text)
        // 强调色也是小写名
        assertTrue(text, "\"miku\"" in text)
    }

    @Test fun unknownEnumValueFallsBackToDefault() {
        // coerceInputValues：不认识的光标样式回到默认，而不是让整份设置失效
        assertEquals(CursorStyle.AUTO, parseOk("""{"terminal": {"cursorStyle": "beam"}}""").terminal.cursorStyle)
    }

    @Test fun malformedJsonIsFailure() {
        // 格式错了返回 failure，调用方保留上一份能用的设置
        assertTrue(Settings.parse("""{"terminal": {"fontSize": 12""").isFailure)
        assertTrue(Settings.parse("[1, 2, 3]").isFailure)
        assertTrue(Settings.parse("""{"terminal": 12}""").isFailure)
    }

    @Test fun encodeThenParseRoundTrips() {
        val s = Settings(
            terminal = Settings.Terminal(
                scrollbackRows = 12000, fontSize = 15, font = "Iosevka-Term.ttf",
                cursorStyle = CursorStyle.UNDERLINE, cursorBlink = true,
            ),
            appearance = Settings.Appearance(
                theme = "day", accent = Settings.Accent.THEME,
                colors = mapOf("color2" to "#9ece6a", "cursor" to "#39c5bb"),
            ),
            keyboard = Settings.Keyboard(blockSystemIme = false, haptics = false, showOnStart = true),
            session = Settings.Session(keepRunning = false),
        )
        assertEquals(s, parseOk(Settings.encode(s)))
        // 默认值也能往返；写出来的文件带上所有默认值，方便人照着改
        val defaults = Settings.encode(Settings())
        assertEquals(Settings(), parseOk(defaults))
        assertTrue(defaults, "scrollbackRows" in defaults && "blockSystemIme" in defaults && "keepRunning" in defaults)
        assertTrue(defaults.endsWith("\n"))
    }

    @Test fun encodeNormalizes() {
        val text = Settings.encode(
            Settings(
                terminal = Settings.Terminal(fontSize = 1000, font = "../evil.ttf"),
                appearance = Settings.Appearance(colors = mapOf("color3" to "E0AF68", "bogus" to "#000000")),
            ),
        )
        val back = parseOk(text)
        assertEquals(Settings.FONT_SIZE_MAX, back.terminal.fontSize)
        assertEquals(Settings.FONT_BUILTIN, back.terminal.font)
        assertEquals(mapOf("color3" to "#e0af68"), back.appearance.colors)
        assertFalse(text, "bogus" in text)
    }

    @Test fun unsafeFontNameFallsBackToBuiltin() {
        val s = parseOk("""{"terminal": {"font": "../../files/private/bridge.json"}}""")
        assertEquals(Settings.FONT_BUILTIN, s.terminal.font)
        assertEquals("Mono.otf", parseOk("""{"terminal": {"font": "Mono.otf"}}""").terminal.font)
    }

    @Test fun isSafeFontName() {
        assertTrue(Settings.isSafeFontName(Settings.FONT_BUILTIN))
        assertTrue(Settings.isSafeFontName("JetBrainsMono-Regular.ttf"))
        assertTrue(Settings.isSafeFontName("Sarasa Mono SC.TTF"))
        assertTrue(Settings.isSafeFontName("font.otf"))

        // 带路径
        assertFalse(Settings.isSafeFontName("../x.ttf"))
        assertFalse(Settings.isSafeFontName("a/b.ttf"))
        assertFalse(Settings.isSafeFontName("/etc/x.ttf"))
        assertFalse(Settings.isSafeFontName("a\\b.ttf"))
        assertFalse(Settings.isSafeFontName(".."))
        assertFalse(Settings.isSafeFontName("."))
        // 控制字符
        assertFalse(Settings.isSafeFontName("a\nb.ttf"))
        // 没有点号、只有扩展名的都不算字体文件
        assertFalse(Settings.isSafeFontName("ttf"))
        assertFalse(Settings.isSafeFontName(".ttf"))
        assertFalse(Settings.isSafeFontName("a\u0000.ttf"))
        // 不是 ttf / otf
        assertFalse(Settings.isSafeFontName("font.woff2"))
        assertFalse(Settings.isSafeFontName("settings.json"))
        assertFalse(Settings.isSafeFontName("font.ttf.json"))
        assertFalse(Settings.isSafeFontName(""))
        // 太长
        assertFalse(Settings.isSafeFontName("a".repeat(200) + ".ttf"))
    }

    @Test fun parseHexColor() {
        val miku = 0xFF39C5BB.toInt()
        assertEquals(miku, Settings.parseHexColor("#39C5BB"))
        assertEquals(miku, Settings.parseHexColor("#39c5bb"))
        assertEquals(miku, Settings.parseHexColor("39C5BB"))
        assertEquals(miku, Settings.parseHexColor("  #39c5bb\n"))
        // 结果总是不透明
        assertEquals(0xFF000000.toInt(), Settings.parseHexColor("#000000"))
        assertEquals(0xFFFFFFFF.toInt(), Settings.parseHexColor("ffffff"))

        assertNull(Settings.parseHexColor(""))
        assertNull(Settings.parseHexColor("#"))
        assertNull(Settings.parseHexColor("#fff"))
        assertNull(Settings.parseHexColor("#FF39C5BB"))
        assertNull(Settings.parseHexColor("#39C5BG"))
        assertNull(Settings.parseHexColor("0x39c5bb"))
        assertNull(Settings.parseHexColor("##39c5bb"))
        assertNull(Settings.parseHexColor("#-39c5b"))
        assertNull(Settings.parseHexColor("red"))
    }

    @Test fun formatHexColorIsLowercaseRrggbb() {
        assertEquals("#39c5bb", Settings.formatHexColor(0xFF39C5BB.toInt()))
        assertEquals("#000000", Settings.formatHexColor(0xFF000000.toInt()))
        // 忽略透明度
        assertEquals("#0000ff", Settings.formatHexColor(0x000000FF))
    }
}
