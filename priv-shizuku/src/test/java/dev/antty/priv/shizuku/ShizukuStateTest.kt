package dev.antty.priv.shizuku

import dev.antty.priv.Identity
import dev.antty.priv.SourceStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuStateTest {
    private fun code(f: ShizukuState.Facts) = (ShizukuState.status(f, null) as SourceStatus.Unavailable).code

    @Test fun mapsEachStage() {
        assertEquals("shizuku_not_installed", code(ShizukuState.Facts(installed = false, running = false)))
        assertEquals("shizuku_not_running", code(ShizukuState.Facts(installed = true, running = false)))
        assertEquals("shizuku_too_old", code(ShizukuState.Facts(installed = true, running = true, preV11 = true)))
        assertEquals("shizuku_not_granted", code(ShizukuState.Facts(installed = true, running = true, uid = 2000)))
        assertEquals("shizuku_denied", code(ShizukuState.Facts(installed = true, running = true, denied = true)))
        assertEquals(
            SourceStatus.Available,
            ShizukuState.status(ShizukuState.Facts(installed = true, running = true, granted = true, uid = 2000), null),
        )
    }

    @Test fun connectedHelperWinsOverFacts() {
        // helper 连着时就是 Ready，即使这时读不到 Shizuku 的状态
        assertEquals(SourceStatus.Ready(2000), ShizukuState.status(ShizukuState.Facts(installed = true, running = false), 2000))
        assertEquals(SourceStatus.Ready(0), ShizukuState.status(ShizukuState.Facts(installed = true, running = true, granted = true), 0))
    }

    @Test fun sui_withoutManagerAppStillCountsAsRunning() {
        // Sui（Magisk 模块）没有管理器 App，但 binder 在：按「在运行」算
        assertEquals(
            SourceStatus.Available,
            ShizukuState.status(ShizukuState.Facts(installed = true, running = true, granted = true, uid = 0), null),
        )
    }

    @Test fun rootModeGivesBothIdentities() {
        assertEquals(setOf(Identity.ROOT, Identity.SHELL), ShizukuState.identities(0))
        assertEquals(setOf(Identity.SHELL), ShizukuState.identities(2000))
        assertEquals(setOf(Identity.SHELL), ShizukuState.identities(-1))
    }

    @Test fun everyCodeHasAnEnglishMessagePointingToSettings() {
        for (c in listOf("shizuku_not_installed", "shizuku_not_running", "shizuku_not_granted", "shizuku_denied", "shizuku_bind_failed")) {
            val m = ShizukuState.message(c)!!
            assertTrue(m, m.contains("Settings > Permissions & bridge"))
            assertTrue(m, m.all { it.code < 128 })
        }
        assertTrue(ShizukuState.message("shizuku_too_old")!!.contains("update"))
        // 「优先使用」只选 Shizuku 时 su 也会拿到这些原因：说的是 su，不是 adb
        assertTrue(ShizukuState.message("shizuku_not_running", Identity.ROOT)!!.startsWith("No privilege source for su:"))
        assertTrue(ShizukuState.message("shizuku_not_running")!!.startsWith("No privilege source for adb:"))
    }
}
