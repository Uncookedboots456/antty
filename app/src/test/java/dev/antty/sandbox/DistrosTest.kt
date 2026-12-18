package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class DistrosTest {
    @get:Rule val tmp = TemporaryFolder()
    private val base by lazy { Distros.parse(File("src/main/assets/distros.json").readText()) }
    private val compat by lazy { Compat.parse(File("src/main/assets/compat.json").readText()) }

    private fun os(id: String?, vararg like: String, name: String? = null) = EnvManifest.Os(id = id, idLike = like.toList(), name = name)

    @Test fun selectsByIdThenIdLike() {
        assertEquals("apt", Distros.select(base, os("ubuntu"), null).packageManager?.id)
        assertEquals("Ubuntu", Distros.select(base, os("ubuntu"), null).distro?.name)
        assertEquals("apk", Distros.select(base, os("alpine"), null).packageManager?.id)
        assertEquals("pacman", Distros.select(base, os("archarm", "arch"), null).packageManager?.id)
        val mint = Distros.select(base, os("linuxmint", "ubuntu", "debian", name = "Linux Mint"), null)
        assertEquals("apt", mint.packageManager?.id)
        assertNull(mint.distro)
        assertEquals("Linux Mint", Distros.displayName(mint, os("linuxmint", name = "Linux Mint")))
        assertEquals("zypper", Distros.select(base, os("opensuse-tumbleweed", "opensuse", "suse"), null).packageManager?.id)
    }

    @Test fun probeHostPrefersDistro() {
        assertEquals("ports.ubuntu.com", Distros.select(base, os("ubuntu"), null).probeHost)
        assertEquals("deb.debian.org", Distros.select(base, os("debian"), null).probeHost)
        assertEquals("dl-cdn.alpinelinux.org", Distros.select(base, os("alpine"), null).probeHost)
        assertNull(Distros.select(base, os("weird"), tmp.newFolder("p").toPath()).probeHost)
    }

    @Test fun fallsBackToFilesThenGeneric() {
        val root = tmp.newFolder("r").toPath()
        assertNull(Distros.select(base, null, root).packageManager)
        assertEquals("Linux", Distros.displayName(Distros.select(base, null, root), null))
        Files.createDirectories(root.resolve("usr/bin"))
        Files.write(root.resolve("usr/bin/xbps-install"), ByteArray(0))
        assertEquals("xbps", Distros.select(base, os("weird"), root).packageManager?.id)
    }

    @Test fun pacmanConfEdits() {
        val conf = """
            |[options]
            |HoldPkg     = pacman glibc
            |Architecture = auto
            |CheckSpace
            |#CheckSpace
            |DownloadUser = alpm
            |#DisableSandbox
            |
            |[core]
            |Include = /etc/pacman.d/mirrorlist
            |""".trimMargin()
        val root = tmp.newFolder("r").toPath()
        Files.createDirectories(root.resolve("etc"))
        Files.write(root.resolve("etc/pacman.conf"), conf.toByteArray())
        val pm = base.packageManager("pacman")!!
        assertEquals(listOf("pacman-download-user", "pacman-checkspace", "pacman-sandbox"), Distros.applyFixes(root, pm))
        val out = String(Files.readAllBytes(root.resolve("etc/pacman.conf"))).lines()
        assertTrue(out.none { it.trim().startsWith("CheckSpace") || it.trim().startsWith("DownloadUser") })
        assertEquals("DisableSandbox  # antty: added for proot", out[out.indexOf("[options]") + 1])
        // 再做一次不变
        val again = String(Files.readAllBytes(root.resolve("etc/pacman.conf")))
        Distros.applyFixes(root, pm)
        assertEquals(again, String(Files.readAllBytes(root.resolve("etc/pacman.conf"))))
        // 没有 pacman.conf 的不算应用
        assertEquals(emptyList<String>(), Distros.applyFixes(tmp.newFolder("empty").toPath(), pm))
    }

    @Test fun everyFixHasACompatEntryAndEveryPackageManagerIsComplete() {
        val ids = compat.entries.associateBy { it.id }
        for (pm in base.packageManagers) {
            assertTrue(pm.id, pm.install.isNotBlank() && pm.agentHint.isNotBlank() && pm.detect.isNotEmpty())
            for (f in pm.fixes) {
                val e = ids[f.id] ?: throw AssertionError("compat.json has no ${f.id}")
                assertTrue(f.id, e.auto && pm.id in e.appliesTo.packageManager)
            }
        }
        for (d in base.distros) assertTrue(d.id, base.packageManager(d.packageManager) != null)
    }

    @Test fun profileUsesPackageManagerData() {
        val p = AnttyOverlay.profile(base.packageManager("apk"))
        assertTrue("apk add" in p)
        assertTrue("py3-pip" in p)
        assertTrue("command_not_found_handle" in AnttyOverlay.profile(base.packageManager("pacman")))
    }
}
