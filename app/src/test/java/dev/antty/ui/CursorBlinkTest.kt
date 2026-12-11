package dev.antty.ui

import dev.antty.ui.CursorBlink.FADE_MS
import dev.antty.ui.CursorBlink.IDLE_STOP_MS
import dev.antty.ui.CursorBlink.OFF_MS
import dev.antty.ui.CursorBlink.ON_MS
import dev.antty.ui.CursorBlink.PERIOD_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorBlinkTest {
    private val eps = 0.02f

    @Test fun 刚有活动时常亮() {
        assertEquals(1f, CursorBlink.alpha(0), 0f)
        assertEquals(1f, CursorBlink.alpha(ON_MS - 1), 0f)
        assertEquals(1f, CursorBlink.alpha(-50), 0f)
    }

    @Test fun 渐隐是平滑单调的() {
        var prev = 1f
        for (t in ON_MS..ON_MS + FADE_MS step 10) {
            val a = CursorBlink.alpha(t)
            assertTrue("t=$t a=$a prev=$prev", a <= prev + 1e-6f)
            prev = a
        }
        // 两端接得上，没有跳变
        assertEquals(1f, CursorBlink.alpha(ON_MS), eps)
        assertEquals(0f, CursorBlink.alpha(ON_MS + FADE_MS - 1), eps)
        val mid = CursorBlink.alpha(ON_MS + FADE_MS / 2)
        assertTrue(mid > 0.3f && mid < 0.7f)
    }

    @Test fun 暗段和渐现() {
        assertEquals(0f, CursorBlink.alpha(ON_MS + FADE_MS + 1), eps)
        assertEquals(0f, CursorBlink.alpha(ON_MS + FADE_MS + OFF_MS - 1), 0f)
        var prev = 0f
        for (t in ON_MS + FADE_MS + OFF_MS until PERIOD_MS step 10) {
            val a = CursorBlink.alpha(t)
            assertTrue(a >= prev - 1e-6f)
            prev = a
        }
        assertEquals(1f, CursorBlink.alpha(PERIOD_MS - 1), eps)
        assertEquals(1f, CursorBlink.alpha(PERIOD_MS), 0f)
    }

    @Test fun 闲置久了停在常亮() {
        assertEquals(1f, CursorBlink.alpha(IDLE_STOP_MS), 0f)
        assertEquals(1f, CursorBlink.alpha(IDLE_STOP_MS * 10), 0f)
        assertEquals(-1L, CursorBlink.nextFrameDelay(IDLE_STOP_MS))
        assertEquals(0L, IDLE_STOP_MS % PERIOD_MS)
    }

    @Test fun 平台期等到点再画_渐变时逐帧画() {
        assertEquals(ON_MS, CursorBlink.nextFrameDelay(0))
        assertEquals(ON_MS - 100, CursorBlink.nextFrameDelay(100))
        assertEquals(0L, CursorBlink.nextFrameDelay(ON_MS + 1))
        assertEquals(OFF_MS - 1, CursorBlink.nextFrameDelay(ON_MS + FADE_MS + 1))
        assertEquals(0L, CursorBlink.nextFrameDelay(PERIOD_MS - 1))
        // 等到点之后正好落在渐变开头
        val wake = 100 + CursorBlink.nextFrameDelay(100)
        assertEquals(0L, CursorBlink.nextFrameDelay(wake))
    }

    @Test fun 周期按比例缩放() {
        // 700ms 周期：ON 291、FADE 116、OFF 175（整数除法）；1800ms：ON 750、FADE 300、OFF 450
        assertEquals(1f, CursorBlink.alpha(290, 700), 0f)
        assertEquals(0f, CursorBlink.alpha(291 + 116 + 10, 700), 0f)
        assertEquals(1f, CursorBlink.alpha(749, 1800), 0f)
        assertEquals(0f, CursorBlink.alpha(750 + 300 + 100, 1800), 0f)
        assertEquals(750L, CursorBlink.nextFrameDelay(0, 1800))
        assertEquals(0L, CursorBlink.nextFrameDelay(760, 1800))
        // 闲置 25 个周期后停在常亮
        assertEquals(1f, CursorBlink.alpha(700L * 25, 700), 0f)
        assertEquals(-1L, CursorBlink.nextFrameDelay(700L * 25, 700))
        // 默认参数等于 1200ms 周期
        assertEquals(CursorBlink.alpha(600), CursorBlink.alpha(600, 1200), 0f)
    }
}
