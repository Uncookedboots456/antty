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

    @Test fun languageIsNormalized() {
        assertEquals("system", Settings().appearance.language)
        assertEquals("zh-Hant", parseOk("""{"appearance":{"language":"zh-Hant"}}""").appearance.language)
        assertEquals("en", parseOk("""{"appearance":{"language":"en"}}""").appearance.language)
        assertEquals("system", parseOk("""{"appearance":{"language":"fr"}}""").appearance.language)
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

    @Test fun terminalSizeIsParsedAndNormalized() {
        assertNull(Settings().terminal.gridSize)
        assertEquals(GridSize(120, 40), parseOk("""{"terminal":{"size":"120x40"}}""").terminal.gridSize)
        // 人手写的几种写法都认，写回时统一
        assertEquals("80x24", parseOk("""{"terminal":{"size":" 80 × 24 "}}""").terminal.size)
        // 写错、超出范围：跟随屏幕，不影响别的设置
        for (bad in listOf("", "80", "80x", "0x0", "9999x24", "80x2", "big")) {
            val t = parseOk("""{"terminal":{"size":"$bad","fontSize":14}}""").terminal
            assertEquals(bad, Settings.SIZE_AUTO, t.size)
            assertEquals(14, t.fontSize)
        }
        assertEquals(GridSize(20, 200), GridSize.near(3, 999))
    }

    @Test fun gestureDefaults() {
        val t = parseOk("{}").terminal
        assertEquals(Settings.Pinch.ZOOM_FIXED, t.pinch)
        assertEquals(Settings.ZoomDrag.PAN, t.zoomDrag)
        assertEquals(Settings.SizeScope.SESSION, t.sizeScope)
        val u = parseOk("""{"terminal":{"pinch":"font","zoomDrag":"scroll","sizeScope":"all"}}""").terminal
        assertEquals(Settings.Pinch.FONT, u.pinch)
        assertEquals(Settings.ZoomDrag.SCROLL, u.zoomDrag)
        assertEquals(Settings.SizeScope.ALL, u.sizeScope)
        assertEquals(50, t.fullscreenCols)
        for ((given, want) in listOf(0 to 0, -5 to 0, 10 to 30, 64 to 64, 900 to 100))
            assertEquals(want, parseOk("""{"terminal":{"fullscreenCols":$given}}""").terminal.fullscreenCols)
        assertEquals(Settings.Pinch.ZOOM_FIXED, parseOk("""{"terminal":{"pinch":"dance"}}""").terminal.pinch)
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
        assertTrue(text, "\"custom\"" in text)
        assertFalse(text, "CUSTOM" in text)
    }

    @Test fun unknownEnumValueFallsBackToDefault() {
        // coerceInputValues：不认识的光标样式回到默认，而不是让整份设置失效
        assertEquals(CursorStyle.AUTO, parseOk("""{"terminal": {"cursorStyle": "beam"}}""").terminal.cursorStyle)
    }

    @Test fun interfaceThemeDefaultsToClassic() {
        assertEquals(Settings.InterfaceTheme.CLASSIC, parseOk("""{"appearance": {"theme": "day"}}""").appearance.interfaceTheme)
        assertEquals(Settings.InterfaceTheme.CLASSIC, parseOk("""{"appearance": {"interfaceTheme": "aqua"}}""").appearance.interfaceTheme)
        val glass = parseOk("""{"appearance": {"interfaceTheme": "liquid-glass"}}""")
        assertEquals(Settings.InterfaceTheme.LIQUID_GLASS, glass.appearance.interfaceTheme)
        assertEquals(glass, parseOk(Settings.encode(glass)))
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
                cursorStyle = CursorStyle.UNDERLINE, cursorBlink = true, trueColor = false,
            ),
            appearance = Settings.Appearance(
                theme = "day", accent = Settings.Accent.THEME,
                accentColor = "#ff9e64", accentHistory = listOf("#ff9e64", "#39c5bb"),
                colors = mapOf("color2" to "#9ece6a", "cursor" to "#39c5bb"),
            ),
            keyboard = Settings.Keyboard(blockSystemIme = false, haptics = false, showOnStart = true, keyPreview = false),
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

    // ---- 强调色（打磨稿 04a：自定义 / 跟随主题、取色器、最近使用） ----

    @Test fun accentDefaultsToCustomMiku() {
        val a = Settings().appearance
        assertEquals(Settings.Accent.CUSTOM, a.accent)
        assertEquals("#39c5bb", a.accentColor)
        assertEquals(Settings.DEFAULT_ACCENT_COLOR, a.accentColor)
        assertEquals(
            listOf("#39c5bb", "#7aa2f7", "#bb9af7", "#f7768e", "#ff9e64", "#e0af68", "#9ece6a", "#7dcfff"),
            a.accentHistory,
        )
        assertEquals(Settings.ACCENT_HISTORY_MAX, a.accentHistory.size)
    }

    @Test fun legacyMikuAccentReadsAsCustom() {
        // 旧版本写的 "miku" 读成自定义（出厂颜色就是 Miku），写回去用新名字
        val s = parseOk("""{"appearance": {"accent": "miku"}}""")
        assertEquals(Settings.Accent.CUSTOM, s.appearance.accent)
        assertEquals("#39c5bb", s.appearance.accentColor)
        val text = Settings.encode(s)
        assertTrue(text, "\"custom\"" in text)
        assertFalse(text, "\"miku\"" in text)

        assertEquals(Settings.Accent.CUSTOM, parseOk("""{"appearance": {"accent": "custom"}}""").appearance.accent)
        assertEquals(Settings.Accent.THEME, parseOk("""{"appearance": {"accent": "theme"}}""").appearance.accent)
        // 不认识的值回到默认
        assertEquals(Settings.Accent.CUSTOM, parseOk("""{"appearance": {"accent": "rainbow"}}""").appearance.accent)
        // 旧名字在代码里还能用
        @Suppress("DEPRECATION")
        assertEquals(Settings.Accent.CUSTOM, Settings.Accent.MIKU)
        assertEquals(2, Settings.Accent.values().size)
    }

    @Test fun accentColorIsNormalized() {
        assertEquals("#ff9e64", parseOk("""{"appearance": {"accentColor": "FF9E64"}}""").appearance.accentColor)
        assertEquals("#ff9e64", parseOk("""{"appearance": {"accentColor": "  #Ff9e64 "}}""").appearance.accentColor)
        // 不合法回到 Miku
        for (bad in listOf("red", "#fff", "", "#39c5bbff", "0x39c5bb")) {
            val text = "{\"appearance\": {\"accentColor\": \"$bad\"}}"
            assertEquals(bad, Settings.DEFAULT_ACCENT_COLOR, parseOk(text).appearance.accentColor)
        }
        val n = Settings(appearance = Settings.Appearance(accentColor = "nope")).normalized()
        assertEquals(Settings.DEFAULT_ACCENT_COLOR, n.appearance.accentColor)
    }

    @Test fun accentHistoryIsNormalized() {
        val s = parseOk(
            """{"appearance": {"accentHistory": ["#FF0000", "bad", "ff0000", "#00ff00", "#0000FF", "#111111",
                "#222222", "#333333", "#444444", "#555555", "#666666", "#777777"]}}""",
        )
        assertEquals(
            listOf("#ff0000", "#00ff00", "#0000ff", "#111111", "#222222", "#333333", "#444444", "#555555"),
            s.appearance.accentHistory,
        )
        // 人手写成空列表就是空的，不会被填回出厂值
        assertEquals(emptyList<String>(), parseOk("""{"appearance": {"accentHistory": []}}""").appearance.accentHistory)
        // 没写就是出厂值
        assertEquals(Settings.DEFAULT_ACCENT_HISTORY, parseOk("""{"appearance": {}}""").appearance.accentHistory)
    }

    @Test fun pushAccentHistory() {
        val h = Settings.DEFAULT_ACCENT_HISTORY
        // 新颜色放最前，挤掉最旧的
        val a = Settings.pushAccentHistory(h, "#123456")
        assertEquals(listOf("#123456") + h.take(7), a)
        assertEquals(8, a.size)
        // 已有的挪到最前，不重复
        val b = Settings.pushAccentHistory(h, "#E0AF68")
        assertEquals(listOf("#e0af68", "#39c5bb", "#7aa2f7", "#bb9af7", "#f7768e", "#ff9e64", "#9ece6a", "#7dcfff"), b)
        // 已经在最前：不变
        assertEquals(h, Settings.pushAccentHistory(h, "#39c5bb"))
        // 空列表
        assertEquals(listOf("#abcdef"), Settings.pushAccentHistory(emptyList(), "abcdef"))
        // 不合法的颜色不进历史，只整理原列表
        assertEquals(listOf("#111111"), Settings.pushAccentHistory(listOf("#111111", "bad", "#111111"), "nope"))
    }

    @Test fun newTogglesDefaultOn() {
        assertTrue(Settings().terminal.trueColor)
        assertTrue(Settings().keyboard.keyPreview)
        val s = parseOk("""{"terminal": {"trueColor": false}, "keyboard": {"keyPreview": false}}""")
        assertFalse(s.terminal.trueColor)
        assertFalse(s.keyboard.keyPreview)
        val defaults = Settings.encode(Settings())
        assertTrue(defaults, "trueColor" in defaults && "keyPreview" in defaults && "accentHistory" in defaults)
    }

    @Test fun engineDefaultsToNewAndRoundTrips() {
        assertEquals(Settings.Engine.NEW, Settings().terminal.engine)
        assertEquals(Settings.Engine.NEW, parseOk("""{"terminal": {"engine": "new"}}""").terminal.engine)
        assertEquals(Settings.Engine.CLASSIC, parseOk("""{"terminal": {"engine": "classic"}}""").terminal.engine)
        assertEquals(Settings.Engine.NEW, parseOk("""{"terminal": {"engine": "unknown"}}""").terminal.engine)
        val encoded = Settings.encode(Settings(terminal = Settings.Terminal(engine = Settings.Engine.NEW)))
        assertTrue(encoded, "\"new\"" in encoded)
        assertFalse(encoded, "\"NEW\"" in encoded)
        assertEquals(Settings.Engine.NEW, parseOk(encoded).terminal.engine)
    }

    @Test fun cursorFxDefaults() {
        val t = Settings().terminal
        assertEquals(1200, t.cursorBlinkPeriodMs)
        assertTrue(t.cursorAnimation)
        assertTrue(t.cursorTrail)
        assertEquals(60, t.cursorTrailLength)
        assertEquals(Settings.CursorEffect.NONE, t.cursorEffect)
        assertEquals(0, t.cursorGlow) // 光晕默认关
    }

    @Test fun cursorFxRoundTripsWithLowercaseNames() {
        val s = Settings(terminal = Settings.Terminal(
            cursorBlinkPeriodMs = 700, cursorAnimation = false, cursorTrail = false,
            cursorTrailLength = 30, cursorEffect = Settings.CursorEffect.RAINBOW, cursorGlow = 45,
        ))
        val text = Settings.encode(s)
        assertTrue(text, "\"cursorBlinkPeriodMs\": 700" in text && "\"rainbow\"" in text)
        assertEquals(s, parseOk(text))
    }

    @Test fun cursorTrailLengthIsClamped() {
        assertEquals(100, parseOk("""{"terminal": {"cursorTrailLength": 500}}""").terminal.cursorTrailLength)
        assertEquals(0, parseOk("""{"terminal": {"cursorTrailLength": -5}}""").terminal.cursorTrailLength)
        assertEquals(100, parseOk("""{"terminal": {"cursorGlow": 300}}""").terminal.cursorGlow)
        assertEquals(0, parseOk("""{"terminal": {"cursorGlow": -1}}""").terminal.cursorGlow)
    }

    @Test fun cursorBlinkPeriodIsClamped() {
        assertEquals(3000, parseOk("""{"terminal": {"cursorBlinkPeriodMs": 99999}}""").terminal.cursorBlinkPeriodMs)
        assertEquals(400, parseOk("""{"terminal": {"cursorBlinkPeriodMs": 10}}""").terminal.cursorBlinkPeriodMs)
        // 早先分挡的 cursorBlinkSpeed 是未知字段，忽略后回到默认 1.2 秒
        assertEquals(1200, parseOk("""{"terminal": {"cursorBlinkSpeed": "fast"}}""").terminal.cursorBlinkPeriodMs)
    }

    @Test fun oldNeonEffectReadsAsNone() {
        // 霓虹改成了独立的光晕强度；旧配置里的 neon 读成 none，光晕仍是默认的关
        val t = parseOk("""{"terminal": {"cursorEffect": "neon"}}""").terminal
        assertEquals(Settings.CursorEffect.NONE, t.cursorEffect)
        assertEquals(0, t.cursorGlow)
    }

    @Test fun unknownCursorFxEnumFallsBackToDefault() {
        val t = parseOk("""{"terminal": {"cursorEffect": "fire"}}""").terminal
        assertEquals(Settings.CursorEffect.NONE, t.cursorEffect)
    }

    @Test fun physicalKeyboardDefaultsAndRoundTrips() {
        val def = Settings().keyboard
        assertEquals(Settings.KeyboardLayout.QWERTY, def.layout)
        assertTrue(def.autoPhysicalKeyboard)
        assertEquals(Settings.CapsLockAction.NONE, def.capsLockAction)
        assertEquals(Settings.MetaKeyMode.SUPER, def.metaKeyMode)
        assertTrue(def.rightAltAsAltGr)
        assertFalse(def.backAsEscape)
        assertTrue(def.appShortcuts)

        val custom = Settings(
            keyboard = Settings.Keyboard(
                layout = Settings.KeyboardLayout.PHYSICAL,
                autoPhysicalKeyboard = false,
                capsLockAction = Settings.CapsLockAction.CTRL,
                metaKeyMode = Settings.MetaKeyMode.ALT,
                rightAltAsAltGr = false,
                backAsEscape = true,
                appShortcuts = false,
            ),
        )
        val encoded = Settings.encode(custom)
        assertTrue(encoded, "\"physical\"" in encoded && "\"ctrl\"" in encoded && "\"alt\"" in encoded)
        assertFalse(encoded, "\"PHYSICAL\"" in encoded || "\"CTRL\"" in encoded)
        assertEquals(custom, parseOk(encoded))

        val escAndIgnore = Settings(
            keyboard = Settings.Keyboard(
                layout = Settings.KeyboardLayout.COMPACT,
                capsLockAction = Settings.CapsLockAction.ESC,
                metaKeyMode = Settings.MetaKeyMode.IGNORE,
            ),
        )
        val encoded2 = Settings.encode(escAndIgnore)
        assertTrue(encoded2, "\"compact\"" in encoded2 && "\"esc\"" in encoded2 && "\"ignore\"" in encoded2)
        assertEquals(escAndIgnore, parseOk(encoded2))

        val defaultEncoded = Settings.encode(Settings())
        for (key in listOf(
            "layout", "autoPhysicalKeyboard", "capsLockAction",
            "metaKeyMode", "rightAltAsAltGr", "backAsEscape", "appShortcuts",
        )) {
            assertTrue("缺少默认键 $key", "\"$key\"" in defaultEncoded)
        }
    }

    @Test fun unknownPhysicalKeyboardEnumsFallBackToDefaults() {
        val k = parseOk(
            """{"keyboard": {"layout": "dvorak", "capsLockAction": "hyper", "metaKeyMode": "cmd"}}""",
        ).keyboard
        assertEquals(Settings.KeyboardLayout.QWERTY, k.layout)
        assertEquals(Settings.CapsLockAction.NONE, k.capsLockAction)
        assertEquals(Settings.MetaKeyMode.SUPER, k.metaKeyMode)
    }

    @Test fun builtinFontIdsSurviveAndUnknownOnesFallBack() {
        assertEquals(Settings.FONT_MAPLE, parseOk("""{"terminal": {"font": "builtin:maple-mono"}}""").terminal.font)
        assertEquals(Settings.FONT_OPENMONO, parseOk("""{"terminal": {"font": "builtin:openmono"}}""").terminal.font)
        assertEquals("Iosevka.ttf", parseOk("""{"terminal": {"font": "Iosevka.ttf"}}""").terminal.font)
        // 不认识的内置 id、带路径的名字都回到 JetBrains Mono
        assertEquals(Settings.FONT_BUILTIN, parseOk("""{"terminal": {"font": "builtin:nope"}}""").terminal.font)
        assertEquals(Settings.FONT_BUILTIN, parseOk("""{"terminal": {"font": "../x.ttf"}}""").terminal.font)
    }

    @Test
    fun snowDefaults() {
        val a = Settings.parse("{}").getOrThrow().appearance
        assertTrue(a.holidaySnow && a.snowStopsOnInput)
        assertEquals(Settings.SnowStyle.FLAKES, a.snowStyle)
        assertEquals(Settings.SnowStyle.ASCII, Settings.parse("""{"appearance":{"snowStyle":"ascii"}}""").getOrThrow().appearance.snowStyle)
    }

    @Test
    fun terminalImageIsClampedAndOffByDefault() {
        assertEquals(Settings.TerminalImage(), Settings.parse("{}").getOrThrow().appearance.terminalImage)
        val s = Settings.parse("""{"appearance":{"terminalImage":{"enabled":true,"fit":"stretch","opacity":900,"blur":-3}}}""").getOrThrow()
        assertEquals(Settings.TerminalImage(true, Settings.ImageFit.STRETCH, 100, 0), s.appearance.terminalImage)
        // 不认识的铺法回到默认
        assertEquals(Settings.ImageFit.FILL, Settings.parse("""{"appearance":{"terminalImage":{"fit":"tile"}}}""").getOrThrow().appearance.terminalImage.fit)
    }
}
