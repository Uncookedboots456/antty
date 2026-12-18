package dev.antty.sandbox

import dev.antty.sandbox.TestTars.D
import dev.antty.sandbox.TestTars.F
import dev.antty.sandbox.TestTars.H
import dev.antty.sandbox.TestTars.L
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

class TarExtractTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun apply(root: Path, bytes: ByteArray, layer: Boolean = false, strip: Int = 0) =
        TarArchiveInputStream(bytes.inputStream()).use { TarExtract(root, strip, layer).all(it) }

    private fun text(p: Path) = String(Files.readAllBytes(p))

    @Test fun normalize() {
        assertEquals("a/b", TarExtract.normalize("./a/b/"))
        assertNull(TarExtract.normalize("./"))
        assertNull(TarExtract.normalize("top/", strip = 1))
        assertEquals("bin/sh", TarExtract.normalize("top/bin/sh", strip = 1))
        assertThrows { TarExtract.normalize("/etc/passwd") }
        assertThrows { TarExtract.normalize("a/../../x") }
    }

    @Test fun whiteoutsRemoveLowerLayerFiles() {
        val root = tmp.newFolder("root").toPath()
        apply(root, TestTars.tar(D("etc"), F("etc/a", "1".toByteArray()), F("etc/b", "2".toByteArray()), D("opt/x"), F("opt/x/y")), layer = true)
        apply(root, TestTars.tar(F("etc/.wh.a"), F("opt/.wh.x"), F("etc/c", "3".toByteArray())), layer = true)
        assertFalse(Files.exists(root.resolve("etc/a"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(root.resolve("opt/x"), NOFOLLOW_LINKS))
        assertEquals("2", text(root.resolve("etc/b")))
        assertEquals("3", text(root.resolve("etc/c")))
        // 标记本身不落盘
        assertFalse(Files.exists(root.resolve("etc/.wh.a"), NOFOLLOW_LINKS))
    }

    @Test fun opaqueDirKeepsOnlyThisLayer() {
        val root = tmp.newFolder("root").toPath()
        apply(root, TestTars.tar(D("var/lib"), F("var/lib/old"), D("var/lib/sub"), F("var/lib/sub/deep")), layer = true)
        // 不透明标记在这一层的新文件之后、之前都要对
        apply(root, TestTars.tar(D("var/lib"), F("var/lib/new1"), F("var/lib/.wh..wh..opq"), F("var/lib/new2")), layer = true)
        val names = Files.list(root.resolve("var/lib")).use { s -> s.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(listOf("new1", "new2"), names)
    }

    @Test fun whiteoutOnlyInLayerMode() {
        val root = tmp.newFolder("root").toPath()
        apply(root, TestTars.tar(F("a"), F(".wh.a")))
        assertTrue(Files.exists(root.resolve(".wh.a")))
        assertTrue(Files.exists(root.resolve("a")))
    }

    @Test fun layerCanReplaceFileWithDirectoryAndBack() {
        val root = tmp.newFolder("root").toPath()
        apply(root, TestTars.tar(F("x", "file".toByteArray()), D("y"), F("y/z")), layer = true)
        apply(root, TestTars.tar(D("x"), F("x/inner"), F("y", "now a file".toByteArray())), layer = true)
        assertTrue(Files.isDirectory(root.resolve("x")))
        assertEquals("now a file", text(root.resolve("y")))
    }

    @Test fun whiteoutDoesNotFollowLinksOut() {
        val root = tmp.newFolder("root").toPath()
        val outside = tmp.newFolder("outside").toPath()
        Files.write(outside.resolve("keep"), "k".toByteArray())
        apply(root, TestTars.tar(L("etc", outside.toString())), layer = true)
        apply(root, TestTars.tar(F("etc/.wh.keep")), layer = true)
        // etc 是指向宿主的绝对链接：在根里解析成 <root>/<outside>，宿主上的文件不动
        assertTrue(Files.exists(outside.resolve("keep")))
    }

    @Test fun stripAndHardLinks() {
        val root = tmp.newFolder("root").toPath()
        apply(root, TestTars.tar(D("top"), D("top/bin"), F("top/bin/a", "x".toByteArray(), 0x1ED), H("top/bin/b", "top/bin/a")), strip = 1)
        assertEquals("x", text(root.resolve("bin/b")))
        assertTrue(Files.isExecutable(root.resolve("bin/a")))
        assertFalse(Files.exists(root.resolve("top")))
    }

    @Test fun rejectsEscapes() {
        val root = tmp.newFolder("root").toPath()
        assertThrows { apply(root, TestTars.tar(F("../evil"))) }
        assertThrows { apply(root, TestTars.tar(F("a/.wh..."), F("a/.wh.")), layer = true) }
    }

    private fun assertThrows(block: () -> Unit) {
        try { block() } catch (e: IOException) { return }
        throw AssertionError("expected IOException")
    }
}
