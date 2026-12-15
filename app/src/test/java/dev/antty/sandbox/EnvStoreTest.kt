package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class EnvStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val dirs by lazy {
        SandboxDirs(files = File(tmp.root, "files"), tmp = File(tmp.root, "cache"), nativeDir = File(tmp.root, "lib"))
    }
    private val store by lazy { EnvStore(dirs) }
    private val legacy get() = dirs.legacyRoot
    private val env get() = dirs.env("debian")

    /** 旧版本的宿主路径（App 看到的和 PRoot 写的两种）。 */
    private val oldRoots get() = listOf(File(legacy, "rootfs").path, "/data/data/dev.antty/files/sandbox/rootfs")

    private fun link(at: File, target: String) {
        at.parentFile.mkdirs()
        Files.createSymbolicLink(at.toPath(), Paths.get(target))
    }

    /** 老版本的 files/sandbox：dpkg 数据库是 link2symlink 的假硬链接（目标是宿主绝对路径）。 */
    private fun legacyEnv(version: String? = "debian-13.7-1") {
        val rootfs = File(legacy, "rootfs")
        File(rootfs, "var/lib/dpkg").mkdirs()
        File(rootfs, "var/lib/dpkg/.l2s.status0001.0001").writeText("Package: bash\n")
        link(File(rootfs, "var/lib/dpkg/.l2s.status0001"), "/data/data/dev.antty/files/sandbox/rootfs/var/lib/dpkg/.l2s.status0001.0001")
        link(File(rootfs, "var/lib/dpkg/status"), File(legacy, "rootfs").path + "/var/lib/dpkg/.l2s.status0001")
        // 普通的链接不动
        link(File(rootfs, "bin"), "usr/bin")
        link(File(rootfs, "etc/resolv.conf"), "/run/resolv.conf")
        File(rootfs, "root/notes.txt").apply { parentFile.mkdirs(); writeText("n") }
        File(rootfs, "etc/os-release").writeText("ID=debian\nVERSION_ID=\"13\"\nPRETTY_NAME=\"Debian GNU/Linux 13 (trixie)\"\n")
        File(legacy, "shm").mkdirs()
        File(legacy, "antty/bin").mkdirs()
        if (version != null) File(legacy, "installed-version").writeText(version)
    }

    private fun target(f: File) = Files.readSymbolicLink(f.toPath()).toString()

    @Test fun migratesLegacySandbox() {
        legacyEnv()
        assertTrue(store.needsMigration())
        store.migrateLegacy(oldRoots)

        assertFalse(legacy.exists())
        assertFalse(store.needsMigration())
        assertTrue(store.isReady(env))
        assertEquals("n", File(env.rootfs, "root/notes.txt").readText())
        assertTrue(env.shm.isDirectory)
        assertTrue(File(env.overlay, "bin").isDirectory)

        // 假硬链接改成新位置的宿主路径，顺着链能读到内容
        val newRoot = EnvStore.hostRoot(env.rootfs)
        assertEquals("$newRoot/var/lib/dpkg/.l2s.status0001", target(File(env.rootfs, "var/lib/dpkg/status")))
        assertEquals("$newRoot/var/lib/dpkg/.l2s.status0001.0001", target(File(env.rootfs, "var/lib/dpkg/.l2s.status0001")))
        assertEquals("Package: bash\n", File(env.rootfs, "var/lib/dpkg/status").readText())
        assertEquals("usr/bin", target(File(env.rootfs, "bin")))
        assertEquals("/run/resolv.conf", target(File(env.rootfs, "etc/resolv.conf")))

        val e = store.get("debian")!!
        assertEquals("Debian", e.name)
        assertEquals(EnvManifest.Source("bundled", "debian-13.7-1"), e.manifest.source)
        assertEquals("13", e.manifest.os?.versionId)
        assertEquals(listOf("debian"), store.list().map { it.id })
    }

    @Test fun migrationResumesAfterInterruption() {
        legacyEnv()
        // 上次搬完 rootfs、改了一个链接、留下一个临时链接后被杀：shm、标记还在老地方，清单还没写
        env.root.mkdirs()
        Files.move(File(legacy, "rootfs").toPath(), env.rootfs.toPath())
        link(File(env.rootfs, "var/lib/dpkg/status.antty-relink"), "/whatever")
        store.migrateLegacy(oldRoots)

        assertFalse(legacy.exists())
        assertTrue(env.shm.isDirectory)
        assertFalse(File(env.rootfs, "var/lib/dpkg/status.antty-relink").exists())
        assertEquals("Package: bash\n", File(env.rootfs, "var/lib/dpkg/status").readText())
        assertEquals("debian-13.7-1", store.get("debian")!!.manifest.source.version)
        // 再做一次什么也不变
        store.migrateLegacy(oldRoots)
        assertEquals(0, EnvStore.relink(env.rootfs.toPath(), oldRoots, EnvStore.hostRoot(env.rootfs)))
    }

    @Test fun migrationWithoutVersionMarkerKeepsBlankVersion() {
        legacyEnv(version = null)
        store.migrateLegacy(oldRoots)
        // 版本为空：重置时安装器按 os-release 认发行版，不会把 /root 当成别的发行版搬走
        assertEquals("", store.get("debian")!!.manifest.source.version)
        assertTrue(store.isReady(env))
    }

    @Test fun migrationKeepsUnknownFilesInLegacyDir() {
        legacyEnv()
        File(legacy, "something-else").writeText("x")
        store.migrateLegacy(oldRoots)
        assertTrue(store.isReady(env))
        assertEquals("x", File(legacy, "something-else").readText())
        assertFalse(File(legacy, "installed-version").exists())
    }

    @Test fun interruptedResetIsNotReady() {
        legacyEnv()
        File(legacy, "rootfs.old").mkdirs()
        store.migrateLegacy(oldRoots)
        assertTrue(env.previous.isDirectory)
        assertFalse("上次重置没做完，要让安装器接着做", store.isReady(env))
    }

    /** App 升级（APK 里的 rootfs 换了版本）不动已有环境，只提示有新版本。 */
    @Test fun newBundledVersionDoesNotReinstall() {
        env.rootfs.mkdirs()
        EnvManifest.write(env.manifest, EnvManifest("debian", "Debian", EnvManifest.Source("bundled", "debian-13.0-1")))
        val e = store.get("debian")!!
        assertTrue(store.isReady(env))
        assertEquals(RootfsInstaller.BUNDLED_VERSION, store.bundledUpdate(e))

        EnvManifest.write(env.manifest, e.manifest.copy(source = EnvManifest.Source("bundled", RootfsInstaller.BUNDLED_VERSION)))
        assertNull(store.bundledUpdate(store.get("debian")!!))
        // 导入的环境不提示
        EnvManifest.write(env.manifest, e.manifest.copy(source = EnvManifest.Source("imported", "x")))
        assertNull(store.bundledUpdate(store.get("debian")!!))
    }

    @Test fun relinkHandlesReadOnlyDirectories() {
        val root = tmp.newFolder("r")
        val dir = File(root, "ro").apply { mkdirs() }
        link(File(dir, "a"), "/old/root/x")
        RootPath.chmod(dir.toPath(), 0x16D) // 0555
        assertEquals(1, EnvStore.relink(root.toPath(), listOf("/old/root"), "/new/root"))
        assertEquals("/new/root/x", target(File(dir, "a")))
        assertFalse(dir.canWrite())
        RootPath.chmod(dir.toPath(), 0x1ED)
    }

    @Test fun invalidIdsAreRejected() {
        assertFalse(SandboxDirs.isValidId("../x"))
        assertFalse(SandboxDirs.isValidId("Debian"))
        assertFalse(SandboxDirs.isValidId(""))
        assertTrue(SandboxDirs.isValidId("ubuntu-2"))
        assertNull(store.get("../files"))
    }

    @Test fun parsesOsRelease() {
        val os = EnvManifest.parseOsRelease("# c\nID=ubuntu\nID_LIKE=\"debian\"\nVERSION_ID='24.04'\nPRETTY_NAME=\"Ubuntu 24.04 LTS\"\n")!!
        assertEquals("ubuntu", os.id)
        assertEquals(listOf("debian"), os.idLike)
        assertEquals("24.04", os.versionId)
        assertEquals("Ubuntu 24.04 LTS", os.prettyName)
        assertNull(EnvManifest.parseOsRelease(""))
    }
}
