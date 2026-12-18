package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class AnttyOverlayTest {
    private val distros by lazy { Distros.parse(File("src/main/assets/distros.json").readText()) }
    private val apt by lazy { distros.packageManager("apt") }

    @get:Rule val tmp = TemporaryFolder()

    private fun overlay() = AnttyOverlay(File(tmp.root, "antty"))

    @Test fun writesEverything() {
        val o = overlay()
        o.write(AnttyOverlay.Content("# Environment\n", dns = listOf("192.168.1.1", "fe80::1%wlan0", "2001:4860:4860::8888")))
        for ((name, bridge) in AnttyOverlay.SHIMS) {
            val f = o.file("bin/$name")
            assertEquals("#!/bin/sh\nexec /.antty/bin/antty $bridge \"\$@\"\n", f.readText())
            assertTrue(f.canExecute())
        }
        // antty 本体的绑定目标是个空文件
        assertEquals(0L, o.file("bin/antty").length())
        assertEquals("nameserver 192.168.1.1\nnameserver 2001:4860:4860::8888\n", o.file("etc/resolv.conf").readText())
        assertTrue("antty" in o.file("etc/hosts").readText())
        assertEquals("antty\n", o.file("etc/hostname").readText())
        assertTrue("APT::Sandbox::User \"root\";" in o.file("etc/apt.conf").readText())
        assertEquals("# Environment\n", o.file("AGENTS.md").readText())
        assertEquals("/proc/self/fd", Files.readSymbolicLink(o.file("dev/fd").toPath()).toString())
        assertEquals("/proc/self/fd/2", Files.readSymbolicLink(o.file("dev/stderr").toPath()).toString())
        assertTrue(o.file("dev/pts").isDirectory && o.file("dev/shm").isDirectory)
        assertTrue(o.file("dev/null").isFile)
        // 不留临时文件
        assertFalse(o.dir.walk().any { it.name.endsWith(".tmp") })
    }

    @Test fun fallsBackToPublicDns() {
        assertEquals("nameserver 1.1.1.1\nnameserver 8.8.8.8\n", AnttyOverlay.resolvConf(emptyList()))
        // 不是 IP 的（比如被塞了换行）丢掉
        assertEquals("nameserver 1.1.1.1\nnameserver 8.8.8.8\n", AnttyOverlay.resolvConf(listOf("x\nnameserver 6.6.6.6")))
    }

    /** 环境改得动 /.antty：把文件或子目录换成指向宿主的链接，App 重写时也不会写到外面。 */
    @Test fun rewriteDoesNotFollowLinks() {
        val o = overlay()
        o.write(AnttyOverlay.Content("a"))
        val outside = tmp.newFile("outside.txt").apply { writeText("keep") }
        val outsideDir = tmp.newFolder("outside-dir")
        o.file("AGENTS.md").delete()
        Files.createSymbolicLink(o.file("AGENTS.md").toPath(), outside.toPath())
        o.file("bin").deleteRecursively()
        Files.createSymbolicLink(o.file("bin").toPath(), outsideDir.toPath())
        o.write(AnttyOverlay.Content("b"))
        assertEquals("keep", outside.readText())
        assertEquals(0, outsideDir.list()!!.size)
        assertFalse(Files.isSymbolicLink(o.file("AGENTS.md").toPath()))
        assertEquals("b", o.file("AGENTS.md").readText())
        // bin 链接在目录里像 chroot 一样解析：指向宿主的绝对路径落在 overlay 里面
        assertTrue(o.dir.walk().any { it.name == "su" && it.isFile })
    }

    @Test fun agentsMdOnlyAfterFirstWrite() {
        val o = overlay()
        o.writeAgentsMd("x")
        assertFalse(o.dir.exists())
        o.write(AnttyOverlay.Content("a"))
        o.writeAgentsMd("x")
        assertEquals("x", o.file("AGENTS.md").readText())
    }

    @Test fun profileIsShellNeutral() {
        val p = AnttyOverlay.profile(apt)
        assertFalse("不 export PS1：dash 认不得 \\w", "export PS1" in p)
        assertTrue("PS1='\\w \\$ '" in p)
        assertTrue("~/alpine-home" in p)
        assertTrue("command_not_found_handle" in p)
        assertTrue("apt update && apt install -y" in p)
        // /etc/profile 会重设 PATH，这里把 /.antty/bin 补回最前
        assertTrue("PATH=\"/.antty/bin:\$PATH\"" in p)
        assertTrue("PATH=\"\$HOME/.local/bin:\$PATH\"" in p)
    }

    @Test fun profilePathOrder() {
        // 照 Debian 的 /etc/profile 先把 PATH 重设成标准值，再读片段：/.antty/bin 最前，~/.local/bin 其次，读两次不重复
        val f = kotlin.io.path.createTempFile("profile", ".sh").toFile()
        try {
            f.writeText(AnttyOverlay.profile(apt))
            val out = ProcessBuilder("sh", "-c", "PATH=/usr/bin:/bin; HOME=/root; . \"\$1\"; . \"\$1\"; printf %s \"\$PATH\"", "sh", f.path)
                .redirectErrorStream(true).start().run { inputStream.bufferedReader().readText().also { waitFor() } }
            assertEquals("/.antty/bin:/root/.local/bin:/usr/bin:/bin", out)
        } finally {
            f.delete()
        }
    }

    @Test fun profileWithoutKnownPackageManager() {
        val p = AnttyOverlay.profile(null)
        assertFalse("command_not_found_handle" in p)
        assertTrue("apk add" in AnttyOverlay.profile(distros.packageManager("apk")))
    }

    @Test fun profileBannerOnlyForInteractiveShells() {
        val p = AnttyOverlay.profile(apt)
        val gate = p.indexOf("case \"\$-\" in *i*)")
        assertTrue("提示要放在交互式判断里", gate >= 0)
        assertTrue("bash -lc 不应打印提示", p.indexOf("antty: see ~/AGENTS.md") > gate)
        assertTrue(p.lastIndexOf("esac") > p.indexOf("antty: see ~/AGENTS.md"))
    }

    /** profile 要能被 sh 解析（dash 和 bash 都读它）。 */
    @Test fun profileParsesWithSh() {
        val f = tmp.newFile("p.sh").apply { writeText(AnttyOverlay.profile(apt)) }
        val p = ProcessBuilder("sh", "-n", f.path).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(out, 0, p.waitFor())
    }

    @Test fun mountPointsAreEmptyAndKeepExisting() {
        val rootfs = tmp.newFolder("rootfs").toPath()
        Files.createDirectories(rootfs.resolve("etc/profile.d"))
        Files.createDirectories(rootfs.resolve("etc/apt/apt.conf.d"))
        Files.createDirectories(rootfs.resolve("root"))
        Files.write(rootfs.resolve("root/AGENTS.md"), "old".toByteArray())
        // 环境把挂载点换成指向宿主的链接：不跟着去建
        val outside = File(tmp.root, "outside")
        Files.createSymbolicLink(rootfs.resolve("etc/apt/apt.conf.d/99antty-proot"), outside.toPath())
        AnttyOverlay.ensureMountPoints(rootfs, apt = true)
        assertEquals(0L, Files.size(rootfs.resolve("etc/profile.d/antty.sh")))
        assertEquals("old", String(Files.readAllBytes(rootfs.resolve("root/AGENTS.md"))))
        assertFalse(outside.exists())
        // 没有父目录的（不是这个发行版的东西）不建
        val bare = tmp.newFolder("bare").toPath()
        AnttyOverlay.ensureMountPoints(bare, apt = false)
        assertEquals(0, bare.toFile().list()!!.size)
    }
}
