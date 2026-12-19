package dev.antty.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class PullTempTest {
    private fun root(): Path = Files.createTempDirectory("pulltemp").also { File(it.toFile(), "tmp").mkdirs() }

    @Test fun removesEmptyTempFile() {
        val r = root()
        val f = File(r.toFile(), "tmp/.a.bin.antty-pull-123").apply { createNewFile() }
        assertTrue(PullTemp.remove(r, "/tmp/.a.bin.antty-pull-123") { true })
        assertFalse(f.exists())
    }

    @Test fun keepsWhatItCannotVouchFor() {
        val r = root()
        // 名字不对
        val other = File(r.toFile(), "tmp/notes.txt").apply { createNewFile() }
        assertFalse(PullTemp.remove(r, "/tmp/notes.txt") { true })
        assertTrue(other.exists())
        // 不是空的（已经写过东西）
        val full = File(r.toFile(), "tmp/.b.antty-pull-1").apply { writeText("x") }
        assertFalse(PullTemp.remove(r, "/tmp/.b.antty-pull-1") { true })
        assertTrue(full.exists())
        // 和 App 手里的 fd 不是同一个文件
        val swapped = File(r.toFile(), "tmp/.c.antty-pull-1").apply { createNewFile() }
        assertFalse(PullTemp.remove(r, "/tmp/.c.antty-pull-1") { false })
        assertTrue(swapped.exists())
        // 相对路径
        assertFalse(PullTemp.remove(r, "tmp/.c.antty-pull-1") { true })
        assertTrue(swapped.exists())
    }

    @Test fun staysInsideTheRoot() {
        val r = root()
        val outside = Files.createTempDirectory("pulltemp-outside")
        val victim = File(outside.toFile(), ".d.antty-pull-1").apply { createNewFile() }
        // 环境里的绝对链接从根算起，指不到宿主的同名路径
        Files.createSymbolicLink(r.resolve("tmp/out"), outside)
        assertFalse(PullTemp.remove(r, "/tmp/out/.d.antty-pull-1") { true })
        assertTrue(victim.exists())
        // 最后一段是链接：不跟随，也不是普通文件
        Files.createSymbolicLink(r.resolve("tmp/.e.antty-pull-1"), victim.toPath())
        assertFalse(PullTemp.remove(r, "/tmp/.e.antty-pull-1") { true })
        assertTrue(victim.exists())
    }
}
