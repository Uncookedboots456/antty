package dev.antty.ui

import dev.antty.settings.Settings
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ThemeTest {
    // Palette 是全局单例：每个测试前后都恢复成默认（night + Miku，没有覆盖）
    @Before fun reset() = Palette.apply(Settings.Appearance())
    @After fun restore() = Palette.apply(Settings.Appearance())

    private fun opaque(c: Int) = (c ushr 24) == 0xFF

    // ---- Themes ----

    @Test fun byIdFallsBackToNight() {
        assertEquals(Themes.NIGHT, Themes.byId("nope"))
        assertEquals(Themes.NIGHT, Themes.byId(""))
        assertEquals(Themes.NIGHT, Themes.byId("NIGHT"))
        Themes.ALL.forEach { assertEquals(it, Themes.byId(it.id)) }
    }

    @Test fun allThemes() {
        assertEquals(listOf("night", "storm", "moon", "titanium", "graphite", "obsidian", "onyx", "mahogany", "day", "light", "alabaster", "birch"), Themes.ALL.map { it.id })
        assertEquals(Themes.ALL.size, Themes.ALL.map { it.id }.toSet().size)
        // 深色一组在前，浅色在后
        assertEquals(listOf(true, true, true, true, true, true, true, true, false, false, false, false), Themes.ALL.map { it.dark })
    }

    @Test fun everyThemeHas16OpaqueAnsiColors() {
        for (t in Themes.ALL) {
            assertEquals(t.id, 16, t.ansi.size)
            t.ansi.forEachIndexed { i, c -> assertTrue("${t.id} color$i", opaque(c)) }
            for (c in listOf(t.screen, t.bar, t.barBorder, t.divider, t.text, t.textDim, t.outline,
                t.terminalBg, t.terminalFg, t.keySpecial, t.keyPressed, t.accent, t.danger, t.prompt)) {
                assertTrue(t.id, opaque(c))
            }
        }
    }

    @Test fun nightMatchesDesign() {
        // 设计稿 v0.4 的几个值
        assertEquals(0xFF1A1B26.toInt(), Themes.NIGHT.screen)
        assertEquals(0xFF292E42.toInt(), Themes.NIGHT.divider)
        assertEquals(0xFFF7768E.toInt(), Themes.NIGHT.danger)
        assertEquals(0xFF39C5BB.toInt(), Themes.MIKU)
    }

    /** 每个主题的正文、次要文字、危险色在页面底色和面板底色上都要 ≥ 4.5:1（WCAG AA）。 */
    @Test fun everyThemeTextIsReadable() {
        for (t in Themes.ALL) for (bg in listOf(t.screen, t.bar)) for ((name, fg) in listOf("text" to t.text, "textDim" to t.textDim, "danger" to t.danger)) {
            val c = Themes.contrast(fg, bg)
            assertTrue("${t.id} $name 对比度 $c", c >= 4.5)
        }
    }

    /** 强调色当前景用（ACCENT_FG）时，在每个主题、两种强调色模式下都要看得清。 */
    @Test fun accentForegroundIsReadable() {
        for (t in Themes.ALL) for (a in Settings.Accent.values()) {
            Palette.apply(Settings.Appearance(theme = t.id, accent = a))
            for (bg in listOf(Palette.BAR, Palette.SCREEN, Palette.TERMINAL_BG)) {
                val c = Themes.contrast(Palette.ACCENT_FG, bg)
                assertTrue("${t.id}/$a ACCENT_FG 对比度 $c", c >= 3.0)
            }
            assertTrue("${t.id} 危险按钮文字", Themes.contrast(Palette.ON_DANGER, Palette.DANGER) >= 4.5)
        }
    }

    @Test fun blendEndpoints() {
        val a = 0xFF102030.toInt()
        val b = 0xFFF0E0D0.toInt()
        assertEquals(a, Themes.blend(a, b, 0f))
        assertEquals(b, Themes.blend(a, b, 1f))
        // 结果总是不透明，即使输入带透明度
        assertEquals(0xFF102030.toInt(), Themes.blend(0x00102030, b, 0f))
        assertEquals(0xFF7F7F7F.toInt(), Themes.blend(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0.5f))
    }

    @Test fun luminanceEndpoints() {
        assertEquals(0.0, Themes.luminance(0xFF000000.toInt()), 1e-9)
        assertEquals(1.0, Themes.luminance(0xFFFFFFFF.toInt()), 1e-9)
        assertTrue(Themes.luminance(Themes.MIKU) > Themes.luminance(Themes.NIGHT.screen))
    }

    // ---- Palette ----

    @Test fun defaultPaletteIsNightMiku() {
        assertEquals(Themes.NIGHT, Palette.current)
        assertTrue(Palette.DARK)
        assertEquals(Themes.NIGHT.screen, Palette.SCREEN)
        assertEquals(Themes.NIGHT.divider, Palette.FILL)
        assertEquals(Themes.MIKU, Palette.ACCENT)
        assertEquals(0xFF1F3B40.toInt(), Palette.ACCENT_SOFT)
        // Miku 上的字照设计稿用 #1a1b26
        assertEquals(0xFF1A1B26.toInt(), Palette.ON_PRIMARY)
        assertEquals(Themes.NIGHT.danger, Palette.DANGER)
        assertArrayEquals(Themes.NIGHT.ansi, Palette.ANSI)
        assertEquals(Themes.NIGHT.terminalBg, Palette.TERMINAL_BG)
        // 没有覆盖时光标用强调色
        assertEquals(Palette.current.cursor, Palette.CURSOR)
    }

    @Test fun sameSettingsBumpVersionOnce() {
        val v0 = Palette.version
        val storm = Settings.Appearance(theme = "storm")
        Palette.apply(storm)
        assertEquals(v0 + 1, Palette.version)
        Palette.apply(storm)
        assertEquals(v0 + 1, Palette.version)
        // 内容一样的另一个对象也不算变化
        Palette.apply(Settings.Appearance(theme = "storm"))
        assertEquals(v0 + 1, Palette.version)
        // 不认识的主题回到 night：和 storm 不同，算一次变化；再来一个不认识的就不算
        Palette.apply(Settings.Appearance(theme = "nope"))
        assertEquals(v0 + 2, Palette.version)
        Palette.apply(Settings.Appearance(theme = "night"))
        assertEquals(v0 + 2, Palette.version)
        // 强调色、颜色覆盖变了也算
        Palette.apply(Settings.Appearance(accent = Settings.Accent.THEME))
        assertEquals(v0 + 3, Palette.version)
        Palette.apply(Settings.Appearance(accent = Settings.Accent.THEME, colors = mapOf("color1" to "#123456")))
        assertEquals(v0 + 4, Palette.version)
        Palette.apply(Settings.Appearance(accent = Settings.Accent.THEME, colors = mapOf("color1" to "#123456")))
        assertEquals(v0 + 4, Palette.version)
    }

    @Test fun mikuAccentInEveryTheme() {
        for (t in Themes.ALL) {
            Palette.apply(Settings.Appearance(theme = t.id, accent = Settings.Accent.CUSTOM))
            assertEquals(t.id, Themes.MIKU, Palette.ACCENT)
            assertEquals(t.id, Themes.MIKU, Palette.PRIMARY)
            assertEquals(t.id, t.screen, Palette.SCREEN)
            assertEquals(t.id, t.dark, Palette.DARK)
        }
    }

    @Test fun themeAccentFollowsTheme() {
        for (t in Themes.ALL) {
            Palette.apply(Settings.Appearance(theme = t.id, accent = Settings.Accent.THEME))
            assertEquals(t.id, t.accent, Palette.ACCENT)
            assertEquals(t.id, t.cursor, Palette.CURSOR)
            assertTrue(t.id, opaque(Palette.ACCENT_SOFT))
            // 主按钮上的字要么深要么白
            assertTrue(t.id, Palette.ON_PRIMARY == 0xFF1A1B26.toInt() || Palette.ON_PRIMARY == 0xFFFFFFFF.toInt())
        }
        // 跟随主题时 night 不再用 Miku 的 #1F3B40
        Palette.apply(Settings.Appearance(theme = "night", accent = Settings.Accent.THEME))
        assertNotEquals(0xFF1F3B40.toInt(), Palette.ACCENT_SOFT)
    }

    @Test fun colorOverridesShowInPalette() {
        Palette.apply(
            Settings.Appearance(
                theme = "moon",
                colors = mapOf(
                    "color1" to "#123456",
                    "color15" to "ABCDEF",
                    "background" to "#010203",
                    "foreground" to "#0a0b0c",
                    "cursor" to "#ff00ff",
                    "color2" to "not-a-color",
                ),
            ),
        )
        val ansi = Palette.ANSI
        assertEquals(16, ansi.size)
        assertEquals(0xFF123456.toInt(), ansi[1])
        assertEquals(0xFFABCDEF.toInt(), ansi[15])
        // 坏颜色不生效，用主题原版
        assertEquals(Themes.MOON.ansi[2], ansi[2])
        assertEquals(Themes.MOON.ansi[0], ansi[0])
        assertEquals(0xFF010203.toInt(), Palette.TERMINAL_BG)
        assertEquals(0xFF0A0B0C.toInt(), Palette.TERMINAL_FG)
        assertEquals(0xFFFF00FF.toInt(), Palette.CURSOR)
        // 覆盖只管终端颜色，强调色不变
        assertEquals(Themes.MIKU, Palette.ACCENT)
        // 改 Palette.ANSI 返回的数组不会改到主题
        ansi[0] = 0
        assertEquals(Themes.MOON.ansi[0], Palette.ANSI[0])
    }

    @Test fun resetRemovesOverrides() {
        Palette.apply(Settings.Appearance(colors = mapOf("cursor" to "#ff00ff", "background" to "#000000")))
        Palette.apply(Settings.Appearance())
        assertEquals(Palette.current.cursor, Palette.CURSOR)
        assertEquals(Themes.NIGHT.terminalBg, Palette.TERMINAL_BG)
        assertFalse(Palette.CURSOR == 0xFFFF00FF.toInt())
    }

    // ---- 打磨稿（2026-12-08）：自定义强调色、键盘、选单 ----

    @Test fun nightKeyboardTokensMatchDesign() {
        // 「配色（代码里的值）」便签和 MainKeyboard 稿的值
        assertEquals(0xFF2A2E42.toInt(), Palette.KEY_CAP)
        assertEquals(0xFF222536.toInt(), Palette.KEY_SYMBOL)
        assertEquals(0xFF0B0B10.toInt(), Palette.KEY_SHADOW)
        assertEquals(0xFFE1E6FA.toInt(), Palette.KEY_TEXT)
        assertEquals(0xFF8C95BE.toInt(), Palette.KEY_HINT)
        assertEquals(0xFF9AA5CE.toInt(), Palette.KEY_TOOL_TEXT)
        assertEquals(0xFF1F6E68.toInt(), Palette.KEY_FN_SHADOW)
        assertEquals(0xFF14151E.toInt(), Palette.ON_ACCENT_KEY)
        // 键盘底仍是终端底色
        assertEquals(0xFF16161E.toInt(), Palette.KEYBOARD_PANEL)
        assertEquals(0xFF1F3B40.toInt(), Palette.ACCENT_SOFT)
    }

    /** 每个主题、两种强调色模式下键盘都看得清：键上的字 ≥ 4.5:1，提示字、工具行 ≥ 3:1，功能键上的字 ≥ 3:1。 */
    @Test fun keyboardIsReadableInEveryTheme() {
        for (t in Themes.ALL) for (a in Settings.Accent.values()) {
            Palette.apply(Settings.Appearance(theme = t.id, accent = a))
            val id = "${t.id}/$a"
            for (bg in listOf(Palette.KEY_CAP, Palette.KEY_SYMBOL)) {
                assertTrue("$id KEY_TEXT ${Themes.contrast(Palette.KEY_TEXT, bg)}", Themes.contrast(Palette.KEY_TEXT, bg) >= 4.5)
                assertTrue("$id KEY_HINT ${Themes.contrast(Palette.KEY_HINT, bg)}", Themes.contrast(Palette.KEY_HINT, bg) >= 3.0)
            }
            assertTrue("$id KEY_TOOL_TEXT", Themes.contrast(Palette.KEY_TOOL_TEXT, Palette.KEYBOARD_PANEL) >= 3.0)
            assertTrue("$id ON_ACCENT_KEY", Themes.contrast(Palette.ON_ACCENT_KEY, Palette.ACCENT) >= 3.0)
            // 键帽要和键盘底分得开（深色靠色块，浅色至少靠阴影）
            assertNotEquals(id, Palette.KEY_SHADOW, Palette.KEYBOARD_PANEL)
            for (c in listOf(Palette.KEY_CAP, Palette.KEY_SYMBOL, Palette.KEY_SHADOW, Palette.KEY_FN_SHADOW)) {
                assertTrue(id, opaque(c))
            }
        }
    }

    @Test fun customAccentColor() {
        val orange = 0xFFFF9E64.toInt()
        for (t in Themes.ALL) {
            Palette.apply(Settings.Appearance(theme = t.id, accent = Settings.Accent.CUSTOM, accentColor = "#ff9e64"))
            assertEquals(t.id, orange, Palette.ACCENT)
            assertEquals(t.id, orange, Palette.PRIMARY)
            assertTrue(t.id, Themes.contrast(Palette.ON_PRIMARY, Palette.ACCENT) >= 3.0)
            for (bg in listOf(Palette.BAR, Palette.SCREEN, Palette.TERMINAL_BG)) {
                assertTrue("${t.id} ACCENT_FG", Themes.contrast(Palette.ACCENT_FG, bg) >= 3.0)
            }
        }
        // 不是 Miku 时 night 不用 #1F3B40
        Palette.apply(Settings.Appearance(accentColor = "#ff9e64"))
        assertNotEquals(0xFF1F3B40.toInt(), Palette.ACCENT_SOFT)
        // 跟随主题时忽略自定义颜色
        Palette.apply(Settings.Appearance(theme = "storm", accent = Settings.Accent.THEME, accentColor = "#ff9e64"))
        assertEquals(Themes.STORM.accent, Palette.ACCENT)
        // 不合法的自定义颜色退回 Miku
        Palette.apply(Settings.Appearance(accentColor = "nope"))
        assertEquals(Themes.MIKU, Palette.ACCENT)
        // 很暗的自定义颜色在深色主题上当前景也会被提亮
        Palette.apply(Settings.Appearance(accentColor = "#202020"))
        assertTrue(Themes.contrast(Palette.ACCENT_FG, Palette.BAR) >= 4.5)
    }

    @Test fun accentColorBumpsVersionButHistoryDoesNot() {
        val v0 = Palette.version
        Palette.apply(Settings.Appearance(accentColor = "#ff9e64"))
        assertEquals(v0 + 1, Palette.version)
        // 同一个颜色换个写法不算
        Palette.apply(Settings.Appearance(accentColor = "FF9E64"))
        assertEquals(v0 + 1, Palette.version)
        // 「最近使用」变了不触发重建
        Palette.apply(Settings.Appearance(accentColor = "#ff9e64", accentHistory = listOf("#ff9e64")))
        assertEquals(v0 + 1, Palette.version)
        Palette.apply(Settings.Appearance())
        assertEquals(v0 + 2, Palette.version)
    }

    @Test fun keyColorsNightIsExactAndOthersDerived() {
        assertEquals(Themes.NIGHT_KEYS, Themes.keyColors(Themes.NIGHT))
        for (t in Themes.ALL.filter { it != Themes.NIGHT }) {
            val k = Themes.keyColors(t)
            assertNotEquals(t.id, Themes.NIGHT_KEYS, k)
            assertNotEquals(t.id, k.cap, k.symbol)
        }
    }

    /** Liquid Glass：直接写在彩色底图上的字，12 个主题、底图上每个位置都要看得清 */
    @Test fun textStaysReadableOnGlassBackdrop() {
        val bad = ArrayList<String>()
        for (t in Themes.ALL) {
            Palette.apply(Settings.Appearance(theme = t.id, interfaceTheme = Settings.InterfaceTheme.LIQUID_GLASS))
            assertTrue(Palette.GLASS)
            val px = GlassBackdrop.pixels(45, 99).distinct()
            for ((name, c, min) in listOf(
                Triple("TEXT", Palette.TEXT, 4.5), Triple("TEXT_DIM", Palette.TEXT_DIM, 4.5),
                Triple("TEXT_3", Palette.TEXT_3, 4.5), Triple("ACCENT_FG", Palette.ACCENT_FG, 3.0), Triple("DANGER", Palette.DANGER, 3.0),
            )) {
                val worst = px.minOf { Themes.contrast(c, it) }
                if (worst < min) bad += "${t.id} $name %.2f".format(worst)
            }
        }
        assertEquals(emptyList<String>(), bad)
    }
}
