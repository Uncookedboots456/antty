package dev.antty.session

import dev.antty.bridge.ApprovalCenter
import dev.antty.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class EnvDocTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun describesDebian() {
        val doc = EnvDoc.render(300, ApprovalCenter.Remembered())
        assertTrue(doc, "Debian 13 (trixie, glibc)" in doc)
        assertTrue(doc, "apt update" in doc && "apt install -y python3 nodejs git" in doc)
        assertFalse(doc, "apk" in doc || "Alpine" in doc || "musl" in doc)
        // slim 缺的东西说清楚，后面空一行再接「# 桥接」
        assertTrue(doc, "apt install -y ca-certificates curl vim`)\n\n# Bridge" in doc)
    }

    @Test fun mentionsOldAlpineHome() {
        val doc = EnvDoc.render(300, ApprovalCenter.Remembered(), oldHome = "~/alpine-home")
        assertTrue(doc, "`~/alpine-home`" in doc)
        assertTrue(doc, "move things out as needed.\n\n# Bridge" in doc)
    }

    /** 环境里把 ~/AGENTS.md 或 /root 换成指向宿主路径的链接，App 也不会写到根文件系统外面。 */
    @Test fun writeStaysInsideRootfs() {
        val rootfs = tmp.newFolder("rootfs")
        val outside = tmp.newFile("outside.txt").apply { writeText("keep") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val approvals = ApprovalCenter(scope)
            File(rootfs, "root").mkdirs()
            Files.createSymbolicLink(File(rootfs, "root/AGENTS.md").toPath(), outside.toPath())
            EnvDoc.write(rootfs, approvals)
            assertEquals("keep", outside.readText())
            assertFalse(Files.isSymbolicLink(File(rootfs, "root/AGENTS.md").toPath()))
            assertTrue("# Environment" in File(rootfs, "root/AGENTS.md").readText())

            // /root 是绝对链接：按环境里的意思解析到 rootfs/home/x，而不是宿主的 /home/x
            File(rootfs, "root").deleteRecursively()
            Files.createSymbolicLink(File(rootfs, "root").toPath(), Paths.get(tmp.root.path + "/elsewhere"))
            EnvDoc.write(rootfs, approvals)
            assertFalse(File(tmp.root, "elsewhere").exists())
            assertTrue(File(rootfs, tmp.root.path.removePrefix("/") + "/elsewhere/AGENTS.md").isFile)

            // 搬进来的旧主目录会写进说明
            File(rootfs, "root").delete()
            File(rootfs, "root/alpine-home").mkdirs()
            EnvDoc.write(rootfs, approvals)
            assertTrue("`~/alpine-home`" in File(rootfs, "root/AGENTS.md").readText())
        } finally {
            scope.cancel()
        }
    }

    @Test fun listsRememberedGrants() {
        val doc = EnvDoc.render(
            300,
            ApprovalCenter.Remembered(
                sessions = mapOf("ab12cd34" to setOf("adb shell getprop ro.product.model")),
                global = setOf("adb devices"),
            ),
        )
        assertTrue(doc, "- [session ab12cd34] `adb shell getprop ro.product.model`" in doc)
        assertTrue(doc, "- [global] `adb devices`" in doc)
        assertTrue(doc, "\$ANTTY_SESSION" in doc)
        assertTrue(doc, "(300 s)" in doc)
    }

    @Test fun statesUserLanguage() {
        assertTrue(EnvDoc.render(300, ApprovalCenter.Remembered()).startsWith("User language: English (en)."))
        val hant = EnvDoc.render(300, ApprovalCenter.Remembered(), userLang = "zh-Hant")
        assertTrue(hant, hant.startsWith("User language: Traditional Chinese (zh-Hant). Everything antty prints is in English"))
    }

    @Test fun saysNoneWhenEmpty() {
        assertTrue("(none)" in EnvDoc.render(300, ApprovalCenter.Remembered()))
    }

    @Test fun pointsToSettingsFile() {
        val doc = EnvDoc.render(300, ApprovalCenter.Remembered())
        // 环境里的配置文件路径（files/config 绑到这里）
        assertTrue(SettingsStore.ENV_CONFIG_PATH.endsWith("/.config/antty/settings.json"))
        assertTrue(doc, SettingsStore.ENV_CONFIG_PATH in doc)
        // 并且说清楚审批设置不在这个文件里，只能在 App 的设置界面改
        assertTrue(doc, "are not in this file" in doc)
        assertTrue(doc, "timeout" in doc && "global" in doc)
        assertTrue(doc, "settings screen" in doc)
    }
}
