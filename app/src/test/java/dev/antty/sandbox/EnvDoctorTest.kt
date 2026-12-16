package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths

class EnvDoctorTest {
    @get:Rule val tmp = TemporaryFolder()

    private val root: Path by lazy { tmp.newFolder("rootfs").toPath() }
    /** 旧版 PRoot 在链接里写的宿主路径（和测试目录不同，模拟 /data/data/... 和 /data/user/0/... 两种写法）。 */
    private val hostRoot = "/data/data/dev.antty/files/sandbox/rootfs"

    private fun doctor() = EnvDoctor(root, listOf(hostRoot, root.toString()))

    private fun file(path: String, text: String = "x\n"): Path {
        val p = root.resolve(path.removePrefix("/"))
        Files.createDirectories(p.parent)
        Files.write(p, text.toByteArray())
        return p
    }

    private fun link(path: String, target: String): Path {
        val p = root.resolve(path.removePrefix("/"))
        Files.createDirectories(p.parent)
        Files.createSymbolicLink(p, Paths.get(target))
        return p
    }

    private fun exists(path: String) = Files.exists(root.resolve(path.removePrefix("/")), NOFOLLOW_LINKS)
    private fun read(path: String) = String(Files.readAllBytes(root.resolve(path.removePrefix("/"))))

    private val status = """
        |Package: coreutils
        |Status: install ok installed
        |Architecture: arm64
        |
        |Package: libssl3t64
        |Status: install ok unpacked
        |Multi-Arch: same
        |Architecture: arm64
        |Description: ssl
        | Status: not a field
        |
        |Package: foo
        |Status: install reinstreq half-installed
        |Architecture: all
        |
        |Package: tzdata
        |Status: install ok triggers-pending
        |Architecture: all
        |""".trimMargin()

    /** 旧版 PRoot 弄坏的样子（照真机上看到的）。 */
    private fun damage() {
        val d = "/var/lib/dpkg"
        link("$d/.l2s.status0001", "$hostRoot$d/.l2s.status0001.0002") // 内容文件已经被删
        link("$d/status", "$hostRoot$d/.l2s.status0001")
        link("$d/status-old", "$hostRoot$d/.l2s.status0001")
        file("$d/status-new", status)
        file("$d/diversions", "")
        file("$d/info/libssl3t64:arm64.list", "/.\n/usr\n/usr/lib/aarch64-linux-gnu/ossl-modules/legacy.so\n/usr/share/doc/libssl3t64/copyright\n")
        file("$d/info/coreutils.list", "/bin/ls\n")
        val m = "/usr/lib/aarch64-linux-gnu/ossl-modules"
        link("$m/.l2s.legacy.so0001", "$hostRoot$m/.l2s.legacy.so0001.0002")
        link("$m/legacy.so", "$hostRoot$m/.l2s.legacy.so0001")
        link("$m/legacy.so.dpkg-tmp", "$hostRoot$m/.l2s.legacy.so0001")
        // 升级完没删掉的旧版本
        file("/usr/lib/aarch64-linux-gnu/engines-3/afalg.so", "new")
        file("/usr/lib/aarch64-linux-gnu/engines-3/afalg.so.dpkg-tmp", "old")
        // 完好的假硬链接做的 .dpkg-tmp：删掉之后它的 .l2s 文件就没人用了
        val l = "/usr/lib/aarch64-linux-gnu"
        file("$l/libcrypto.so.3", "new")
        file("$l/.l2s.libcrypto.so.30001.0001", "old")
        link("$l/.l2s.libcrypto.so.30001", "$hostRoot$l/.l2s.libcrypto.so.30001.0001")
        link("$l/libcrypto.so.3.dpkg-tmp", "$hostRoot$l/.l2s.libcrypto.so.30001")
        // 早就没人用的
        file("$l/engines-3/.l2s.loader_attic.so0001.0001", "attic")
        link("$l/engines-3/.l2s.loader_attic.so0001", "$hostRoot$l/engines-3/.l2s.loader_attic.so0001.0001")
        // 原文件不在的 .dpkg-tmp 不能删（可能是唯一的一份）
        file("/usr/lib/only.so.dpkg-tmp", "only")
        // 合并 /usr：列表里写 /bin/ls，实际在 /usr/bin/ls
        link("/bin", "usr/bin")
        link("/usr/bin/.l2s.ls0001", ".l2s.ls0001.0001")
        link("/usr/bin/ls", "/usr/bin/.l2s.ls0001")
        // 用户自己的文件，相对路径写法
        link("/root/repo/obj", ".l2s.obj0001")
        // 完好的假硬链接（新版 PRoot 写环境里的路径）不能当成坏的
        file("/x/.l2s.a0001.0002", "a")
        link("/x/.l2s.a0001", "/x/.l2s.a0001.0002")
        link("/x/a", "/x/.l2s.a0001")
        link("/x/b", "$hostRoot/x/.l2s.a0001")
        link("/x/a.dpkg-tmp", "/x/.l2s.a0001")
    }

    @Test
    fun healthyRootfsIsOk() {
        file("/var/lib/dpkg/status", "Package: a\nStatus: install ok installed\n")
        file("/x/.l2s.a0001.0002", "a")
        link("/x/.l2s.a0001", "/x/.l2s.a0001.0002")
        link("/x/a", "/x/.l2s.a0001")
        link("/etc/alternatives/awk", "/usr/bin/mawk") // 普通的断链不管
        // 补丁 0015 的布局：内容文件 .data，链接数在 .nlink
        file("/y/.l2s.b0001.data", "b")
        link("/y/.l2s.b0001", "$hostRoot/y/.l2s.b0001.data")
        link("/y/.l2s.b0001.nlink", "2")
        link("/y/b", "$hostRoot/y/.l2s.b0001")
        link("/z/c", "$hostRoot/y/.l2s.b0001")
        val r = doctor().scan()
        assertTrue(r.toString(), r.ok)
    }

    @Test
    fun newLayoutOrphansIncludeCount() {
        file("/var/lib/dpkg/status", "Package: a\nStatus: install ok installed\n")
        file("/y/.l2s.b0001.data", "bb")
        link("/y/.l2s.b0001", "$hostRoot/y/.l2s.b0001.data")
        link("/y/.l2s.b0001.nlink", "1")
        // PRoot 改计数时被杀留下的临时链接
        link("/y/.l2s.c0001.nlink.tmp123", "2")
        val r = doctor().scan()
        assertEquals(
            listOf("/y/.l2s.b0001", "/y/.l2s.b0001.data", "/y/.l2s.b0001.nlink", "/y/.l2s.c0001.nlink.tmp123"),
            r.orphans,
        )
        assertEquals(2L, r.orphanBytes)
    }

    @Test
    fun findsDamage() {
        damage()
        val r = doctor().scan()
        assertEquals(listOf(EnvDoctor.DbFile("/var/lib/dpkg/status", "/var/lib/dpkg/status-new")), r.dbFiles)
        assertEquals(
            listOf(
                "/root/repo/obj",
                "/usr/bin/.l2s.ls0001",
                "/usr/bin/ls",
                "/usr/lib/aarch64-linux-gnu/ossl-modules/.l2s.legacy.so0001",
                "/usr/lib/aarch64-linux-gnu/ossl-modules/legacy.so",
                "/usr/lib/aarch64-linux-gnu/ossl-modules/legacy.so.dpkg-tmp",
                "/var/lib/dpkg/.l2s.status0001",
                "/var/lib/dpkg/status-old",
            ),
            r.brokenLinks,
        )
        assertEquals(
            listOf("/usr/lib/aarch64-linux-gnu/engines-3/afalg.so.dpkg-tmp", "/usr/lib/aarch64-linux-gnu/libcrypto.so.3.dpkg-tmp", "/x/a.dpkg-tmp"),
            r.leftoverTmp,
        )
        assertEquals(
            listOf(
                "/usr/lib/aarch64-linux-gnu/.l2s.libcrypto.so.30001",
                "/usr/lib/aarch64-linux-gnu/.l2s.libcrypto.so.30001.0001",
                "/usr/lib/aarch64-linux-gnu/engines-3/.l2s.loader_attic.so0001",
                "/usr/lib/aarch64-linux-gnu/engines-3/.l2s.loader_attic.so0001.0001",
            ),
            r.orphans,
        )
        assertEquals(8L, r.orphanBytes)
        assertEquals(listOf("libssl3t64:arm64", "tzdata"), r.unconfigured)
        assertEquals(
            mapOf(
                "coreutils" to listOf("/usr/bin/ls"),
                "foo" to emptyList(),
                "libssl3t64:arm64" to listOf("/usr/lib/aarch64-linux-gnu/ossl-modules/legacy.so"),
            ),
            r.damaged,
        )
    }

    @Test
    fun repairsSelected() {
        damage()
        val d = doctor()
        val r = d.scan()
        val out = d.repair(r, EnvDoctor.Fix.values().toSet(), "t1")
        assertEquals(status, read("/var/lib/dpkg/status"))
        assertFalse(Files.isSymbolicLink(root.resolve("var/lib/dpkg/status")))
        assertFalse(exists("/var/lib/dpkg/status-new"))
        r.brokenLinks.forEach { assertFalse(it, exists(it)) }
        assertFalse(exists("/usr/lib/aarch64-linux-gnu/engines-3/afalg.so.dpkg-tmp"))
        assertEquals("new", read("/usr/lib/aarch64-linux-gnu/engines-3/afalg.so"))
        assertTrue(exists("/usr/lib/only.so.dpkg-tmp"))
        r.orphans.forEach { assertFalse(it, exists(it)) }
        assertEquals("new", read("/usr/lib/aarch64-linux-gnu/libcrypto.so.3"))
        // 完好的假硬链接和它的内容不动；它的 .dpkg-tmp 是残留，只删这个名字
        assertEquals("a", read("/x/.l2s.a0001.0002"))
        assertTrue(exists("/x/a"))
        assertTrue(exists("/x/b"))
        assertFalse(exists("/x/a.dpkg-tmp"))
        // 备份
        assertTrue(out.done.contains(EnvDoctor.Done.RestoredDb("status-new", "/var/lib/dpkg/status")))
        assertTrue(out.done.any { it is EnvDoctor.Done.RemovedLinks && it.count > 0 })
        assertTrue(out.done.any { it is EnvDoctor.Done.RemovedTmp })
        assertTrue(out.done.any { it is EnvDoctor.Done.RemovedOrphans })
        assertEquals("/var/backups/antty-repair/t1", out.backup)
        assertEquals(status, read("/var/backups/antty-repair/t1/var/lib/dpkg/status-new"))
        assertTrue(read("/var/backups/antty-repair/t1/README").contains("rm /usr/bin/ls -> /usr/bin/.l2s.ls0001"))
        assertEquals(
            "dpkg --configure -a; apt-get update && apt-get install --reinstall coreutils foo libssl3t64:arm64; dpkg --audit && echo 'Repair complete'",
            out.command,
        )
        // 修完再查：只剩要在终端里做的
        val after = d.scan()
        assertTrue(after.dbFiles.isEmpty())
        assertTrue(after.brokenLinks.isEmpty())
        assertTrue(after.leftoverTmp.isEmpty())
        assertTrue(after.orphans.isEmpty())
        assertEquals(listOf("libssl3t64:arm64", "tzdata"), after.unconfigured)
    }

    @Test
    fun onlyDatabase() {
        damage()
        val d = doctor()
        val out = d.repair(d.scan(), setOf(EnvDoctor.Fix.DB), "t2")
        assertEquals(status, read("/var/lib/dpkg/status"))
        assertTrue(Files.isSymbolicLink(root.resolve("usr/bin/ls")))
        assertTrue(exists("/usr/lib/aarch64-linux-gnu/engines-3/afalg.so.dpkg-tmp"))
        assertNull(out.command)
    }

    @Test
    fun noUsableCopy() {
        damage()
        Files.delete(root.resolve("var/lib/dpkg/status-new"))
        val d = doctor()
        val r = d.scan()
        assertEquals(listOf(EnvDoctor.DbFile("/var/lib/dpkg/status", null)), r.dbFiles)
        d.repair(r, setOf(EnvDoctor.Fix.DB, EnvDoctor.Fix.LINKS), "t3")
        // 没有能用的副本时不删 status（删了 dpkg 会以为什么都没装）
        assertTrue(Files.isSymbolicLink(root.resolve("var/lib/dpkg/status")))
    }

    @Test
    fun restoresFromOldWhenNewMissing() {
        file("/var/lib/dpkg/.l2s.status0001.0001", "Package: a\nStatus: install ok installed\n")
        link("/var/lib/dpkg/.l2s.status0001", "/var/lib/dpkg/.l2s.status0001.0001")
        link("/var/lib/dpkg/status-old", "/var/lib/dpkg/.l2s.status0001")
        // status 被删掉了，只剩 status-old（完好的假硬链接）
        val d = doctor()
        val r = d.scan()
        assertEquals(listOf(EnvDoctor.DbFile("/var/lib/dpkg/status", "/var/lib/dpkg/status-old")), r.dbFiles)
        val out = d.repair(r, setOf(EnvDoctor.Fix.DB, EnvDoctor.Fix.CONFIGURE), "t4")
        assertEquals("Package: a\nStatus: install ok installed\n", read("/var/lib/dpkg/status"))
        assertTrue(exists("/var/lib/dpkg/status-old"))
        assertEquals("dpkg --configure -a; dpkg --audit && echo 'Repair complete'", out.command)
    }

    @Test
    fun mergedUsr() {
        assertEquals("/usr/lib/x", EnvDoctor.mergedUsr("/lib/x"))
        assertEquals("/usr/bin/ls", EnvDoctor.mergedUsr("/bin/ls"))
        assertEquals("/usr/bin/ls", EnvDoctor.mergedUsr("/usr/bin/ls"))
        assertEquals("/library", EnvDoctor.mergedUsr("/library"))
    }
}
