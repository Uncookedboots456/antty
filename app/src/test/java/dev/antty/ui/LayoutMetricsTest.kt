package dev.antty.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutMetricsTest {

    @Test
    fun 窗口宽度分档与矮屏判断准确() {
        assertEquals(LayoutMetrics.WidthClass.NARROW, LayoutMetrics(320, 640).widthClass)
        assertEquals(LayoutMetrics.WidthClass.COMPACT, LayoutMetrics(360, 800).widthClass)
        assertEquals(LayoutMetrics.WidthClass.COMPACT, LayoutMetrics(412, 915).widthClass)
        assertEquals(LayoutMetrics.WidthClass.MEDIUM, LayoutMetrics(600, 960).widthClass)
        assertEquals(LayoutMetrics.WidthClass.MEDIUM, LayoutMetrics(839, 960).widthClass)
        assertEquals(LayoutMetrics.WidthClass.EXPANDED, LayoutMetrics(840, 1200).widthClass)
        assertEquals(LayoutMetrics.WidthClass.EXPANDED, LayoutMetrics(1120, 760).widthClass)

        assertTrue(LayoutMetrics(915, 412).isShort)
        assertFalse(LayoutMetrics(412, 915).isShort)
    }

    @Test
    fun 设置页宽屏居中限宽单栏且窄屏收紧外边距() {
        val narrow = LayoutMetrics(320, 640)
        assertEquals(320, narrow.settingsColumnWidthDp)
        assertEquals(12, narrow.settingsHorizontalPaddingDp)
        assertEquals(296, narrow.settingsContentWidthDp)

        val phone = LayoutMetrics(412, 915)
        assertEquals(412, phone.settingsColumnWidthDp)
        assertEquals(16, phone.settingsHorizontalPaddingDp)
        assertEquals(380, phone.settingsContentWidthDp)

        val tablet = LayoutMetrics(1120, 760)
        assertEquals(LayoutMetrics.SETTINGS_MAX_WIDTH_DP, tablet.settingsColumnWidthDp)
        assertEquals(16, tablet.settingsHorizontalPaddingDp)
        assertEquals(LayoutMetrics.SETTINGS_MAX_WIDTH_DP - 32, tablet.settingsContentWidthDp)
        // 行数值最大宽不再随 1120dp 屏宽拉成 450dp
        assertTrue(tablet.rowValueMaxWidthDp <= 260)
        assertTrue(narrow.rowValueMaxWidthDp >= 96)
    }

    @Test
    fun 主题网格与色板随内容宽保持协调比例() {
        val narrow = LayoutMetrics(320, 640)
        val phone = LayoutMetrics(412, 915)
        val tablet = LayoutMetrics(1120, 760)

        assertEquals(2, narrow.themeColumns)
        assertEquals(3, phone.themeColumns)
        assertEquals(4, tablet.themeColumns)

        for (m in listOf(narrow, phone, tablet)) {
            assertTrue("themeShotHeightDp=${m.themeShotHeightDp}", m.themeShotHeightDp in 60..84)
            assertTrue("ansiCellHeightDp=${m.ansiCellHeightDp}", m.ansiCellHeightDp in 34..46)
        }
        assertEquals(4, narrow.ansiGapDp)
        assertEquals(6, phone.ansiGapDp)
    }

    @Test
    fun 选项卡片极窄屏5格折成3加2_宽屏3格不再拉成扁条() {
        val narrow = LayoutMetrics(320, 640)
        val phone = LayoutMetrics(412, 915)
        val tablet = LayoutMetrics(1120, 760)

        assertEquals(3, narrow.optionCardColumns(5))
        assertEquals(5, phone.optionCardColumns(5))
        assertEquals(5, tablet.optionCardColumns(5))
        assertEquals(3, narrow.optionCardColumns(3))

        // 手机上维持 52dp，平板 3 张卡提高预览区高度防止 6:1 拉扁
        assertEquals(52, phone.optionPreviewHeightDp(5))
        assertEquals(52, phone.optionPreviewHeightDp(3))
        assertTrue(tablet.optionPreviewHeightDp(3) in 64..72)
    }

    @Test
    fun 批准卡片宽屏限宽且矮屏限制命令高度() {
        val phone = LayoutMetrics(412, 915)
        val tablet = LayoutMetrics(1120, 760)
        val landscape = LayoutMetrics(915, 412)

        assertEquals(388, phone.approvalCardWidthDp)
        assertEquals(LayoutMetrics.APPROVAL_CARD_MAX_WIDTH_DP, tablet.approvalCardWidthDp)
        assertTrue(landscape.approvalCommandMaxHeightDp < phone.approvalCommandMaxHeightDp)
    }

    @Test
    fun 键盘竖屏保持原尺寸_又矮又窄按比例压缩_手机横屏换排法() {
        val portrait = LayoutMetrics(412, 915).keyboardSpec()
        assertEquals(1f, portrait.scale, 0.001f)
        assertEquals(44, portrait.rowHeightDp(44))
        assertEquals(6, portrait.rowGapDp)

        // 手机横屏：5 行、键高 38，展开后也给终端留 ≥ 110dp
        assertTrue(LayoutMetrics(915, 412).wideKeyboard)
        assertFalse(LayoutMetrics(412, 412).wideKeyboard)
        assertFalse(LayoutMetrics(1120, 760).wideKeyboard)
        val wide = LayoutMetrics(915, 412).keyboardSpec()
        assertEquals(38, wide.rowHeightDp(38))
        for ((w, h) in listOf(915 to 412, 800 to 360, 640 to 336)) {
            val s = LayoutMetrics(w, h).keyboardSpec()
            assertTrue("$h: ${s.rowHeightDp(38)}", s.rowHeightDp(38) >= 32)
            val kb = s.topPadDp + s.bottomPadDp + s.rowGapDp * 4 + s.rowHeightDp(38) * 5
            assertTrue("$h: kb=$kb", h - LayoutMetrics.MAIN_TOP_BAR_DP - kb >= 100)
        }

        // 上下分屏（又矮又窄）：仍是竖屏排法压缩
        val landscape = LayoutMetrics(412, 412).keyboardSpec()
        assertTrue("scale=${landscape.scale}", landscape.scale < 0.75f)
        assertTrue(landscape.rowHeightDp(44) in 24..34)
        // 压缩后 8 行总高应为终端留出足够空间
        val baseHeights = listOf(38, 38, 40, 44, 44, 44, 44, 38)
        val totalKb = landscape.topPadDp + landscape.bottomPadDp + landscape.rowGapDp * 7 +
            baseHeights.sumOf { landscape.rowHeightDp(it) }
        val remainForTerminal = 412 - LayoutMetrics.MAIN_TOP_BAR_DP - totalKb
        assertTrue("totalKb=$totalKb, remain=$remainForTerminal", remainForTerminal >= 110)
    }

    @Test
    fun 取色器方块在宽屏和手机横屏下保持合理高度() {
        val phone = LayoutMetrics(412, 915)
        val tablet = LayoutMetrics(1120, 760)
        val landscape = LayoutMetrics(915, 412)

        assertEquals(168, phone.colorPickerSvHeightDp)
        assertTrue(tablet.colorPickerSvHeightDp in 200..224)
        assertTrue(landscape.colorPickerSvHeightDp in 104..140)
    }
}
