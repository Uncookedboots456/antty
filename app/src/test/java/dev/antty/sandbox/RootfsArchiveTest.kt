package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class RootfsArchiveTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun inspect(bytes: ByteArray): RootfsArchive.Info =
        RootfsArchive.inspect(bytes.inputStream(), tmp.newFile().toPath())

    @Test fun detectsFormats() {
        val tar = TestTars.miniRootfs()
        assertEquals(RootfsArchive.Compression.NONE, inspect(tar).compression)
        assertEquals(RootfsArchive.Compression.GZIP, inspect(TestTars.gzip(tar)).compression)
        assertEquals(RootfsArchive.Compression.XZ, inspect(TestTars.xz(tar)).compression)
        for ((bytes, kind) in listOf(
            byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 0, 0) to "zstd",
            "BZh91AY".toByteArray() to "bzip2",
            "hello world, not an archive".toByteArray() to "unknown",
        )) {
            try {
                inspect(bytes)
                fail("$kind should be rejected")
            } catch (e: RootfsArchive.UnsupportedFormat) {
                assertEquals(kind, e.kind)
            }
        }
    }

    @Test fun shaIsOfTheFileAsGiven() {
        val gz = TestTars.gzip(TestTars.miniRootfs())
        val info = inspect(gz)
        assertEquals(TestTars.sha256(gz), info.sha256)
        assertEquals(gz.size.toLong(), info.size)
    }

    @Test fun stripsSingleTopDirWithBinAndEtc() {
        assertEquals(1, inspect(TestTars.miniRootfs(prefix = "alpine-rootfs/")).strip)
        assertEquals(0, inspect(TestTars.miniRootfs()).strip)
        assertEquals(0, inspect(TestTars.miniRootfs(prefix = "./")).strip)
        // 一个顶层目录，但不像根文件系统：不剥
        assertEquals(0, RootfsArchive.stripFor(listOf("docs/", "docs/readme", "docs/bin/x")))
        assertEquals(1, RootfsArchive.stripFor(listOf("./r/", "./r/bin/sh", "./r/etc/passwd")))
        assertEquals(0, RootfsArchive.stripFor(listOf("r/bin/sh", "r/etc/passwd", "other")))
    }

    @Test fun extractWithStrip() {
        val file = tmp.newFile().toPath()
        Files.write(file, TestTars.gzip(TestTars.miniRootfs(prefix = "top/")))
        val into = tmp.root.toPath().resolve("out")
        RootfsArchive.extract(file, into, strip = 1)
        assertEquals(ArchCheck.Result.Ok, ArchCheck.check(into))
        assertEquals("/bin/sh", EnvManifest.rootShell(into))
    }

    @Test fun archCheck() {
        val root = tmp.newFolder("r").toPath()
        assertEquals(ArchCheck.Result.NoShell, ArchCheck.check(root))
        Files.createDirectories(root.resolve("usr/bin"))
        Files.createSymbolicLink(root.resolve("bin"), java.nio.file.Paths.get("usr/bin"))
        Files.write(root.resolve("usr/bin/dash"), TestTars.elf(62))
        Files.createSymbolicLink(root.resolve("usr/bin/sh"), java.nio.file.Paths.get("dash"))
        assertEquals(ArchCheck.Result.WrongArch(62, "x86_64"), ArchCheck.check(root))
        Files.write(root.resolve("usr/bin/dash"), TestTars.elf(183))
        assertEquals(ArchCheck.Result.Ok, ArchCheck.check(root))
        Files.write(root.resolve("usr/bin/dash"), "#!/bin/busybox sh\n".toByteArray())
        assertEquals(ArchCheck.Result.NotElf, ArchCheck.check(root))
        // 指到根外面的绝对链接在根里解析，不读宿主的 /bin/sh
        Files.delete(root.resolve("usr/bin/sh"))
        Files.createSymbolicLink(root.resolve("usr/bin/sh"), java.nio.file.Paths.get("/does/not/exist"))
        assertEquals(ArchCheck.Result.NoShell, ArchCheck.check(root))
        assertTrue(ArchCheck.machineOf(TestTars.elf(40), 64) is ArchCheck.Result.WrongArch)
    }
}
