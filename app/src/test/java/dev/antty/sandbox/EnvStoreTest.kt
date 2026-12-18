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

    // ---------- 新建、改名、删除、克隆、备份 ----------

    private val adapters by lazy { Distros.parse(File("src/main/assets/distros.json").readText()) }

    /** 从 tar 字节导入成新环境（和 EnvJobs 的导入一样的步骤）。 */
    private fun import(bytes: ByteArray, sha: String = "x"): EnvStore.Env {
        val file = File(tmp.root, "import-${System.nanoTime()}.tar")
        val info = RootfsArchive.inspect(bytes.inputStream(), file.toPath())
        val staging = store.newStaging()
        RootfsArchive.extract(file.toPath(), File(staging, "rootfs").toPath(), info.strip)
        return store.finishNew(staging, EnvManifest.Source(EnvManifest.SOURCE_IMPORTED, sha256 = sha), adapters, now = 5)
    }

    @Test fun importsAlpineTarball() {
        val env = import(TestTars.gzip(TestTars.miniRootfs(prefix = "alpine/")))
        assertEquals("alpine", env.id)
        assertEquals("Alpine", env.name)
        assertEquals("apk", env.manifest.packageManager)
        assertEquals("/bin/sh", env.manifest.shell)
        assertEquals("alpine", env.manifest.os?.id)
        assertTrue(store.isReady(env.dirs))
        assertEquals(listOf("alpine"), store.list().map { it.id })
        // 第二个同样的：id 和名字都不重
        val second = import(TestTars.miniRootfs())
        assertEquals("alpine-2", second.id)
        assertEquals("Alpine 2", second.name)
        // 临时目录不留
        assertEquals(setOf("alpine", "alpine-2"), dirs.envsRoot.list()!!.toSet())
    }

    @Test fun importWithoutOsReleaseAndWrongArch() {
        val env = import(TestTars.miniRootfs(osRelease = null))
        assertEquals("unknown", env.manifest.os?.id)
        // 没有 os-release 也按文件认出了 apk
        assertEquals("apk", env.manifest.packageManager)
        try {
            import(TestTars.miniRootfs(machine = 62))
            throw AssertionError("x86_64 should be rejected")
        } catch (e: EnvStore.NotInstallable) {
            assertEquals(ArchCheck.Result.WrongArch(62, "x86_64"), e.result)
        }
        store.cleanupIncomplete()
        assertEquals(setOf(env.id), dirs.envsRoot.list()!!.toSet())
    }

    @Test fun pacmanFixesAreRecorded() {
        val tar = TestTars.tar(
            TestTars.D("bin"), TestTars.D("etc"), TestTars.D("usr/bin"),
            TestTars.F("bin/bash", TestTars.elf(183), 0x1ED), TestTars.L("bin/sh", "bash"),
            TestTars.F("usr/bin/pacman"), TestTars.F("etc/os-release", "ID=archarm\nID_LIKE=arch\nNAME=\"Arch Linux ARM\"\n".toByteArray()),
            TestTars.F("etc/passwd", "root:x:0:0::/root:/bin/bash\n".toByteArray()),
            TestTars.F("etc/pacman.conf", "[options]\nCheckSpace\nDownloadUser = alpm\n".toByteArray()),
        )
        val env = import(tar)
        assertEquals("pacman", env.manifest.packageManager)
        assertEquals("/bin/bash", env.manifest.shell)
        assertEquals(listOf("pacman-download-user", "pacman-checkspace", "pacman-sandbox"), env.manifest.appliedFixes)
        assertEquals("Arch Linux ARM", env.name)
    }

    @Test fun renameDefaultAndDelete() {
        val a = import(TestTars.miniRootfs())
        assertEquals(a.id, store.defaultEnv(a.id).id)
        // 内置的 debian 不在：默认退回第一个装好的
        assertEquals(a.id, store.defaultEnv("gone").id)
        assertEquals("Work", store.rename(a.id, "  Work ").name)
        try { store.rename(a.id, "bad\nname"); throw AssertionError() } catch (e: IllegalArgumentException) {}
        assertEquals("Work", store.get(a.id)!!.name)
        // proot 留下的 000 占位目录、只读目录也删得掉
        val placeholder = File(a.dirs.rootfs, "root/.config/antty")
        placeholder.mkdirs()
        Files.setPosixFilePermissions(placeholder.toPath(), emptySet())
        Files.setPosixFilePermissions(File(a.dirs.rootfs, "root/.config").toPath(), emptySet())
        store.delete(a.id)
        assertFalse(a.dirs.root.exists())
        assertTrue(store.list().isEmpty())
        assertEquals("debian", store.defaultEnv(a.id).id)
    }

    @Test fun cloneRelinksFakeHardLinks() {
        val a = import(TestTars.miniRootfs())
        val root = a.dirs.rootfs
        val host = EnvStore.hostRoot(root)
        File(root, "var/lib").mkdirs()
        File(root, "var/lib/.l2s.status0001.0002").writeText("db")
        link(File(root, "var/lib/.l2s.status0001"), "$host/var/lib/.l2s.status0001.0002")
        link(File(root, "var/lib/status"), "$host/var/lib/.l2s.status0001")
        // 权限 000 的文件也复制
        File(root, "secret").writeText("s")
        Files.setPosixFilePermissions(File(root, "secret").toPath(), emptySet())
        val b = store.clone(a.id, listOf("/data/data/dev.antty/files/envs/${a.id}/rootfs"))
        assertEquals("alpine-2", b.id)
        assertEquals("Alpine 2", b.name)
        val newHost = EnvStore.hostRoot(b.dirs.rootfs)
        assertEquals("$newHost/var/lib/.l2s.status0001", target(File(b.dirs.rootfs, "var/lib/status")))
        assertEquals("db", File(b.dirs.rootfs, "var/lib/status").readText())
        assertEquals("/bin/busybox", target(File(b.dirs.rootfs, "bin/sh")))
        assertEquals(emptySet<Any>(), Files.getPosixFilePermissions(File(b.dirs.rootfs, "secret").toPath()))
        // 源环境不变
        assertEquals("$host/var/lib/.l2s.status0001", target(File(root, "var/lib/status")))
        assertEquals(emptySet<Any>(), Files.getPosixFilePermissions(File(root, "secret").toPath()))
    }

    @Test fun backupCanBeImportedAgain() {
        val a = import(TestTars.miniRootfs())
        val root = a.dirs.rootfs
        val host = EnvStore.hostRoot(root)
        File(root, "root/work").mkdirs()
        File(root, "root/work/.l2s.f0001.0002").writeText("data")
        link(File(root, "root/work/.l2s.f0001"), "$host/root/work/.l2s.f0001.0002")
        link(File(root, "root/work/f"), "$host/root/work/.l2s.f0001")
        val out = java.io.ByteArrayOutputStream()
        store.backup(a.id, out)
        // 再导入：从别的位置来的假硬链接按 Android 的路径样子认，这里在 JVM 上用自己的路径样子测
        val file = File(tmp.root, "backup.tar.gz")
        file.writeBytes(out.toByteArray())
        val info = RootfsArchive.inspect(file.inputStream(), File(tmp.root, "copy").toPath())
        assertEquals(RootfsArchive.Compression.GZIP, info.compression)
        assertEquals(0, info.strip)
        val staging = store.newStaging()
        RootfsArchive.extract(File(tmp.root, "copy").toPath(), File(staging, "rootfs").toPath(), info.strip)
        val pattern = Regex("^(" + Regex.escape(dirs.envsRoot.canonicalPath) + "/[a-z0-9-]+/rootfs)(?:/|$)")
        val foreign = EnvStore.foreignRoots(File(staging, "rootfs").toPath(), "/nowhere", pattern)
        assertEquals(listOf(host), foreign)
        val b = store.finishNew(staging, EnvManifest.Source(EnvManifest.SOURCE_IMPORTED), adapters)
        // finishNew 只按 Android 的样子认；这里手动按 JVM 的路径改一次再看
        EnvStore.relink(b.dirs.rootfs.toPath(), foreign, EnvStore.hostRoot(b.dirs.rootfs))
        assertEquals("data", File(b.dirs.rootfs, "root/work/f").readText())
        assertTrue(Files.isSymbolicLink(File(b.dirs.rootfs, "bin/sh").toPath()))
    }

    @Test fun foreignRootsMatchAndroidLayouts() {
        val t = tmp.newFolder("t")
        link(File(t, "a"), "/data/data/dev.antty/files/envs/ubuntu/rootfs/x/.l2s.a0001")
        link(File(t, "b"), "/data/user/10/dev.antty/files/sandbox/rootfs/.l2s.b0001")
        link(File(t, "c"), "/data/data/dev.antty/files/envs/self/rootfs/.l2s.c0001")
        link(File(t, "d"), "usr/bin")
        assertEquals(
            listOf("/data/data/dev.antty/files/envs/ubuntu/rootfs", "/data/user/10/dev.antty/files/sandbox/rootfs"),
            EnvStore.foreignRoots(t.toPath(), "/data/data/dev.antty/files/envs/self/rootfs"),
        )
    }

    @Test fun newIdsAreSafe() {
        assertEquals("ubuntu", store.newId("Ubuntu"))
        assertEquals("arch-linux-arm", store.newId("Arch Linux ARM"))
        assertEquals("env", store.newId("中文"))
        File(dirs.envsRoot, "ubuntu").mkdirs()
        assertEquals("ubuntu-2", store.newId("ubuntu"))
        assertTrue(SandboxDirs.isValidId(store.newId("-".repeat(50) + "x")))
    }
}
