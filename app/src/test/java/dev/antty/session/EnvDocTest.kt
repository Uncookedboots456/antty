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
        assertFalse(doc, "apk add" in doc || "Alpine" in doc || "musl" in doc)
        // 推荐版自带 curl 等，后面空一行再接「# 桥接」
        assertTrue(doc, "Preinstalled: ca-certificates, curl and unzip" in doc)
        assertTrue(doc, "`apt install -y vim`)\n\n# Bridge" in doc)
        // 老环境（slim）缺什么就写什么
        val slim = EnvDoc.render(300, ApprovalCenter.Remembered(), missing = listOf("ca-certificates", "curl", "unzip"))
        assertTrue(slim, "Not installed: ca-certificates, curl, unzip, and no editor" in slim)
        assertTrue(slim, "apt install -y ca-certificates curl unzip vim`)\n\n# Bridge" in slim)
    }

    @Test fun describesMcp() {
        val doc = EnvDoc.render(300, ApprovalCenter.Remembered())
        assertTrue(doc, "# MCP (optional)" in doc)
        assertTrue(doc, "antty mcp --print-config claude" in doc)
        assertTrue(doc, "call `approval_wait`" in doc)
        assertTrue(doc, "Approval happens only in the antty app" in doc)
        assertTrue(doc, "reachable by every app on the phone" in doc)
    }

    @Test fun basicsFollowTheRootfs() {
        val env = dev.antty.sandbox.EnvDirs("debian", tmp.newFolder("env2"))
        val rootfs = env.rootfs.apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val approvals = ApprovalCenter(scope)
            assertTrue("Not installed: ca-certificates, curl, unzip," in EnvDoc.text(env, approvals))
            File(rootfs, "usr/bin").mkdirs()
            File(rootfs, "usr/bin/curl").writeText("")
            File(rootfs, "usr/bin/unzip").writeText("")
            assertTrue("Not installed: ca-certificates, and no editor" in EnvDoc.text(env, approvals))
            File(rootfs, "etc/ssl/certs").mkdirs()
            File(rootfs, "etc/ssl/certs/ca-certificates.crt").writeText("x")
            assertTrue("Preinstalled: ca-certificates, curl and unzip" in EnvDoc.text(env, approvals))
        } finally {
            scope.cancel()
        }
    }

    @Test fun listsKnownLimitations() {
        val e = dev.antty.sandbox.Compat.Entry("ca-certificates", "network", symptom = "HTTPS fails", cause = "No CA bundle", fix = "apt install -y ca-certificates")
        val auto = e.copy(id = "apt-sandbox", auto = true, symptom = "apt fails", cause = "Fake root", fix = "Handled")
        val doc = EnvDoc.render(300, ApprovalCenter.Remembered(), limitations = listOf(e, auto))
        assertTrue(doc, "# Known limitations" in doc && "`antty doctor`" in doc)
        assertTrue(doc, "- `ca-certificates`: HTTPS fails. Cause: No CA bundle. Fix: apt install -y ca-certificates.\n" in doc)
        assertTrue(doc, "- `apt-sandbox` (handled automatically): apt fails." in doc)
        assertTrue(doc, "(none recorded)" in EnvDoc.render(300, ApprovalCenter.Remembered()))
    }

    @Test fun mentionsOldAlpineHome() {
        val doc = EnvDoc.render(300, ApprovalCenter.Remembered(), oldHome = "~/alpine-home")
        assertTrue(doc, "`~/alpine-home`" in doc)
        assertTrue(doc, "move things out as needed.\n\n# Bridge" in doc)
    }

    /** AGENTS.md 不再写进根文件系统；旧主目录在不在照样能查出来，/root 是指向宿主的链接时不跟着出去查。 */
    @Test fun textDoesNotWriteRootfs() {
        val env = dev.antty.sandbox.EnvDirs("debian", tmp.newFolder("env"))
        val rootfs = env.rootfs.apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val approvals = ApprovalCenter(scope)
            File(rootfs, "root").mkdirs()
            assertTrue("# Environment" in EnvDoc.text(env, approvals))
            assertTrue("Environment id: `debian`" in EnvDoc.text(env, approvals))
            assertFalse(File(rootfs, "root/AGENTS.md").exists())

            File(rootfs, "root/alpine-home").mkdirs()
            assertTrue("`~/alpine-home`" in EnvDoc.text(env, approvals))

            // /root 是绝对链接：按环境里的意思解析，宿主上同名的目录不算
            File(tmp.root, "elsewhere/alpine-home").mkdirs()
            File(rootfs, "root").deleteRecursively()
            Files.createSymbolicLink(File(rootfs, "root").toPath(), Paths.get(tmp.root.path + "/elsewhere"))
            assertFalse("`~/alpine-home`" in EnvDoc.text(env, approvals))
        } finally {
            scope.cancel()
        }
    }

    @Test fun pointsAgentsAtPathSu() {
        val doc = EnvDoc.render(300, ApprovalCenter.Remembered())
        assertTrue(doc, "/.antty/bin" in doc)
        assertTrue(doc, "Do not call `/usr/bin/su` directly" in doc)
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

    @Test fun listsPrefixRulesAndRoutes() {
        val rule = dev.antty.bridge.PrefixRule("adb shell pm list packages", readOnly = true)
        val doc = EnvDoc.render(
            300,
            ApprovalCenter.Remembered(
                sessionPrefixes = mapOf("ab12cd34" to setOf(rule)),
                globalPrefixes = setOf(dev.antty.bridge.PrefixRule("adb shell dumpsys battery", readOnly = false)),
            ),
            routes = EnvDoc.Routes(su = "runs as root (uid 0) via KernelSU", adb = "runs as the shell user (uid 2000) via Shizuku"),
        )
        assertTrue(doc, "- [session ab12cd34] [prefix] `adb shell pm list packages …` (read-only)" in doc)
        assertTrue(doc, "- [global] [prefix] `adb shell dumpsys battery …`" in doc)
        assertTrue(doc, "Right now: su runs as root (uid 0) via KernelSU; adb runs as the shell user (uid 2000) via Shizuku." in doc)
        assertTrue(doc, "even when they start with a remembered prefix" in doc)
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

    /** 导入的环境：系统和包管理器按清单写，安装命令用这个环境的。 */
    @Test fun importedEnvironmentLines() {
        val base = dev.antty.sandbox.Distros.parse(java.io.File("src/main/assets/distros.json").readText())
        val m = dev.antty.sandbox.EnvManifest(
            id = "alpine", name = "Alpine",
            source = dev.antty.sandbox.EnvManifest.Source(dev.antty.sandbox.EnvManifest.SOURCE_IMPORTED),
            os = dev.antty.sandbox.EnvManifest.Os(id = "alpine", prettyName = "Alpine Linux v3.22"),
            packageManager = "apk",
        )
        val doc = EnvDoc.render(300, ApprovalCenter.Remembered(), envId = "alpine",
            system = EnvDoc.systemLine(m, "musl libc"), packages = EnvDoc.packagesLine(base.packageManager("apk")),
            install = "apk add", missing = listOf("curl"))
        assertTrue(doc, "Alpine Linux v3.22 (musl libc) on Android, imported by the user from a rootfs archive" in doc)
        assertTrue(doc, "Packages: apk (`apk add" in doc)
        assertTrue(doc, "`apk add curl vim`" in doc)
        assertFalse(doc, "Debian 13" in doc)
        assertTrue(EnvDoc.packagesLine(null).contains("no package manager was recognised"))
    }
}
