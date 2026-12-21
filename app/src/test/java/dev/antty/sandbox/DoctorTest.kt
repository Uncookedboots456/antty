package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DoctorTest {
    @get:Rule val tmp = TemporaryFolder()

    /** 随 App 发布的知识库（单元测试的工作目录是 app/）。 */
    private val base by lazy { Compat.parse(File("src/main/assets/compat.json").readText()) }

    private val debian = EnvManifest(
        "debian", "Debian", EnvManifest.Source("bundled", "debian-13.8-1"),
        os = EnvManifest.Os("debian", versionId = "13", prettyName = "Debian GNU/Linux 13 (trixie)"), packageManager = "apt",
    )

    private val env by lazy { EnvDirs("debian", tmp.newFolder("env")).also { it.rootfs.mkdirs() } }

    private fun facts(
        sdk: Int = 34,
        phantom: Boolean? = null,
        resolves: Boolean = true,
        dpkg: EnvDoctor.Report? = null,
        battery: Boolean? = null,
    ) = Doctor.Facts(sdk, phantom, { resolves }, { dpkg }, battery)

    private fun overlay(dns: List<String> = listOf("192.168.1.1"), apt: Boolean = true) {
        AnttyOverlay(env.overlay).write(AnttyOverlay.Content("doc", dns = dns))
        if (!apt) File(env.overlay, AnttyOverlay.APT_FILE).delete()
    }

    private fun run(f: Doctor.Facts = facts(), m: EnvManifest = debian) =
        Doctor(env, m, Compat.forEnv(base, m), f).run().associateBy { it.id }

    @Test fun knowledgeBaseIsWellFormed() {
        assertTrue(base.entries.isNotEmpty())
        assertEquals(base.entries.size, base.entries.map { it.id }.toSet().size)
        for (e in base.entries) {
            assertTrue(e.id, e.id.matches(Regex("[a-z0-9-]+")))
            assertTrue(e.id, e.symptom.isNotBlank() && e.cause.isNotBlank() && e.fix.isNotBlank())
        }
        // 标了 check 的条目都有对应的检查
        overlay()
        val results = Doctor(env, debian, base.entries, facts()).run().map { it.id }.toSet()
        assertEquals(base.entries.filter { it.check }.map { it.id }.toSet(), results)
    }

    @Test fun entriesAreFilteredByEnvironment() {
        val apk = debian.copy(packageManager = "apk", os = EnvManifest.Os("alpine"))
        val ids = Compat.forEnv(base, apk).map { it.id }
        assertFalse("ca-certificates" in ids)
        assertFalse("apt-sandbox" in ids)
        assertTrue("dns" in ids && "no-systemd" in ids)
        val byOs = Compat.Entry("x", "c", Compat.AppliesTo(os = listOf("debian")), "s", "c", "f")
        assertTrue(Compat.applies(byOs, debian.copy(os = EnvManifest.Os("ubuntu", idLike = listOf("debian")))))
        assertFalse(Compat.applies(byOs, apk))
    }

    @Test fun healthyEnvironment() {
        overlay()
        File(env.rootfs, "etc/ssl/certs").mkdirs()
        File(env.rootfs, "etc/ssl/certs/ca-certificates.crt").writeText("-----BEGIN CERTIFICATE-----")
        val r = run(facts(sdk = 34, phantom = true, dpkg = EnvDoctor.Report(emptyList(), emptyList(), emptyList(), emptyList(), 0, emptyList(), emptyMap())))
        assertEquals(Doctor.OK, r.getValue("ca-certificates").status)
        assertEquals(Doctor.OK, r.getValue("dns").status)
        assertEquals(Doctor.OK, r.getValue("apt-sandbox").status)
        assertEquals(Doctor.OK, r.getValue("phantom-processes").status)
        assertEquals(Doctor.OK, r.getValue("link2symlink-damage").status)
        assertEquals(Doctor.INFO, r.getValue("no-systemd").status)
        assertEquals(0, Doctor.exitCode(r.values.toList()))
        assertNull(r.getValue("ca-certificates").fix)
    }

    @Test fun reportsProblemsWithFixes() {
        overlay(dns = emptyList(), apt = false)
        val r = run(facts(sdk = 33, phantom = null, resolves = true))
        assertEquals(Doctor.FAIL, r.getValue("ca-certificates").status)
        assertTrue(r.getValue("ca-certificates").fix!!.contains("apt install -y ca-certificates"))
        // 读不到手机的 DNS 时用了公共 DNS
        assertEquals(Doctor.WARN, r.getValue("dns").status)
        assertEquals(Doctor.FAIL, r.getValue("apt-sandbox").status)
        assertEquals(Doctor.WARN, r.getValue("phantom-processes").status)
        assertEquals(Doctor.INFO, r.getValue("link2symlink-damage").status)
        assertEquals(1, Doctor.exitCode(r.values.toList()))

        val text = Doctor(env, debian, Compat.forEnv(base, debian), facts()).render(r.values.toList())
        assertTrue(text, text.startsWith("antty doctor · environment debian (Debian GNU/Linux 13 (trixie))"))
        assertTrue(text, "[FAIL] ca-certificates" in text && "fix: apt update && apt install -y ca-certificates" in text)
        assertTrue(text, "problem(s) found" in text)
    }

    @Test fun offlineAndOldAndroid() {
        overlay()
        val r = run(facts(sdk = 30, resolves = false))
        assertEquals(Doctor.FAIL, r.getValue("dns").status)
        assertEquals(Doctor.OK, r.getValue("phantom-processes").status)
    }

    @Test fun batteryOptimization() {
        overlay()
        assertEquals(Doctor.OK, run(facts(battery = true)).getValue("background-freeze").status)
        val restricted = run(facts(battery = false)).getValue("background-freeze")
        assertEquals(Doctor.WARN, restricted.status)
        assertTrue(restricted.fix!!.contains("Unrestricted"))
        assertEquals(Doctor.INFO, run(facts(battery = null)).getValue("background-freeze").status)
        // 只是提醒，不影响退出码
        assertEquals(0, Doctor.exitCode(listOf(restricted)))
    }
}
