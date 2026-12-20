package dev.antty.diag

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {
    @Test fun sanitizeMasksPathsAndTokens() {
        val raw = "err /data/user/0/dev.antty/files /home/alice/x /Users/bob/y ANTTY_TOKEN=abcdef123456 Bearer xyz987654"
        val clean = Diagnostics.sanitize(raw)
        assertFalse(clean.contains("/data/user/0/"))
        assertFalse(clean.contains("/home/alice"))
        assertFalse(clean.contains("/Users/bob"))
        assertFalse(clean.contains("abcdef123456"))
        assertFalse(clean.contains("xyz987654"))
        assertTrue(clean.contains("/data/user/<n>/"))
        assertTrue(clean.contains("/home/<user>"))
        assertTrue(clean.contains("/Users/<user>"))
        assertTrue(clean.contains("<redacted>"))
    }

    @Test fun formatReportIncludesKeyDiagnosticsAndCrash() {
        val info = Diagnostics.Info(
            timeUtc = "2026-12-20T05:00:00Z",
            appPackage = "dev.antty",
            versionName = "0.2.1",
            versionCode = 4L,
            debuggable = false,
            androidRelease = "11",
            sdkInt = 30,
            manufacturer = "Xiaomi",
            model = "Mi 9 Pro 5G",
            device = "crux",
            abis = listOf("arm64-v8a"),
            systemLocale = "zh-CN",
            glesVersion = "3.2",
            dumpable = "0",
            engine = "classic",
            language = "system",
            preferredSource = "auto",
            sources = listOf("shizuku:unavailable(shizuku_not_installed)", "root:unavailable(no_root)"),
            lastEngineError = "egl failed /data/user/0/dev.antty",
        )
        val report = Diagnostics.formatReport(info, "java.lang.IllegalStateException: boom", bootIncomplete = true)
        assertTrue(report.contains("version: 0.2.1 (4)"))
        assertTrue(report.contains("android: 11 (API 30)"))
        assertTrue(report.contains("gles: 3.2"))
        assertTrue(report.contains("previous_boot_incomplete: true"))
        assertTrue(report.contains("shizuku:unavailable(shizuku_not_installed)"))
        assertTrue(report.contains("java.lang.IllegalStateException: boom"))
        assertFalse(report.contains("/data/user/0/"))
    }

    @Test fun suggestedFileNameIsSafe() {
        val name = Diagnostics.suggestedFileName("0.2.1/beta test")
        assertTrue(name.startsWith("antty-diag-0.2.1_beta_test-"))
        assertTrue(name.endsWith(".txt"))
    }
}
