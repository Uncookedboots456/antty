package dev.antty.bridge

import dev.antty.bridge.ApprovalCenter.Claim
import dev.antty.bridge.ApprovalCenter.Decision
import dev.antty.bridge.ApprovalCenter.Risk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalCenterTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val center = ApprovalCenter(scope, timeoutSec = 1)

    @After fun tearDown() = scope.cancel()

    private val getModel = listOf("shell", "getprop", "ro.product.model")
    /** 一条普通风险、能记住的命令（adb devices 现在由 App 直接回答，不再审批）。 */
    private val touch = listOf("shell", "touch", "/sdcard/x")

    private fun op(target: String, argv: List<String>) = (Facades.parse(target, argv) as Parsed.Op).op
    private fun ApprovalCenter.check(s: String, target: String, argv: List<String>) = check(s, op(target, argv))

    private fun allowed(c: Claim) = assertTrue("expected Run, got $c", c is Claim.Run)

    @Test fun allowOnceIsNotRemembered() = runBlocking {
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_ONCE)
        allowed(center.claim(p.id, "s1"))
        assertNotNull(center.check("s1", "adb", getModel))
    }

    @Test fun decisionBeforeWaitIsNotLost() = runBlocking {
        // Agent 先拿到「待批准」，用户在它调用 antty wait 之前就批准了
        val p = center.check("s1", "adb", touch)!!
        center.decide(p.id, Decision.ALLOW_ONCE)
        allowed(center.claim(p.id, "s1"))
    }

    @Test fun approvalIsClaimedOnlyOnce() = runBlocking {
        // 「允许一次」就是一次：同一个编号 wait 两次不能执行两次
        val p = center.check("s1", "adb", touch)!!
        center.decide(p.id, Decision.ALLOW_ONCE)
        allowed(center.claim(p.id, "s1"))
        assertEquals(Claim.Denied("unknown_request"), center.claim(p.id, "s1"))
    }

    @Test fun otherSessionCannotClaim() = runBlocking {
        val p = center.check("s1", "adb", touch)!!
        center.decide(p.id, Decision.ALLOW_ONCE)
        assertEquals(Claim.Denied("unknown_request"), center.claim(p.id, "s2"))
        // 别的会话来试过之后，发出请求的会话照样能领取
        allowed(center.claim(p.id, "s1"))
    }

    @Test fun cancelledWaitDoesNotConsumeRequest() = runBlocking {
        // Agent 的 antty wait 被它自己的工具超时杀掉，之后重新 wait 还能拿到结果
        val c = ApprovalCenter(scope, timeoutSec = 30)
        val p = c.check("s1", "adb", touch)!!
        val first = async { c.claim(p.id, "s1") }
        delay(100)
        first.cancelAndJoin()
        c.decide(p.id, Decision.ALLOW_ONCE)
        allowed(c.claim(p.id, "s1"))
    }

    @Test fun sessionGrantStaysInSession() {
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_SESSION)
        assertNull(center.check("s1", "adb", getModel))
        assertNotNull(center.check("s2", "adb", getModel))
    }

    @Test fun grantCoversOnlyTheExactCommand() {
        // 第一版按完整命令记住：批准一个不能放行一类
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_SESSION)
        assertNotNull(center.check("s1", "adb", listOf("shell", "getprop", "persist.sys.usb.config")))
        assertNotNull(center.check("s1", "adb", getModel + "x"))
        assertNotNull(center.check("s1", "adb", listOf("exec-out", "getprop", "ro.product.model")))
        // adb shell 把参数用空格拼成一条：参数怎么分在设备上是同一条命令，记住的也是同一条
        assertNull(center.check("s1", "adb", listOf("shell", "getprop ro.product.model")))
        assertNull(center.check("s1", "adb", listOf("-s", "antty", "shell", "-T", "getprop", "ro.product.model")))
    }

    @Test fun highRiskIsNeverRemembered() {
        val su = center.check("s1", "su", listOf("-c", "id"))!!
        assertEquals(Risk.HIGH, su.risk)
        assertFalse(su.assessment.rememberable)
        center.decide(su.id, Decision.ALLOW_SESSION)
        assertNotNull(center.check("s1", "su", listOf("-c", "id")))

        val pm = center.check("s1", "adb", listOf("shell", "pm", "uninstall", "com.x"))!!
        center.decide(pm.id, Decision.ALLOW_SESSION)
        assertNotNull(center.check("s1", "adb", listOf("shell", "pm", "uninstall", "com.x")))
        val install = center.check("s1", "adb", listOf("install", "-r", "x.apk"))!!
        assertFalse(install.assessment.rememberable)
        center.decide(install.id, Decision.ALLOW_SESSION)
        assertNotNull(center.check("s1", "adb", listOf("install", "-r", "x.apk")))
        assertTrue(center.remembered.value.sessions.isEmpty())
    }

    @Test fun globalIsDowngradedWhenNotEnabled() {
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_GLOBAL)
        assertNull(center.check("s1", "adb", getModel))
        assertNotNull(center.check("s2", "adb", getModel))
    }

    @Test fun globalWhenEnabled() {
        center.allowGlobal = true
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_GLOBAL)
        assertNull(center.check("s2", "adb", getModel))
    }

    @Test fun timeoutDenies() = runBlocking {
        val p = center.check("s1", "su", listOf("-c", "id"))!!
        assertEquals(Claim.Denied("timeout"), center.claim(p.id, "s1"))
    }

    @Test fun userDenies() = runBlocking {
        val p = center.check("s1", "adb", listOf("shell", "pm", "uninstall", "x"))!!
        assertEquals(Risk.HIGH, p.risk)
        assertEquals("Uninstall app", p.assessment.reason)
        assertEquals("uninstall_app", p.assessment.code)
        val w = async { center.claim(p.id, "s1") }
        delay(50)
        center.decide(p.id, Decision.DENY)
        assertEquals(Claim.Denied("user_denied"), w.await())
    }

    @Test fun endingSessionDropsGrantsAndPending() = runBlocking {
        val g = center.check("s1", "adb", getModel)!!
        center.decide(g.id, Decision.ALLOW_SESSION)
        assertEquals(1, center.remembered.value.sessions["s1"]?.size)
        val p = center.check("s1", "adb", touch)!!
        center.endSession("s1")
        assertEquals(Claim.Denied("unknown_request"), center.claim(p.id, "s1"))
        assertNotNull(center.check("s1", "adb", getModel))
        assertTrue(center.remembered.value.sessions.isEmpty())
    }

    @Test fun revokeUpdatesRemembered() {
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_SESSION)
        center.revoke("s1", ApprovalCenter.grantKey(op("adb", getModel)))
        assertTrue(center.remembered.value.sessions.isEmpty())
        assertNotNull(center.check("s1", "adb", getModel))
    }

    @Test fun grantKeyIsTheNormalisedCommand() {
        assertEquals("adb shell pm list packages", ApprovalCenter.grantKey(op("adb", listOf("shell", "pm", "list", "packages"))))
        assertEquals(ApprovalCenter.grantKey(op("adb", listOf("shell", "a b"))), ApprovalCenter.grantKey(op("adb", listOf("shell", "a", "b"))))
        // 不经 shell 的子命令按参数加引号：参数边界不同就是不同的命令
        assertNotEquals(ApprovalCenter.grantKey(op("adb", listOf("logcat", "-s", "a b"))), ApprovalCenter.grantKey(op("adb", listOf("logcat", "-s", "a", "b"))))
        assertEquals("su -c 'id; whoami'", ApprovalCenter.grantKey(op("su", listOf("-c", "id; whoami"))))
    }

    // ---- 全局授权（设置页 06：允许记成「全局」，默认关闭） ----

    private val modelKey = ApprovalCenter.grantKey(op("adb", getModel))

    @Test fun globalOffRemembersOnlyInSession() {
        // 设置里没打开全局时，ALLOW_GLOBAL 按「仅本会话」处理，不会悄悄变成全局
        assertFalse(center.allowGlobal)
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_GLOBAL)
        assertNull(center.check("s1", "adb", getModel))
        assertNotNull(center.check("s2", "adb", getModel))
        assertTrue(center.remembered.value.global.isEmpty())
        assertEquals(setOf(modelKey), center.remembered.value.sessions["s1"])
    }

    @Test fun globalOnAllowsOtherSessions() {
        center.allowGlobal = true
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_GLOBAL)
        assertNull(center.check("s1", "adb", getModel))
        assertNull(center.check("s2", "adb", getModel))
        assertNull(center.check("s3", "adb", getModel))
        assertEquals(setOf(modelKey), center.remembered.value.global)
        assertTrue(center.remembered.value.sessions.isEmpty())
        // 也只放行一模一样的命令
        assertNotNull(center.check("s2", "adb", listOf("shell", "getprop", "ro.serialno")))
    }

    @Test fun turningGlobalOffClearsGlobalGrants() {
        center.allowGlobal = true
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_GLOBAL)
        assertEquals(setOf(modelKey), center.remembered.value.global)

        center.allowGlobal = false
        assertTrue(center.remembered.value.global.isEmpty())
        assertNotNull(center.check("s1", "adb", getModel))
        assertNotNull(center.check("s2", "adb", getModel))

        // 再打开也不会让旧授权复活
        center.allowGlobal = true
        assertTrue(center.remembered.value.global.isEmpty())
        assertNotNull(center.check("s2", "adb", getModel))
    }

    @Test fun turningGlobalOffKeepsSessionGrants() {
        center.allowGlobal = true
        val p = center.check("s1", "adb", getModel)!!
        center.decide(p.id, Decision.ALLOW_SESSION)
        center.allowGlobal = false
        assertNull(center.check("s1", "adb", getModel))
        assertEquals(setOf(modelKey), center.remembered.value.sessions["s1"])
    }

    @Test fun restoreGlobalIgnoredWhenOff() {
        center.restoreGlobal(listOf(modelKey))
        assertTrue(center.remembered.value.global.isEmpty())
        assertNotNull(center.check("s1", "adb", getModel))
        // 之后再打开，之前那次恢复也不算数
        center.allowGlobal = true
        assertNotNull(center.check("s1", "adb", getModel))
    }

    @Test fun restoreGlobalWorksWhenOn() {
        val c = ApprovalCenter(scope, timeoutSec = 1, allowGlobal = true)
        c.restoreGlobal(listOf(modelKey))
        assertEquals(setOf(modelKey), c.remembered.value.global)
        assertNull(c.check("s1", "adb", getModel))
        assertNull(c.check("s2", "adb", getModel))
        // 撤销全局授权（sessionId 为 null）
        c.revoke(null, modelKey)
        assertTrue(c.remembered.value.global.isEmpty())
        assertNotNull(c.check("s1", "adb", getModel))
    }

    @Test fun restoredHighRiskStillNeedsApproval() {
        // 落盘的文件被改过、或者规则变严之前记过：高风险命令照样每次都问
        center.allowGlobal = true
        val su = ApprovalCenter.grantKey(op("su", listOf("-c", "id")))
        val uninstall = ApprovalCenter.grantKey(op("adb", listOf("shell", "pm", "uninstall", "com.x")))
        center.restoreGlobal(listOf(su, uninstall))
        assertNotNull(center.check("s1", "su", listOf("-c", "id")))
        assertNotNull(center.check("s1", "adb", listOf("shell", "pm", "uninstall", "com.x")))
    }

    @Test fun highRiskAllowGlobalIsNotRemembered() {
        center.allowGlobal = true
        val p = center.check("s1", "su", listOf("-c", "id"))!!
        center.decide(p.id, Decision.ALLOW_GLOBAL)
        assertNotNull(center.check("s2", "su", listOf("-c", "id")))
        assertTrue(center.remembered.value.global.isEmpty())
    }
}
