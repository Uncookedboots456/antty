package dev.antty.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class SvgPathTest {
    private fun ends(d: String) = SvgPath.parse(d).filter { it.v.isNotEmpty() }.map { it.v.takeLast(2) }

    @Test fun relativeAndPackedNumbers() {
        assertEquals(listOf(listOf(15f, 6f), listOf(9f, 12f), listOf(15f, 18f)), ends("M15 6l-6 6 6 6"))
        assertEquals("MCC", SvgPath.parse("M0 0c1.1 0 1.7-.8 1.7-1.7 0-.5-.2-.9-.5-1.2").joinToString("") { it.op.toString() })
        // h / v 和 Z 之后回到起点
        assertEquals(listOf(7f, 8f), ends("M5 5h4v4zl2 3").last())
    }

    @Test fun arcsStayOnTheCircle() {
        // 半圆 + 半圆：每段终点到圆心都是半径，最后回到起点
        val pts = ends("M4 15a4 4 0 1 0 8 0a4 4 0 1 0-8 0")
        for (p in pts) assertEquals(4.0, hypot(p[0] - 8.0, p[1] - 15.0), 1e-3)
        assertEquals(4f, pts.last()[0], 1e-3f)
        // 方向：sweep = 1 从左经上到右（y 变小）
        assertTrue(ends("M5 20a7 7 0 0 1 14 0")[1][1] < 14f)
    }

    /** 每个画布图标都能读，坐标都在 24 格里 */
    @Test fun canvasIconsFitTheGrid() {
        for ((k, d) in Icon.CANVAS) for (s in SvgPath.parse(d)) for (v in s.v) assertTrue("$k $v", v in 1f..23f)
    }
}
