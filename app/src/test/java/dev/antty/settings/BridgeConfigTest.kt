package dev.antty.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeConfigTest {
    @Test fun defaultsAreSafe() {
        // 全局记住是危险项，默认关闭；超时默认 300 秒
        val c = BridgeConfig()
        assertFalse(c.allowGlobal)
        assertEquals(300, c.timeoutSec)
        assertEquals(BridgeConfig.DEFAULT_TIMEOUT_SEC, c.timeoutSec)
        assertTrue(c.globalGrants.isEmpty())
    }

    @Test fun timeoutIsClamped() {
        assertEquals(30, BridgeConfig.parse("""{"timeoutSec": 5}""").timeoutSec)
        assertEquals(30, BridgeConfig.parse("""{"timeoutSec": -1}""").timeoutSec)
        assertEquals(3600, BridgeConfig.parse("""{"timeoutSec": 999999}""").timeoutSec)
        assertEquals(600, BridgeConfig.parse("""{"timeoutSec": 600}""").timeoutSec)
        assertEquals(30, BridgeConfig(timeoutSec = 0).normalized().timeoutSec)
        assertEquals(3600, BridgeConfig(timeoutSec = Int.MAX_VALUE).normalized().timeoutSec)
    }

    @Test fun timeoutChoicesAreInRange() {
        assertTrue(BridgeConfig.DEFAULT_TIMEOUT_SEC in BridgeConfig.TIMEOUT_CHOICES)
        BridgeConfig.TIMEOUT_CHOICES.forEach {
            assertTrue("$it", it in BridgeConfig.TIMEOUT_MIN_SEC..BridgeConfig.TIMEOUT_MAX_SEC)
        }
        assertEquals(BridgeConfig.TIMEOUT_CHOICES.sorted(), BridgeConfig.TIMEOUT_CHOICES)
    }

    @Test fun grantsAreDroppedWhenGlobalIsOff() {
        // 文件被手改过：没开全局却有全局授权，一律丢掉
        val parsed = BridgeConfig.parse("""{"allowGlobal": false, "globalGrants": {"adb devices": 1}}""")
        assertFalse(parsed.allowGlobal)
        assertTrue(parsed.globalGrants.isEmpty())
        // 缺省 allowGlobal 也是关闭
        assertTrue(BridgeConfig.parse("""{"globalGrants": {"adb devices": 1}}""").globalGrants.isEmpty())

        val n = BridgeConfig(allowGlobal = false, globalGrants = mapOf("adb devices" to 1L)).normalized()
        assertTrue(n.globalGrants.isEmpty())
        // 写出去之前也会丢掉
        val text = BridgeConfig.encode(BridgeConfig(globalGrants = mapOf("adb devices" to 1L)))
        assertFalse(text, "adb devices" in text)
    }

    @Test fun grantsAreKeptWhenGlobalIsOn() {
        val parsed = BridgeConfig.parse("""{"allowGlobal": true, "globalGrants": {"adb devices": 1700000000000}}""")
        assertTrue(parsed.allowGlobal)
        assertEquals(mapOf("adb devices" to 1700000000000L), parsed.globalGrants)
    }

    @Test fun prefixesAndPreferredSource() {
        val on = BridgeConfig.parse(
            """{"allowGlobal": true, "globalPrefixes": {"adb shell pm list packages": {"at": 5, "readOnly": true}}, "preferredSource": "root"}""",
        )
        assertEquals(mapOf("adb shell pm list packages" to BridgeConfig.PrefixGrant(5, true)), on.globalPrefixes)
        assertEquals("root", on.preferredSource)
        assertEquals(on, BridgeConfig.parse(BridgeConfig.encode(on)))
        // 没开全局：前缀规则一样丢掉
        assertTrue(BridgeConfig.parse("""{"globalPrefixes": {"adb shell pm list packages": {"at": 5}}}""").globalPrefixes.isEmpty())
        // 认不出的来源名回到自动
        assertEquals(BridgeConfig.AUTO, BridgeConfig.parse("""{"preferredSource": "../x"}""").preferredSource)
        assertEquals(BridgeConfig.AUTO, BridgeConfig().preferredSource)
        assertEquals(BridgeConfig.OFF, BridgeConfig.parse("""{"preferredSource": "off"}""").preferredSource)
    }

    @Test fun badTextFallsBackToDefaults() {
        // 读坏了宁可多问：回到默认，全局关闭
        for (text in listOf(
            "",
            "garbage",
            """{"allowGlobal": true""",
            """{"allowGlobal": "yes", "globalGrants": {"adb devices": 1}}""",
            """{"allowGlobal": true, "timeoutSec": "long", "globalGrants": {"adb devices": 1}}""",
            "[true]",
        )) {
            val c = BridgeConfig.parse(text)
            assertEquals(text, BridgeConfig(), c)
            assertFalse(text, c.allowGlobal)
        }
    }

    @Test fun unknownFieldsAreIgnored() {
        val c = BridgeConfig.parse("""{"timeoutSec": 120, "future": [1, 2]}""")
        assertEquals(120, c.timeoutSec)
        assertFalse(c.allowGlobal)
    }

    @Test fun encodeThenParseRoundTrips() {
        val on = BridgeConfig(
            allowGlobal = true,
            timeoutSec = 1800,
            globalGrants = mapOf("adb shell getprop ro.product.model" to 1L, "adb shell 'a b'" to 2L),
        )
        assertEquals(on, BridgeConfig.parse(BridgeConfig.encode(on)))
        assertEquals(BridgeConfig(), BridgeConfig.parse(BridgeConfig.encode(BridgeConfig())))
        val off = BridgeConfig(timeoutSec = 60)
        assertEquals(off, BridgeConfig.parse(BridgeConfig.encode(off)))
        // 写出来的文件带上所有默认值
        val text = BridgeConfig.encode(BridgeConfig())
        assertTrue(text, "allowGlobal" in text && "timeoutSec" in text)
    }
}
