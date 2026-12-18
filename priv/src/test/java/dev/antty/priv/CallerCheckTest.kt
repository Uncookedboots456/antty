package dev.antty.priv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerCheckTest {
    private val names = mutableMapOf(100 to "dev.antty", 200 to "dev.antty:priv", 300 to "dev.antty")

    @Test fun knownPidOnlyAllowsThatPid() {
        val c = PrivHelper.CallerCheck(100, 10123, "dev.antty") { names[it] }
        assertTrue(c.allows(100, 10123))
        assertFalse(c.allows(100, 2000))
        // pid 由 Intent 给定时不再按进程名认别的进程
        names.remove(100)
        assertFalse(c.allows(300, 10123))
    }

    @Test fun unknownPidPinsTheFirstMainProcess() {
        val c = PrivHelper.CallerCheck(-1, 10123, "dev.antty") { names[it] }
        // 同 uid 但不是主进程：不认
        assertFalse(c.allows(200, 10123))
        assertTrue(c.allows(100, 10123))
        assertEquals(100, c.pinned)
        // 主进程还在：另一个自称主进程的不认
        assertFalse(c.allows(300, 10123))
        assertFalse(c.allows(100, 10999))
    }

    @Test fun repinsAfterTheMainProcessIsGone() {
        val c = PrivHelper.CallerCheck(-1, 10123, "dev.antty") { names[it] }
        assertTrue(c.allows(100, 10123))
        names.remove(100)
        assertTrue(c.allows(300, 10123))
        assertEquals(300, c.pinned)
        assertFalse(c.allows(100, 10123))
    }

    @Test fun noProcessNameMeansNoPinning() {
        val c = PrivHelper.CallerCheck(-1, 10123, null) { names[it] }
        assertFalse(c.allows(100, 10123))
    }
}
