package dev.antty.session

import dev.antty.bridge.ApprovalCenter
import dev.antty.settings.SettingsStore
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

    @Test fun pointsToSettingsFile() {
        val doc = EnvDoc.render(300, ApprovalCenter.Remembered())
        // 环境里的配置文件路径（files/config 绑到这里）
        assertTrue(SettingsStore.ENV_CONFIG_PATH.endsWith("/.config/antty/settings.json"))
        assertTrue(doc, SettingsStore.ENV_CONFIG_PATH in doc)
        // 并且说清楚审批设置不在这个文件里，只能在 App 的设置界面改
        assertTrue(doc, "不在这个文件里" in doc)
        assertTrue(doc, "超时" in doc && "全局" in doc)
        assertTrue(doc, "设置界面" in doc)
    }
}
