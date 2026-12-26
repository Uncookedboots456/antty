package dev.antty.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewportTest {
    /** 一加 12 竖屏的样子：1440 宽，字号 11 时一格 26×58 */
    private fun phone(cols: Int, rows: Int, height: Int = 2600) = Viewport(8).apply {
        width = 1440
        this.height = height
        this.cols = cols
        this.rows = rows
        cellW = 26f
        cellH = 58f
    }

    private fun Viewport.rest(base: Int = 26) = apply {
        val w = restCell(base)
        cellH = 58f * w / 26
        cellW = w.toFloat()
        clamp()
    }

    @Test fun wideGridShrinksToFitTheWidth() {
        val v = phone(120, 40).rest()
        assertEquals(11f, v.cellW, 0f) // (1440 - 16) / 120
        assertFalse(v.overflowX)
        assertFalse(v.overflowY)
        // 放得下就不缩
        assertEquals(26, phone(54, 50).restCell(26))
    }

    @Test fun leftoverIsSplitBetweenBothSides() {
        // (1440 - 16 - 54 × 26) / 2 = 10
        assertEquals(18f, phone(54, 40).rest().x, 0f)
        val centered = phone(30, 10).rest()
        assertEquals((1440 - 30 * 26) / 2f, centered.x, 0.01f)
        assertEquals(8f, centered.y, 0f)
    }

    @Test fun zoomKeepsTheCharacterUnderTheFingers() {
        val v = phone(120, 40).rest()
        v.zoom(700f, 400f, v.cellW * 2, v.cellH * 2)
        val col = v.colAt(700f)
        val gx = (700f - v.x) / v.cellW
        v.zoom(700f, 400f, v.cellW * 1.5f, v.cellH * 1.5f)
        assertEquals(gx, (700f - v.x) / v.cellW, 0.01f)
        assertEquals(col, v.colAt(700f))
    }

    @Test fun panStopsAtTheEdges() {
        val v = phone(120, 40).rest()
        v.zoom(0f, 0f, 33f, 74f)
        v.pan(9999f, 9999f)
        assertEquals(8f, v.x, 0f)
        assertEquals(8f, v.y, 0f)
        assertFalse(v.canPan(10f, 0f))
        assertTrue(v.canPan(-10f, 0f))
        v.pan(-99999f, 0f)
        assertEquals(1440 - 8 - 120 * 33f, v.x, 0.01f)
        assertFalse(v.canPan(-10f, 0f))
        // 试探不留下痕迹
        assertEquals(1440 - 8 - 120 * 33f, v.x, 0.01f)
    }

    @Test fun revealMovesOnlyWhenNeeded() {
        val v = phone(120, 40).rest()
        v.zoom(0f, 0f, 33f, 74f)
        v.pan(9999f, 9999f)
        assertEquals(v.x to v.y, v.reveal(10, 5))
        val (x, _) = v.reveal(100, 5)
        assertTrue(x < v.x)
        val right = x + 101 * v.cellW
        assertTrue("光标右边还留着空：$right", right <= 1440 - 33 * 4 + 1)
        // 最后一列：到边为止，不露空
        assertEquals(1440 - 8 - 120 * 33f, v.reveal(119, 0).first, 0.01f)
    }

    @Test fun revealGoesBackToTheLeftWhenItCan() {
        val v = phone(120, 40).rest()
        v.zoom(0f, 0f, 33f, 74f)
        val (x, _) = v.reveal(100, 5)
        v.pan(x - v.x, 0f)
        assertTrue(v.x < 0)
        // 回车后光标回到行首附近：靠左，不是只露出光标
        assertEquals(8f, v.reveal(9, 6).first, 0f)
        // 还在右边时不乱动
        assertEquals(v.x, v.reveal(95, 5).first, 0f)
    }

    @Test fun zoomTargetShowsTheCursorAndLeavesTheViewAlone() {
        val v = phone(120, 40, height = 1200).rest()
        val before = listOf(v.x, v.y, v.cellW, v.cellH)
        for ((col, row) in listOf(3 to 39, 80 to 20, 119 to 0)) {
            val (x, y) = v.zoomTarget(720f, 600f, 33f, 74f, col to row)
            assertEquals(before, listOf(v.x, v.y, v.cellW, v.cellH))
            val u = phone(120, 40, height = 1200).rest()
            u.zoom(720f, 600f, 33f, 74f)
            u.pan(x - u.x, y - u.y)
            assertEquals("终点在允许的范围里", x, u.x, 0.01f)
            assertEquals(y, u.y, 0.01f)
            assertTrue(u.x + col * 33 >= 0 && u.x + (col + 1) * 33 <= 1440)
            assertTrue(u.y + row * 74 >= 0 && u.y + (row + 1) * 74 <= 1200)
        }
        // 没有光标：中间的字不动
        val (x, _) = v.zoomTarget(720f, 600f, 33f, 74f, null)
        assertEquals((720f - v.x) / v.cellW, (720f - x) / 33f, 0.01f)
    }

    @Test fun keyboardCoversRowsButTheCursorCanBeRevealed() {
        // 固定 54×44，弹出键盘后只剩 24 行的高度：画布不缩，移上去露出最后一行
        val v = phone(54, 44, height = 1400).rest()
        assertEquals(26f, v.cellW, 0f)
        assertTrue(v.overflowY)
        val (_, y) = v.reveal(3, 43)
        assertTrue(y < 0)
        assertTrue(y + 44 * v.cellH <= 1400)
    }

    @Test fun fontStepOnlyWhenItShows() {
        // 锁定「现在的大小」：正好铺满，改大放不下，改小看得出
        val full = phone(55, 49).apply { width = 55 * 24 + 16 + 10 }
        assertFalse(full.fontStepShows(24, 10, 11))
        assertTrue(full.fontStepShows(24, 10, 9))
        // 缩小过之后能改回来
        assertTrue(full.fontStepShows(22, 9, 10))
        // 已经缩小着显示：改大改小都一样
        val wide = phone(120, 40)
        assertFalse(wide.fontStepShows(24, 10, 11))
        assertFalse(wide.fontStepShows(24, 10, 9))
        // 两边有空
        assertTrue(phone(20, 24).fontStepShows(24, 10, 11))
    }

    @Test fun fullscreenProgramsGetEnoughColumns() {
        // 一加 12 竖屏，能用的宽 1376、收起键盘高 2450，格子高宽比 2.08
        fun cell(w: Int, h: Int, cols: Int = 50) = Viewport.fullscreenCell(w, h, cols, 12, 50f / 24, 14)
        val cap = cell(1376, 2450)
        assertEquals(27, cap)
        assertTrue(1376 / cap >= 50)
        // 默认字号 11 一格 26 像素，不受影响
        assertTrue(cap >= 26)
        // 横屏：列够了，由行数管
        val land = cell(3000, 780)
        assertEquals(31, land)
        assertTrue(780 / (land * 50 / 24) >= 12)
        // 窗口太窄、要的列太多：不小于看得清的下限
        assertEquals(14, cell(600, 2450, cols = 100))
    }

    @Test fun limits() {
        val v = phone(120, 40)
        assertEquals(11, v.restCell(26))
        assertEquals(104, v.maxCell(26))
        // 竖屏时整宽就是最小
        assertEquals(11, v.minCell(26))
        // 横屏矮：要看见所有行，得比整宽更小
        val land = Viewport(8).apply { width = 3000; height = 900; cols = 80; rows = 24; cellW = 26f; cellH = 58f }
        assertEquals(26, land.restCell(26))
        assertTrue(land.minCell(26) * 58f / 26 * 24 <= 900 - 16)
        // 窗口还没布局：不缩
        assertEquals(26, Viewport(8).apply { cols = 200 }.restCell(26))
    }

    @Test fun cellLookupIsClamped() {
        val v = phone(80, 24).rest()
        assertEquals(0, v.colAt(-50f))
        assertEquals(79, v.colAt(5000f))
        assertEquals(23, v.rowAt(2500f))
        assertFalse(v.inGrid(700f, 2500f))
        assertTrue(v.inGrid(700f, 100f))
    }
}
