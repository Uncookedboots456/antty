package dev.antty.sandbox

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths

class RootfsInstallerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dirs by lazy {
        SandboxDirs(
            root = File(tmp.root, "sandbox"),
            tmp = File(tmp.root, "cache"),
            nativeDir = File(tmp.root, "native"),
            config = File(tmp.root, "config"),
        )
    }

    private sealed class E(val name: String) {
        class Dir(name: String, val mode: Int = 0x1ED) : E(name)
        class Reg(name: String, val text: String, val mode: Int = 0x1A4) : E(name)
        class Sym(name: String, val target: String) : E(name)
        class Hard(name: String, val target: String) : E(name)
        class Chr(name: String) : E(name)
    }

    private fun tarXz(vararg entries: E): ByteArray {
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(XZCompressorOutputStream(out)).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
            for (e in entries) {
                val entry = when (e) {
                    is E.Dir -> TarArchiveEntry(e.name.trimEnd('/') + "/").apply { mode = 0x4000 or e.mode }
                    is E.Reg -> TarArchiveEntry(e.name, true).apply { mode = 0x8000 or e.mode; size = e.text.toByteArray().size.toLong() }
                    is E.Sym -> TarArchiveEntry(e.name, TarArchiveEntry.LF_SYMLINK).apply { linkName = e.target }
                    is E.Hard -> TarArchiveEntry(e.name, TarArchiveEntry.LF_LINK).apply { linkName = e.target }
                    is E.Chr -> TarArchiveEntry(e.name, TarArchiveEntry.LF_CHR)
                }
                tar.putArchiveEntry(entry)
                if (e is E.Reg) tar.write(e.text.toByteArray())
                tar.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    /** 一个缩小版的 Debian：合并 /usr、绝对链接、硬链接、dpkg 的转移记录。 */
    private fun debianLike(vararg extra: E): ByteArray = tarXz(
        E.Dir("./"),
        E.Sym("./bin", "usr/bin"),
        E.Dir("./usr/bin"),
        E.Reg("./usr/bin/bash", "bash", 0x1ED),
        E.Reg("./usr/bin/su", "real su", 0x9ED), // 04755
        E.Reg("./usr/bin/perl", "perl", 0x1ED),
        E.Hard("./usr/bin/perl5.40.1", "./usr/bin/perl"),
        E.Dir("./var/lib/dpkg"),
        E.Reg("./var/lib/dpkg/diversions", "/lib64\n/.lib64.usr-is-merged\nbase-files\n"),
        E.Dir("./etc/apt/apt.conf.d"),
        E.Reg("./etc/hostname", ""),
        E.Sym("./etc/resolv.conf", "/run/systemd/resolve/stub-resolv.conf"),
        E.Dir("./dev"),
        E.Chr("./dev/null"),
        E.Dir("./root", 0x1C0),
        E.Reg("./root/.bashrc", "# skel"),
        E.Dir("./proc", 0x16D), // 0555
        *extra,
    )

    private fun install(bytes: ByteArray) = RootfsInstaller(dirs).install({ bytes.inputStream() })

    private fun f(path: String) = File(dirs.rootfs, path)

    @Test fun installsDebianLayout() {
        install(debianLike())
        assertTrue(RootfsInstaller(dirs).isInstalled())
        assertEquals(RootfsInstaller.BUNDLED_VERSION, dirs.installedMarker.readText())
        assertEquals("usr/bin", Files.readSymbolicLink(f("bin").toPath()).toString())
        assertEquals("bash", f("bin/bash").readText())
        assertTrue(f("usr/bin/bash").canExecute())
        // 硬链接解成一份副本
        assertEquals("perl", f("usr/bin/perl5.40.1").readText())
        assertTrue(f("usr/bin/perl5.40.1").canExecute())
        // 设备文件跳过；/dev 里的链接和 shm 挂载点由安装器放
        assertFalse(f("dev/null").exists())
        assertEquals("/proc/self/fd", Files.readSymbolicLink(f("dev/fd").toPath()).toString())
        assertTrue(f("dev/shm").isDirectory)
        // resolv.conf 原来是指向 /run 的链接：换成普通文件，不顺着链接写
        assertFalse(Files.isSymbolicLink(f("etc/resolv.conf").toPath()))
        assertTrue("nameserver" in f("etc/resolv.conf").readText())
        assertEquals("antty\n", f("etc/hostname").readText())
        assertTrue("APT::Sandbox::User \"root\";" in f("etc/apt/apt.conf.d/99antty-proot").readText())
        assertTrue("PS1='\\w \\$ '" in f("etc/profile.d/antty.sh").readText())
        // 0555 的目录照样能写进去（自己总有 rwx）
        assertTrue(f("proc").canWrite())
        assertFalse(File(dirs.root, "rootfs.staging").exists())
        assertFalse(File(dirs.root, "rootfs.old").exists())
    }

    @Test fun divertsSuAndInstallsShims() {
        install(debianLike())
        // Debian 的 su 改名成 su.distrib，原处和 /usr/local/bin 都是转给 antty 的小脚本
        assertEquals("real su", f("usr/bin/su.distrib").readText())
        for ((path, bridge) in RootfsInstaller.SHIMS) {
            val shim = f(path.removePrefix("/"))
            assertEquals(path, "#!/bin/sh\nexec /usr/local/bin/antty $bridge \"\$@\"\n", shim.readText())
            assertTrue(path, shim.canExecute())
        }
        assertEquals(
            "/lib64\n/.lib64.usr-is-merged\nbase-files\n" +
                "/usr/bin/su\n/usr/bin/su.distrib\n:\n" +
                "/usr/bin/adb\n/usr/bin/adb.distrib\n:\n",
            f("var/lib/dpkg/diversions").readText(),
        )
        // 再登记一次不会重复
        RootfsInstaller.divert(dirs.rootfs.toPath(), "/usr/bin/su")
        assertEquals(1, f("var/lib/dpkg/diversions").readText().split("\n").count { it == "/usr/bin/su" })
    }

    @Test fun followsSymlinksInsideRootOnly() {
        val hostRun = File(tmp.root, "hostrun").apply { mkdirs() }
        install(
            debianLike(
                // 绝对链接指向「宿主」路径：后面的条目要落在根文件系统里同名的位置
                E.Sym("./var/run", hostRun.path),
                E.Reg("./var/run/evil", "x"),
                // 经过合并 /usr 的 bin 链接写文件
                E.Reg("./bin/extra", "extra", 0x1ED),
                E.Sym("./etc/up", "../../.."),
                E.Reg("./etc/up/escaped", "y"),
            ),
        )
        assertEquals(0, hostRun.list()!!.size)
        assertEquals("x", f(hostRun.path.removePrefix("/") + "/evil").readText())
        assertEquals("extra", f("usr/bin/extra").readText())
        // ../../.. 到根为止
        assertEquals("y", f("escaped").readText())
        assertFalse(File(tmp.root, "escaped").exists())
    }

    @Test fun rejectsEntriesLeavingRoot() {
        for (bad in listOf("../x", "./a/../../x", "/etc/passwd")) {
            try {
                install(tarXz(E.Dir("./"), E.Reg(bad, "x")))
                fail("accepted $bad")
            } catch (e: IOException) {
                // 预期
            }
        }
        try {
            install(tarXz(E.Dir("./"), E.Hard("./x", "../../etc/passwd")))
            fail("accepted hard link out of root")
        } catch (e: IOException) {
            // 预期
        }
        assertFalse(RootfsInstaller(dirs).isInstalled())
    }

    @Test fun keepsAlpineHomeWhenSwitchingDistro() {
        // 装着旧的 Alpine 环境，主目录里有用户的东西，还有一个指向宿主的链接
        val outside = File(tmp.root, "outside").apply { mkdirs(); File(this, "precious").writeText("p") }
        f("root/.config/antty").mkdirs()
        f("root/project").mkdirs()
        f("root/project/main.py").writeText("print(1)")
        f("root/AGENTS.md").writeText("Alpine Linux (musl)")
        Files.createSymbolicLink(f("root/link").toPath(), outside.toPath())
        f("etc").mkdirs()
        Files.createSymbolicLink(f("etc/evil").toPath(), outside.toPath())
        dirs.installedMarker.writeText("alpine-3.22-1")

        install(debianLike())

        val home = f("root/alpine-home")
        assertEquals("print(1)", File(home, "project/main.py").readText())
        assertFalse("旧的 AGENTS.md 已过时", File(home, "AGENTS.md").exists())
        assertFalse("空的挂载点删掉", File(home, ".config").exists())
        assertTrue(Files.isSymbolicLink(File(home, "link").toPath()))
        assertEquals("# skel", f("root/.bashrc").readText())
        // 删旧环境时不跟随链接
        assertEquals("p", File(outside, "precious").readText())
        assertFalse(File(dirs.root, "rootfs.old").exists())
        assertEquals(RootfsInstaller.BUNDLED_VERSION, dirs.installedMarker.readText())
    }

    @Test fun keepsHomeWithinSameDistro() {
        f("root").mkdirs()
        f("root/notes.txt").writeText("n")
        dirs.installedMarker.writeText("debian-13.7-1")
        install(debianLike())
        assertEquals("n", f("root/notes.txt").readText())
        assertFalse(f("root/.bashrc").exists())
        assertFalse(f("root/debian-home").exists())
    }

    @Test fun recoversFromInterruptedUpgrade() {
        // 上次换到一半：旧环境在 rootfs.old，主目录已经搬进没装完的新环境，标记还是旧版本
        val old = File(dirs.root, "rootfs.old").apply { mkdirs() }
        File(old, "etc").mkdirs()
        f("root/alpine-home").mkdirs()
        f("root/alpine-home/work.txt").writeText("w")
        dirs.installedMarker.writeText("alpine-3.22-1")

        install(debianLike())

        assertEquals("w", f("root/alpine-home/work.txt").readText())
        assertFalse(old.exists())
        assertTrue(RootfsInstaller(dirs).isInstalled())
    }

    @Test fun freshInstallHasNoOldHome() {
        install(debianLike())
        assertFalse(f("root/alpine-home").exists())
        assertEquals("# skel", f("root/.bashrc").readText())
    }

    @Test fun rootPathResolution() {
        val root = tmp.newFolder("r").toPath()
        Files.createDirectories(root.resolve("usr/bin"))
        Files.createSymbolicLink(root.resolve("bin"), Paths.get("usr/bin"))
        Files.createSymbolicLink(root.resolve("abs"), Paths.get("/usr"))
        Files.createSymbolicLink(root.resolve("loop"), Paths.get("loop"))
        assertEquals(root.resolve("usr/bin/x"), RootPath.resolve(root, "/bin/x"))
        assertEquals(root.resolve("usr/bin"), RootPath.resolve(root, "abs/bin"))
        assertEquals(root.resolve("bin"), RootPath.resolve(root, "bin", followLast = false))
        assertEquals(root, RootPath.resolve(root, "../../.."))
        assertEquals(root.resolve("usr"), RootPath.resolve(root, "bin/.."))
        try {
            RootPath.resolve(root, "loop/x")
            fail("loop")
        } catch (e: IOException) {
            // 预期
        }
    }

    @Test fun deleteTreeDoesNotFollowLinks() {
        val outside = tmp.newFolder("keep").apply { File(this, "a").writeText("a") }
        val tree = tmp.newFolder("tree")
        File(tree, "sub").mkdirs()
        Files.createSymbolicLink(File(tree, "sub/out").toPath(), outside.toPath())
        File(tree, "locked/inner").mkdirs()
        File(tree, "locked/inner/f").writeText("f")
        RootPath.chmod(File(tree, "locked").toPath(), 0)
        RootPath.deleteTree(tree.toPath())
        assertFalse(tree.exists())
        assertEquals("a", File(outside, "a").readText())
    }

    @Test fun profileIsShellNeutral() {
        val p = RootfsInstaller.PROFILE
        assertFalse("不 export PS1：dash 认不得 \\w", "export PS1" in p)
        assertTrue("~/alpine-home" in p)
        assertTrue("command_not_found_handle" in p)
    }
}
