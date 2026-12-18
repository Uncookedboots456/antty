package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PreflightReportTest {
    private val adapters = Distros.parse(File("src/main/assets/distros.json").readText())
    private val compat = Compat.parse(File("src/main/assets/compat.json").readText())

    private fun manifest(os: String, pm: String?, applied: List<String> = emptyList()) = EnvManifest(
        id = os, name = os, source = EnvManifest.Source(EnvManifest.SOURCE_IMPORTED), os = EnvManifest.Os(id = os),
        packageManager = pm, shell = "/bin/sh", appliedFixes = applied,
    )

    @Test fun pacmanFixesCountOnlyWhenApplied() {
        val applied = PreflightReport.of(manifest("arch", "pacman", listOf("pacman-checkspace", "pacman-download-user", "pacman-sandbox")), compat, adapters)
        assertTrue("pacman-checkspace" in applied.handled)
        assertFalse("pacman-checkspace" in applied.limitations)
        // pacman.conf 没找到：修改没应用，不能说已处理
        val none = PreflightReport.of(manifest("arch", "pacman"), compat, adapters)
        assertFalse("pacman-checkspace" in none.handled)
        assertTrue(none.handled.isEmpty())
    }

    @Test fun bindingFixesAreHandled() {
        val r = PreflightReport.of(manifest("ubuntu", "apt"), compat, adapters)
        assertTrue("apt-sandbox" in r.handled)
        assertTrue("no-namespaces" in r.limitations)
        assertEquals("apt", r.packageManager)
        assertEquals("aarch64", r.arch)
    }

    @Test fun onlyRelevantEntries() {
        val r = PreflightReport.of(manifest("alpine", "apk"), compat, adapters)
        assertTrue("musl-libc" in r.limitations)
        assertFalse("apt-sandbox" in r.handled + r.limitations)
        assertFalse("pacman-checkspace" in r.handled + r.limitations)
    }

    @Test fun everyEntryHasThreeLanguages() {
        // 界面文字按 id 查资源：compat_<id>_title / _cause / _fix，三种语言都要有
        val dirs = listOf("values", "values-b+zh+Hans", "values-b+zh+Hant")
        for (dir in dirs) {
            val text = File("src/main/res/$dir/strings_compat.xml").readText()
            for (e in compat.entries) {
                for (part in listOf("title", "cause", "fix")) {
                    val key = "compat_${e.id.replace('-', '_')}_$part"
                    assertTrue("$dir 缺 $key", "name=\"$key\"" in text)
                }
            }
        }
    }
}
