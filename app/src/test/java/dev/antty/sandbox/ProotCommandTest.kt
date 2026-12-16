package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProotCommandTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dirs by lazy {
        SandboxDirs(files = tmp.newFolder("files"), tmp = tmp.newFolder("tmp"), nativeDir = tmp.newFolder("lib"))
    }
    private val e by lazy { dirs.env("debian") }

    /** 参数里 `-b 源:目标` 的绑定，目标 → 源。 */
    private fun binds(args: Array<String>): Map<String, String> =
        args.toList().windowed(2).filter { it[0] == "-b" && ':' in it[1] }
            .associate { it[1].substringAfter(':') to it[1].substringBefore(':') }

    @Test fun bindsOverlayInsteadOfWritingRootfs() {
        File(e.rootfs, "etc/apt").mkdirs()
        val b = binds(ProotCommand.args(dirs, e, "/bin/sh") { false })
        val o = e.overlay.path
        assertEquals(o, b["/.antty"])
        assertEquals(dirs.anttyCli.path, b["/.antty/bin/antty"])
        assertEquals("$o/etc/profile.sh", b["/etc/profile.d/antty.sh"])
        assertEquals("$o/etc/resolv.conf", b["/etc/resolv.conf"])
        assertEquals("$o/etc/hosts", b["/etc/hosts"])
        assertEquals("$o/etc/hostname", b["/etc/hostname"])
        assertEquals("$o/etc/apt.conf", b["/etc/apt/apt.conf.d/99antty-proot"])
        assertEquals("$o/AGENTS.md", b["/root/AGENTS.md"])
        assertEquals("$o/dev", b["/dev"])
        // 新环境里没有老的小脚本，不再绑 /usr/local/bin/antty
        assertFalse("/usr/local/bin/antty" in b)
        assertEquals(e.rootfs.path, ProotCommand.args(dirs, e, "/bin/sh") { false }.let { it[it.indexOf("-r") + 1] })
        assertEquals(e.shm.path, b["/dev/shm"])
        // 绑定的源都在根文件系统外面（环境里的进程不能把源换成指向宿主别处的链接）
        assertTrue(b.values.none { it.startsWith(e.rootfs.path + "/") })
    }

    @Test fun aptConfigOnlyForAptSystems() {
        val b = binds(ProotCommand.args(dirs, e, "/bin/sh") { false })
        assertFalse("/etc/apt/apt.conf.d/99antty-proot" in b)
    }

    /** 老版本在 rootfs 里写的 /usr/bin/su 等小脚本转给 /usr/local/bin/antty，那里要照样有 antty。 */
    @Test fun keepsLegacyShimsWorking() {
        File(e.rootfs, "usr/local/bin").mkdirs()
        File(e.rootfs, "usr/local/bin/su").writeText("#!/bin/sh\nexec /usr/local/bin/antty su \"\$@\"\n")
        assertTrue(ProotCommand.hasLegacyShims(e))
        val b = binds(ProotCommand.args(dirs, e, "/bin/sh") { false })
        assertEquals(dirs.anttyCli.path, b["/usr/local/bin/antty"])
    }

    @Test fun pathStartsWithOverlayBin() {
        val env = ProotCommand.env(dirs, e, "bridge", "token", "id", shell = "/bin/sh")
        val path = env.first { it.startsWith("PATH=") }
        assertTrue(path, path.startsWith("PATH=/.antty/bin:/root/.local/bin:"))
        assertTrue("ANTTY_ENV=debian" in env)
    }

    @Test fun loginShellStartsWithUmask022() {
        val a = ProotCommand.args(dirs, e, "/bin/bash") { false }
        assertEquals(listOf("/bin/sh", "-c", "umask 022; exec \"\$0\" -l", "/bin/bash"), a.takeLast(4))
    }
}
