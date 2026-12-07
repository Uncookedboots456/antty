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
        assertEquals(Themes.NIGHT.divider, Palette.DIVIDER)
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
            Palette.apply(Settings.Appearance(theme = t.id, accent = Settings.Accent.MIKU))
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
}
