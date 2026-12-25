package dev.antty.ui

import dev.antty.settings.Settings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalImageTest {
    private fun place(fit: Settings.ImageFit) = TerminalImage.place(fit, 400, 200, 100f, 300f)

    @Test fun fillCoversAndCrops() = assertArrayEquals(floatArrayOf(-250f, 0f, 600f, 300f), place(Settings.ImageFit.FILL), 0.01f)
    @Test fun fitShowsWholePicture() = assertArrayEquals(floatArrayOf(0f, 125f, 100f, 50f), place(Settings.ImageFit.FIT), 0.01f)
    @Test fun stretchIgnoresRatio() = assertArrayEquals(floatArrayOf(0f, 0f, 100f, 300f), place(Settings.ImageFit.STRETCH), 0.01f)

    @Test fun blurKeepsFlatColor() {
        val px = ByteArray(8 * 5 * 4) { byteArrayOf(200.toByte(), 100, 3, 255.toByte())[it % 4] }
        assertArrayEquals(px, TerminalImage.gaussian(px, 8, 5, 2f))
    }

    /** 一个亮点糊开：中间变暗、四周变亮，上下左右对称 */
    @Test fun blurSpreadsEvenly() {
        val n = 11
        val px = ByteArray(n * n * 4)
        fun at(a: ByteArray, x: Int, y: Int) = a[(y * n + x) * 4].toInt() and 0xFF
        px[(5 * n + 5) * 4] = 255.toByte()
        val out = TerminalImage.gaussian(px, n, n, 1f)
        assertTrue(at(out, 5, 5) in 30..60)
        assertTrue(at(out, 6, 5) in 1 until at(out, 5, 5))
        assertEquals(at(out, 6, 5), at(out, 4, 5))
        assertEquals(at(out, 5, 6), at(out, 6, 5))
        assertEquals(0, at(out, 0, 0))
    }

    /** 不管图多亮（浅色主题多暗）、多不透明，玻璃上的字都有 4.5:1；图不碍事时不多掺 */
    @Test fun veilKeepsTextReadable() {
        try {
            for (t in Themes.ALL) {
                Palette.apply(Settings.Appearance(theme = t.id, interfaceTheme = Settings.InterfaceTheme.LIQUID_GLASS))
                val texts = listOf(Palette.TEXT, Palette.TEXT_DIM)
                val worst = if (t.dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
                for (o in listOf(0f, 0.35f, 1f)) {
                    val v = TerminalImage.veilFor(GlassScene.VEIL_BAR, worst, o, Palette.TERMINAL_BG, GlassScene.VEIL, texts)
                    assertTrue(v in GlassScene.VEIL_BAR..1f)
                    val ground = Themes.blend(Themes.blend(Palette.TERMINAL_BG, worst, o), GlassScene.VEIL, v)
                    texts.forEach { assertTrue("${t.id} $o $v", Themes.contrast(it, ground) >= 4.5) }
                }
            }
        } finally {
            Palette.apply(Settings.Appearance())
        }
    }
}
