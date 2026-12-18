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

    /** 把 .xz 第一个块头里 LZMA2 的字典大小改成 [dictByte]（40 = 4 GiB），重算块头的 CRC32。 */
    private fun withDict(xz: ByteArray, dictByte: Int): ByteArray {
        val b = xz.copyOf()
        val start = 12 // 流头
        val size = ((b[start].toInt() and 0xFF) + 1) * 4
        // 块头：大小、标志、[未压缩/压缩大小…]、过滤器 ID 0x21、属性长度 1、属性
        var p = start + 2
        while (!(b[p].toInt() == 0x21 && b[p + 1].toInt() == 1)) p++
        b[p + 2] = dictByte.toByte()
        val crc = java.util.zip.CRC32().apply { update(b, start, size - 4) }.value
        for (k in 0 until 4) b[start + size - 4 + k] = (crc ushr (8 * k)).toByte()
        return b
    }

    @Test fun xzWithHugeDictionaryIsRefused() {
        // 审查发现：XZ 解压没有内存上限，不可信的包能声明几 GiB 的字典让 App OOM
        val xz = withDict(TestTars.xz(TestTars.miniRootfs()), 36)
        try {
            inspect(xz)
            fail("huge dictionary should be refused")
        } catch (e: org.apache.commons.compress.MemoryLimitException) {
            assertEquals("corrupt", dev.antty.session.EnvJobs.failureCode(e))
        }
    }

    @Test fun copyAndHashDoesNotParse() {
        // 目录安装先只复制、算摘要，核对过才解析：不是 tar 的内容这里不报格式错误
        val junk = "not an archive at all".toByteArray()
        val copy = tmp.newFile().toPath()
        val c = RootfsArchive.copyAndHash(junk.inputStream(), copy)
        assertEquals(TestTars.sha256(junk), c.sha256)
        assertEquals(junk.size.toLong(), c.size)
        assertTrue(Files.readAllBytes(copy).contentEquals(junk))
        val info = RootfsArchive.scan(copy, RootfsArchive.copyAndHash(TestTars.miniRootfs().inputStream(), copy))
        assertEquals(RootfsArchive.Compression.NONE, info.compression)
    }
}
