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

    @Test fun withdrawOnlyByOwnerAndOnlyWhileWaiting() = runBlocking {
        val p = center.check("s1", "adb", touch)!!
        assertFalse(center.withdraw(p.id, "s2"))
        assertTrue(center.withdraw(p.id, "s1"))
        assertTrue(center.pending.value.isEmpty())
        assertEquals(Claim.Denied("withdrawn"), center.claim(p.id, "s1"))
        // 已经有结果的不能撤回
        val q = center.check("s1", "adb", touch)!!
        center.decide(q.id, Decision.ALLOW_ONCE)
        assertFalse(center.withdraw(q.id, "s1"))
        allowed(center.claim(q.id, "s1"))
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

    // ---- 前缀规则（architecture.md 2.7） ----

    private val listPkgs = listOf("shell", "pm", "list", "packages")

    private fun rememberPrefix(c: ApprovalCenter, session: String, argv: List<String>, d: Decision = Decision.ALLOW_SESSION): PrefixRule {
        val p = c.check(session, "adb", argv)!!
        val rule = p.prefix!!
        c.decide(p.id, d, prefix = true)
        return rule
    }

    @Test fun prefixCoversLongerSimpleCommands() {
        val rule = rememberPrefix(center, "s1", listPkgs)
        assertEquals("adb shell pm list packages", rule.key)
        assertEquals("adb shell pm list packages …", rule.display)
        assertTrue(rule.readOnly)
        assertNull(center.check("s1", "adb", listPkgs + "-3"))
        assertNull(center.check("s1", "adb", listOf("shell", "pm list packages -3 -f")))
        // 匹配用解析后的命令：引号怎么分、全局选项都不影响
        assertNull(center.check("s1", "adb", listOf("-s", "antty", "shell", "-T", "pm", "list", "packages", "com.android")))
        // 别的会话、别的子命令、exec-out 都不算
        assertNotNull(center.check("s2", "adb", listPkgs + "-3"))
        assertNotNull(center.check("s1", "adb", listOf("shell", "pm", "list", "users")))
        assertNotNull(center.check("s1", "adb", listOf("exec-out", "pm", "list", "packages")))
        assertEquals(setOf(rule), center.remembered.value.sessionPrefixes["s1"])
        assertTrue(center.remembered.value.sessions.isEmpty())
    }

    @Test fun metacharactersNeverMatchOrOfferPrefix() {
        rememberPrefix(center, "s1", listPkgs)
        // 有 shell 元字符的不是简单命令：既不被前缀放行，也不提供前缀
        for (cmd in listOf("pm list packages; reboot", "pm list packages | grep x", "pm list packages \$(id)", "pm list packages && id", "pm list packages\nid", "pm list packages > /sdcard/x", "pm list packages 'a b'")) {
            val p = center.check("s1", "adb", listOf("shell", cmd))
            assertNotNull(cmd, p)
            assertNull(cmd, p!!.prefix)
        }
        // 第一段带 = 的（环境变量赋值）也不是简单命令
        assertNull(center.check("s1", "adb", listOf("shell", "FOO=1", "pm", "list", "packages"))!!.prefix)
    }

    @Test fun prefixMustReachSubcommand() {
        // pm 要 2 段、cmd 要 3 段；只有命令本身不够
        assertNull(center.check("s1", "adb", listOf("shell", "cmd", "package"))!!.prefix)
        assertEquals("adb shell cmd package list packages", center.check("s1", "adb", listOf("shell", "cmd", "package", "list", "packages", "-3"))!!.prefix!!.key)
        assertEquals("adb shell getprop", center.check("s1", "adb", getModel)!!.prefix!!.key)
        assertEquals("adb shell settings get global", center.check("s1", "adb", listOf("shell", "settings", "get", "global", "adb_enabled"))!!.prefix!!.key)
        // 不在命令表里的、外壳（sh、toybox）、绝对路径：只能精确记住
        assertNull(center.check("s1", "adb", listOf("shell", "touch", "/sdcard/x"))!!.prefix)
        assertNull(center.check("s1", "adb", listOf("shell", "sh", "-c", "id"))!!.prefix)
        assertNull(center.check("s1", "adb", listOf("shell", "toybox", "ls"))!!.prefix)
        assertNull(center.check("s1", "adb", listOf("shell", "/system/bin/pm", "list", "packages"))!!.prefix)
        // 读回来的规则也按同样的条件检查
        assertNull(PrefixRule.parse("adb shell pm", true))
        assertNull(PrefixRule.parse("adb shell cmd package", true))
        assertNull(PrefixRule.parse("adb shell sh -c", false))
        assertNull(PrefixRule.parse("adb shell pm list;reboot", false))
        assertNull(PrefixRule.parse("su -c id", false))
        assertNotNull(PrefixRule.parse("adb shell pm list packages", true))
    }

    @Test fun highRiskIsNeverAPrefixAndNeverMatched() {
        assertNull(center.check("s1", "adb", listOf("shell", "pm", "uninstall", "com.x"))!!.prefix)
        assertNull(center.check("s1", "su", listOf("-c", "id"))!!.prefix)
        assertNull(center.check("s1", "adb", listOf("install", "x.apk"))!!.prefix)
        // 只读前缀 logcat 不放行清日志（高风险）；只读前缀也不放行普通风险的同前缀命令
        val logcat = rememberPrefix(center, "s1", listOf("shell", "logcat", "-d"))
        assertEquals("adb shell logcat", logcat.key)
        assertNull(center.check("s1", "adb", listOf("shell", "logcat", "-d", "-s", "foo")))
        assertNotNull(center.check("s1", "adb", listOf("shell", "logcat", "-c")))
        val wm = rememberPrefix(center, "s1", listOf("shell", "wm", "size"))
        assertTrue(wm.readOnly)
        assertNotNull(center.check("s1", "adb", listOf("shell", "wm", "size", "100x100")))
        // 恢复出来的全局前缀也一样
        val c = ApprovalCenter(scope, timeoutSec = 1, allowGlobal = true)
        c.restoreGlobal(emptyList(), listOf(PrefixRule("adb shell pm", false)))
        assertNotNull(c.check("s1", "adb", listOf("shell", "pm", "uninstall", "com.x")))
    }

    @Test fun readOnlyPrefixDoesNotCoverWritingArguments() {
        // 审查发现：只读前缀曾放行同前缀下写文件、改状态的命令
        val shot = rememberPrefix(center, "s1", listOf("exec-out", "screencap", "-p"))
        assertEquals("adb exec-out screencap", shot.key)
        assertTrue(shot.readOnly)
        assertNull(center.check("s1", "adb", listOf("exec-out", "screencap", "-d", "1", "-p")))
        assertNotNull(center.check("s1", "adb", listOf("exec-out", "screencap", "/sdcard/DCIM/Camera/IMG_0001.jpg")))
        assertNotNull(center.check("s1", "adb", listOf("exec-out", "screencap", "-p", "/sdcard/x.png")))

        val log = rememberPrefix(center, "s1", listOf("shell", "logcat", "-d"))
        assertTrue(log.readOnly)
        for (w in listOf(listOf("-f", "/sdcard/Download/thesis.pdf"), listOf("-df", "/sdcard/x"), listOf("--file=/sdcard/x"),
                listOf("-d", "-r", "16"), listOf("-n", "4"), listOf("-dc"))) {
            assertNotNull(w.toString(), center.check("s1", "adb", listOf("shell", "logcat") + w))
        }
        assertNull(center.check("s1", "adb", listOf("shell", "logcat", "-d", "-v", "threadtime", "-b", "crash")))

        // dumpsys 的前缀至少到服务；服务后面带改状态的词不算只读
        assertNull(center.check("s1", "adb", listOf("shell", "dumpsys"))!!.prefix)
        assertNull(PrefixRule.parse("adb shell dumpsys", true))
        val battery = rememberPrefix(center, "s1", listOf("shell", "dumpsys", "battery"))
        assertEquals("adb shell dumpsys battery", battery.key)
        assertNull(center.check("s1", "adb", listOf("shell", "dumpsys", "battery", "-a")))
        assertNotNull(center.check("s1", "adb", listOf("shell", "dumpsys", "battery", "set", "level", "1")))
        assertNotNull(center.check("s1", "adb", listOf("shell", "dumpsys", "battery", "unplug")))
        assertNotNull(center.check("s1", "adb", listOf("shell", "dumpsys", "deviceidle", "force-idle")))
    }

    @Test fun prefixGlobalNeedsSettingAndIsClearedWhenOff() {
        // 没打开全局：前缀记在会话里
        rememberPrefix(center, "s1", listPkgs, Decision.ALLOW_GLOBAL)
        assertTrue(center.remembered.value.globalPrefixes.isEmpty())
        assertNotNull(center.check("s2", "adb", listPkgs))

        center.allowGlobal = true
        val rule = rememberPrefix(center, "s3", listOf("shell", "dumpsys", "battery"), Decision.ALLOW_GLOBAL)
        assertEquals(setOf(rule), center.remembered.value.globalPrefixes)
        assertNull(center.check("s9", "adb", listOf("shell", "dumpsys", "battery", "--checkin")))

        center.allowGlobal = false
        assertTrue(center.remembered.value.globalPrefixes.isEmpty())
        assertNotNull(center.check("s9", "adb", listOf("shell", "dumpsys", "battery")))
        center.allowGlobal = true
        assertNotNull(center.check("s9", "adb", listOf("shell", "dumpsys", "battery")))
    }

    @Test fun prefixRevokeAndSessionEnd() {
        val rule = rememberPrefix(center, "s1", listPkgs)
        center.revokePrefix("s1", rule)
        assertNotNull(center.check("s1", "adb", listPkgs))
        rememberPrefix(center, "s1", listPkgs)
        center.endSession("s1")
        assertTrue(center.remembered.value.sessionPrefixes.isEmpty())
        assertNotNull(center.check("s1", "adb", listPkgs))
    }

    @Test fun exactWhenPrefixNotChosen() {
        // 「只这一条」：按精确命令记住
        val p = center.check("s1", "adb", listPkgs)!!
        center.decide(p.id, Decision.ALLOW_SESSION, prefix = false)
        assertNull(center.check("s1", "adb", listPkgs))
        assertNotNull(center.check("s1", "adb", listPkgs + "-3"))
        // 没有提供前缀的请求，界面传了 prefix=true 也只记精确命令
        val t = center.check("s1", "adb", touch)!!
        center.decide(t.id, Decision.ALLOW_SESSION, prefix = true)
        assertTrue(center.remembered.value.sessionPrefixes.isEmpty())
        assertNull(center.check("s1", "adb", touch))
    }
}
