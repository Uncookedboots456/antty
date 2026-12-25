package dev.antty.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SplashMotionTest {
    @Test
    fun startsStillAndLandsBeforeHandover() {
        for (f in listOf(SplashMotion::tuck, SplashMotion::fly, SplashMotion::tail, SplashMotion::reveal)) {
            assertEquals(0f, f(0f), 0f)
            assertEquals(1f, f(SplashMotion.LAND_MS), 0f)
        }
        assertEquals(1f, SplashMotion.calm(SplashMotion.CALM_MS), 0f)
    }

    @Test
    fun strokesTuckInBeforeTakeoffAndTailFollowsHead() {
        assertTrue(SplashMotion.tuck(110f) > .8f)
        var e = 0f
        while (e <= SplashMotion.LAND_MS) {
            assertTrue(SplashMotion.tail(e) <= SplashMotion.fly(e))
            e += 4
        }
    }

    @Test
    fun installFillsDotThenArmThenStem() {
        assertEquals(Triple(0f, 0f, 0f), SplashMotion.fill(0f))
        val (dot, arm, stem) = SplashMotion.fill(.4f)
        assertEquals(1f, dot, 0f)
        assertTrue(arm > 0f && arm < 1f)
        assertEquals(0f, stem, 0f)
        assertEquals(Triple(1f, 1f, 1f), SplashMotion.fill(1f))
    }
}
