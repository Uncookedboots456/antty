package dev.antty.bridge

import dev.antty.bridge.ApprovalCenter.Decision
import dev.antty.bridge.ApprovalCenter.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ApprovalCenterTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val center = ApprovalCenter(scope, timeoutSec = 1)

    @After fun tearDown() = scope.cancel()

    @Test fun allowOnceIsNotRemembered() = runBlocking {
        val p = center.check("s1", "su", listOf("-c", "id"))!!
        center.decide(p.id, Decision.ALLOW_ONCE)
        assertEquals(Outcome.Allowed, center.await(p.id))
        assertNotNull(center.check("s1", "su", listOf("-c", "id")))
    }

    @Test fun decisionBeforeWaitIsNotLost() = runBlocking {
        // Agent 先拿到「待批准」，用户在它调用 antty wait 之前就批准了
        val p = center.check("s1", "adb", listOf("devices"))!!
        center.decide(p.id, Decision.ALLOW_ONCE)
        assertEquals(Outcome.Allowed, center.await(p.id))
    }

    @Test fun sessionGrantStaysInSession() {
        val p = center.check("s1", "su", listOf("-c", "id"))!!
        center.decide(p.id, Decision.ALLOW_SESSION)
        assertNull(center.check("s1", "su", listOf("-c", "id")))
        assertNotNull(center.check("s2", "su", listOf("-c", "id")))
    }

    @Test fun globalIsDowngradedWhenNotEnabled() {
        val p = center.check("s1", "su", listOf("-c", "id"))!!
        center.decide(p.id, Decision.ALLOW_GLOBAL)
        assertNotNull(center.check("s2", "su", listOf("-c", "id")))
    }

    @Test fun timeoutDenies() = runBlocking {
        val p = center.check("s1", "su", listOf("-c", "id"))!!
        assertEquals(Outcome.Denied("timeout"), center.await(p.id))
    }

    @Test fun userDenies() = runBlocking {
        val p = center.check("s1", "adb", listOf("shell", "pm", "uninstall", "x"))!!
        assertEquals(ApprovalCenter.Risk.HIGH, p.risk)
        val w = async { center.await(p.id) }
        center.decide(p.id, Decision.DENY)
        assertEquals(Outcome.Denied("user_denied"), w.await())
    }

    @Test fun endingSessionDropsGrantsAndPending() = runBlocking {
        val g = center.check("s1", "su", listOf("-c", "id"))!!
        center.decide(g.id, Decision.ALLOW_SESSION)
        val p = center.check("s1", "adb", listOf("devices"))!!
        center.endSession("s1")
        assertEquals(Outcome.Denied("session_ended"), center.await(p.id))
        assertNotNull(center.check("s1", "su", listOf("-c", "id")))
    }

    @Test fun grantKeyUsesFirstTwoArgs() {
        assertEquals("adb shell pm", ApprovalCenter.grantKey("adb", listOf("shell", "pm", "list", "packages")))
    }
}
