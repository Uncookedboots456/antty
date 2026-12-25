package dev.antty.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class UiSpringTest {

    /** 按 [dt] 一步步走 [seconds] 秒，返回每一步的位置。 */
    private fun run(x0: Float, v0: Float, target: Float, omega: Float, dt: Float, seconds: Float): List<Float> {
        var x = x0
        var v = v0
        val out = mutableListOf<Float>()
        repeat((seconds / dt).toInt()) {
            val n = UiSpring.step(x, v, target, omega, dt)
            x = n[0]; v = n[1]
            out += x
        }
        return out
    }

    @Test
    fun 从静止出发单调靠近目标且不越过() {
        val xs = run(0f, 0f, 1f, 24f, 1f / 120, 0.5f)
        xs.zipWithNext().forEach { (a, b) -> assertTrue("后退了：$a → $b", b >= a - 1e-6f) }
        assertTrue(xs.all { it <= 1f + 1e-6f })
        assertEquals(1f, xs.last(), 0.01f)
    }

    @Test
    fun 九成大约在三点九除以欧米伽秒() {
        val dt = 1f / 1000
        val xs = run(0f, 0f, 1f, 24f, dt, 0.5f)
        val t90 = (xs.indexOfFirst { it >= 0.9f } + 1) * dt
        assertEquals(3.89f / 24f, t90, 0.005f)
    }

    @Test
    fun 欠阻尼越过一点再停在目标且步长不影响结果() {
        var s = floatArrayOf(0f, 0f)
        var max = 0f
        repeat(1000) { s = UiSpring.step(s[0], s[1], 1f, 24f, 1f / 1000, 0.55f); max = maxOf(max, s[0]) }
        assertTrue("越过 $max", max in 1.05f..1.2f)
        assertEquals(1f, s[0], 0.002f)
        var few = floatArrayOf(0f, 0f)
        repeat(5) { few = UiSpring.step(few[0], few[1], 1f, 24f, 0.02f, 0.55f) }
        var many = floatArrayOf(0f, 0f)
        repeat(100) { many = UiSpring.step(many[0], many[1], 1f, 24f, 0.001f, 0.55f) }
        assertEquals(many[0], few[0], 0.001f)
    }

    @Test
    fun 步长不影响结果() {
        // 解析解：走一步 0.1 秒和走 100 步 0.001 秒结果一样（掉帧时不会走歪）
        val big = UiSpring.step(0.2f, 3f, 1f, 30f, 0.1f)
        var x = 0.2f
        var v = 3f
        repeat(100) { val n = UiSpring.step(x, v, 1f, 30f, 0.001f); x = n[0]; v = n[1] }
        assertEquals(big[0], x, 1e-4f)
        assertEquals(big[1], v, 1e-3f)
    }

    @Test
    fun 中途换目标时位置和速度连续() {
        // 展开到一半就收起：换目标那一刻位置不跳，之后从当前速度减速再折返
        var x = 0f
        var v = 0f
        repeat(10) { val n = UiSpring.step(x, v, 1f, 24f, 1f / 120); x = n[0]; v = n[1] }
        assertTrue(v > 0f)
        val n = UiSpring.step(x, v, 0f, 30f, 1f / 120)
        assertTrue("位置跳了", abs(n[0] - x) < 0.05f)
        assertEquals(0f, run(n[0], n[1], 0f, 30f, 1f / 120, 1f).last(), 0.005f)
    }
}
