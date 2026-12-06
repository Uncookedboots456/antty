package dev.antty.session

import dev.antty.bridge.ApprovalCenter
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvDocTest {
    @Test fun listsRememberedGrants() {
        val doc = EnvDoc.render(
            300,
            ApprovalCenter.Remembered(
                sessions = mapOf("ab12cd34" to setOf("adb shell getprop ro.product.model")),
                global = setOf("adb devices"),
            ),
        )
        assertTrue(doc, "- [会话 ab12cd34] `adb shell getprop ro.product.model`" in doc)
        assertTrue(doc, "- [全局] `adb devices`" in doc)
        assertTrue(doc, "\$ANTTY_SESSION" in doc)
        assertTrue(doc, "300 秒" in doc)
    }

    @Test fun saysNoneWhenEmpty() {
        assertTrue("（暂无）" in EnvDoc.render(300, ApprovalCenter.Remembered()))
    }
}
