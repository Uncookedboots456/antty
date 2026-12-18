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

    /** 测试里文件都是刚建的；默认把时钟拨到一天后，免得「刚改过」的规则把它们都跳过。 */
    private fun later(ms: Long) = { System.currentTimeMillis() + ms }
    private fun doctor(clock: () -> Long = later(24 * 3_600_000L)) = EnvDoctor(root, listOf(hostRoot, root.toString()), clock = clock)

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
    fun copiedInternalNamesAreLinksNotOrphans() {
        // bun 按缓存目录的内容逐个建硬链接：getdents 能看到 .l2s.tsc0001 和 .data，它们也被「硬链接」进 node_modules
        file("/var/lib/dpkg/status", "Package: a\nStatus: install ok installed\n")
        val cache = "/root/.bun/install/cache/ts@1/bin"
        file("$cache/.l2s.tsc0001.data", "t")
        link("$cache/.l2s.tsc0001", "$hostRoot$cache/.l2s.tsc0001.data")
        link("$cache/.l2s.tsc0001.nlink", "4")
        link("$cache/tsc", "$hostRoot$cache/.l2s.tsc0001")
        val nm = "/tmp/bp/node_modules/ts/bin"
        link("$nm/tsc", "$hostRoot$cache/.l2s.tsc0001")
        link("$nm/.l2s.tsc0001", "$hostRoot$cache/.l2s.tsc0001")
        link("$nm/.l2s.tsc0001.data", "$hostRoot$cache/.l2s.tsc0001")
        val r = doctor().scan()
        assertTrue(r.toString(), r.ok)
        // 缓存那边的组断了，复制出来的名字也算断链（不是孤儿）
        Files.delete(root.resolve("$cache/.l2s.tsc0001.data".removePrefix("/")))
        val broken = doctor().scan()
        assertEquals(emptyList<String>(), broken.orphans.filter { it.startsWith(nm) })
        assertTrue(broken.brokenLinks.toString(), "$nm/.l2s.tsc0001" in broken.brokenLinks && "$nm/tsc" in broken.brokenLinks)
    }

    @Test
    fun copiedNameOfTmpFileIsNotTakenForPRootTemp() {
        // 名为 x.tmp 的文件的中间链接是 .l2s.x.tmp0001，被 bun 复制出来的同名项指向缓存里的中间链接
        file("/var/lib/dpkg/status", "Package: a\nStatus: install ok installed\n")
        file("/c/.l2s.x.tmp0001.data", "t")
        link("/c/.l2s.x.tmp0001", "$hostRoot/c/.l2s.x.tmp0001.data")
        link("/c/.l2s.x.tmp0001.nlink", "3")
        link("/c/x.tmp", "$hostRoot/c/.l2s.x.tmp0001")
        link("/n/x.tmp", "$hostRoot/c/.l2s.x.tmp0001")
        link("/n/.l2s.x.tmp0001", "$hostRoot/c/.l2s.x.tmp0001")
        val r = doctor().scan()
        assertTrue(r.toString(), r.ok)
    }

    @Test
    fun copiedNamesInMovedCacheAreRelinkedNotDeleted() {
        file("/var/lib/dpkg/status", "Package: a\nStatus: install ok installed\n")
        file("/c2/.l2s.t0001.data", "t")
        link("/c2/.l2s.t0001", "$hostRoot/c/.l2s.t0001.data")
        link("/c2/.l2s.t0001.nlink", "3")
        link("/c2/t", "$hostRoot/c/.l2s.t0001")
        link("/n/t", "$hostRoot/c/.l2s.t0001")
        link("/n/.l2s.t0001", "$hostRoot/c/.l2s.t0001")
        val r = doctor().scan()
        assertEquals(emptyList<String>(), r.brokenLinks)
        assertTrue(r.relinkable.toString(), "/n/.l2s.t0001" in r.relinkable && "/n/t" in r.relinkable)
    }

    @Test
    fun storeLayoutIsHealthyAndLeftoversAreOrphans() {
        // 补丁 0016：新建的组放在存放处 /.l2s、/root/.l2s，名字叫 .l2s.i<inode>
        file("/var/lib/dpkg/status", "Package: a\nStatus: install ok installed\n")
        file("/.l2s/.l2s.i42.data", "s")
        link("/.l2s/.l2s.i42", "$hostRoot/.l2s/.l2s.i42.data")
        link("/.l2s/.l2s.i42.nlink", "2")
        link("/tmp/a", "$hostRoot/.l2s/.l2s.i42")
        link("/opt/b", "$hostRoot/.l2s/.l2s.i42")
        file("/root/.l2s/.l2s.i7.data", "r")
        link("/root/.l2s/.l2s.i7", "$hostRoot/root/.l2s/.l2s.i7.data")
        link("/root/.l2s/.l2s.i7.nlink", "2")
        link("/root/x", "$hostRoot/root/.l2s/.l2s.i7")
        link("/root/y/z", "$hostRoot/root/.l2s/.l2s.i7")
        assertTrue(doctor().scan().toString(), doctor().scan().ok)
        // 名字都没了（比如被 PRoot 外的东西删掉）：存放处里那一组是孤儿
        Files.delete(root.resolve("root/x"))
        Files.delete(root.resolve("root/y/z"))
        val r = doctor().scan()
        assertEquals(listOf("/root/.l2s/.l2s.i7", "/root/.l2s/.l2s.i7.data", "/root/.l2s/.l2s.i7.nlink"), r.orphans)
        assertTrue(r.brokenLinks.isEmpty())
    }

    @Test
    fun storeTempFilesAreInFlightThenOrphans() {
        file("/var/lib/dpkg/status", "Package: a\nStatus: install ok installed\n")
        file("/.l2s/.l2s.i42.data", "s")
        link("/.l2s/.l2s.i42", "$hostRoot/.l2s/.l2s.i42.data")
        link("/.l2s/.l2s.i42.nlink", "2")
        link("/tmp/a", "$hostRoot/.l2s/.l2s.i42")
        link("/tmp/b", "$hostRoot/.l2s/.l2s.i42")
        link("/.l2s/.l2s.i42.tmp77", "$hostRoot/.l2s/.l2s.i42")
        link("/.l2s/.l2s.i9-2.nlink.tmp77", "3")
        // 刚建的：PRoot 可能正在用，不报
        assertTrue(doctor(later(5 * 60_000L)).scan().toString(), doctor(later(5 * 60_000L)).scan().ok)
        // 留了很久：被杀留下的
        assertEquals(listOf("/.l2s/.l2s.i42.tmp77", "/.l2s/.l2s.i9-2.nlink.tmp77"), doctor().scan().orphans)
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
            "(f=; dpkg --configure -a || f=\"\$f configure\"; apt-get update || f=\"\$f update\"; " +
                "for p in coreutils foo libssl3t64:arm64; do apt-get install --reinstall -y \"\$p\" || f=\"\$f \$p\"; done; " +
                AUDIT_AND_REPORT + ")",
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
        assertEquals("(f=; dpkg --configure -a || f=\"\$f configure\"; $AUDIT_AND_REPORT)", out.command)
    }

    @Test
    fun mergedUsr() {
        assertEquals("/usr/lib/x", EnvDoctor.mergedUsr("/lib/x"))
        assertEquals("/usr/bin/ls", EnvDoctor.mergedUsr("/bin/ls"))
        assertEquals("/usr/bin/ls", EnvDoctor.mergedUsr("/usr/bin/ls"))
        assertEquals("/library", EnvDoctor.mergedUsr("/library"))
    }

    // ---------- 对抗验证：误报 / 不安全修复 ----------

    private val AUDIT_AND_REPORT = "a=\$(dpkg --audit 2>&1); if [ -n \"\$a\" ]; then f=\"\$f audit\"; echo \"\$a\"; fi; " +
        "if [ -z \"\$f\" ]; then echo 'Repair complete'; else echo \"Repair incomplete, failed:\$f\"; fi"

    private val okStatus = "Package: a\nStatus: install ok installed\n"

    /** 在 [dir] 里造一组完好的新版假硬链接，内容文件本身是符号链接（`ln lnk lnk2` 对符号链接做硬链接）。 */
    private fun symlinkGroupNew(dir: String) {
        link("$dir/.l2s.lnk0001.data", "/usr/share/foo")
        link("$dir/.l2s.lnk0001", "$hostRoot$dir/.l2s.lnk0001.data")
        link("$dir/.l2s.lnk0001.nlink", "2")
        link("$dir/lnk", "$hostRoot$dir/.l2s.lnk0001")
        link("$dir/lnk2", "$hostRoot$dir/.l2s.lnk0001")
    }

    @Test
    fun f1_hardLinkOfPlainSymlinkNewLayoutIsNotBroken() {
        file("/var/lib/dpkg/status", okStatus)
        symlinkGroupNew("/root/p")
        val r = doctor().scan()
        assertTrue(r.toString(), r.brokenLinks.isEmpty())
        assertTrue(r.toString(), r.ok)
    }

    @Test
    fun f1_hardLinkOfPlainSymlinkOldLayoutIsNotBroken() {
        file("/var/lib/dpkg/status", okStatus)
        link("/root/p/.l2s.lnk0001.0002", "../x")
        link("/root/p/.l2s.lnk0001", "$hostRoot/root/p/.l2s.lnk0001.0002")
        link("/root/p/lnk", "$hostRoot/root/p/.l2s.lnk0001")
        link("/root/p/lnk2", "$hostRoot/root/p/.l2s.lnk0001")
        val r = doctor().scan()
        assertTrue(r.toString(), r.brokenLinks.isEmpty())
    }

    @Test
    fun f1_repairKeepsHealthySymlinkGroup() {
        file("/var/lib/dpkg/status", okStatus)
        symlinkGroupNew("/root/p")
        val d = doctor()
        d.repair(d.scan(), EnvDoctor.Fix.values().toSet(), "f1")
        assertTrue(exists("/root/p/lnk2"))
        assertTrue(exists("/root/p/.l2s.lnk0001.data"))
        assertTrue(exists("/root/p/.l2s.lnk0001"))
    }

    /** 整个根下找一个内容等于 [text] 的普通文件（含备份目录）。 */
    private fun contentSurvives(text: String): Boolean =
        Files.walk(root).use { s -> s.anyMatch { Files.isRegularFile(it, NOFOLLOW_LINKS) && String(Files.readAllBytes(it)) == text } }

    @Test
    fun f2_repairDoesNotDestroyRecoverableContentAfterDirectoryMove() {
        file("/var/lib/dpkg/status", okStatus)
        // mv /root/a /root/b 之后：链接里写的还是 /root/a，内容文件跟着搬到了 /root/b
        file("/root/b/.l2s.x0001.data", "precious")
        link("/root/b/.l2s.x0001", "$hostRoot/root/a/.l2s.x0001.data")
        link("/root/b/.l2s.x0001.nlink", "1")
        link("/root/b/x", "$hostRoot/root/a/.l2s.x0001")
        val d = doctor()
        d.repair(d.scan(), EnvDoctor.Fix.values().toSet(), "f2")
        assertTrue("content still recoverable", contentSurvives("precious"))
    }

    @Test
    fun f2_movedDirectoryContentIsNotCalledOrphan() {
        file("/var/lib/dpkg/status", okStatus)
        file("/root/b/.l2s.x0001.data", "precious")
        link("/root/b/.l2s.x0001", "$hostRoot/root/a/.l2s.x0001.data")
        link("/root/b/.l2s.x0001.nlink", "1")
        link("/root/b/x", "$hostRoot/root/a/.l2s.x0001")
        val r = doctor().scan()
        assertTrue(r.toString(), r.orphans.isEmpty())
    }

    /** 一组完好的假硬链接，外加 PRoot 更新链接数和建新符号链接时的两个临时文件。 */
    private fun groupWithTemps() {
        file("/var/lib/dpkg/status", okStatus)
        file("/y/.l2s.b0001.data", "b")
        link("/y/.l2s.b0001", "$hostRoot/y/.l2s.b0001.data")
        link("/y/.l2s.b0001.nlink", "2")
        link("/y/b", "$hostRoot/y/.l2s.b0001")
        link("/z/c", "$hostRoot/y/.l2s.b0001")
        link("/y/.l2s.b0001.nlink.tmp1234", "3")
        link("/y/.l2s.b0001.tmp1234", "$hostRoot/y/.l2s.b0001")
    }

    @Test
    fun f3_inFlightProotTempFilesAreNotOrphans() {
        groupWithTemps()
        // 5 分钟后：比 60 秒老、比 10 分钟年轻，临时文件还当作 PRoot 在用
        val r = doctor(later(5 * 60_000L)).scan()
        assertTrue(r.toString(), r.orphans.isEmpty())
        assertTrue(r.toString(), r.ok)
    }

    @Test
    fun f3_staleTempFilesAreOrphansAfterTenMinutes() {
        groupWithTemps()
        val r = doctor(later(20 * 60_000L)).scan()
        assertEquals(listOf("/y/.l2s.b0001.nlink.tmp1234", "/y/.l2s.b0001.tmp1234"), r.orphans)
    }

    @Test
    fun recentlyTouchedL2sFilesAndFakeLinksAreSkipped() {
        file("/var/lib/dpkg/status", okStatus)
        // 断掉的假硬链接、没人用的 .l2s 文件，都是刚改的：PRoot 可能正在更新，先不报
        link("/q/.l2s.a0001", "$hostRoot/q/.l2s.a0001.0002")
        link("/q/a", "$hostRoot/q/.l2s.a0001")
        file("/q/.l2s.lone0001.0001", "x")
        val young = doctor(later(30_000L)).scan()
        assertTrue(young.toString(), young.brokenLinks.isEmpty() && young.orphans.isEmpty())
        // 过了 60 秒再看就报了
        val old = doctor(later(120_000L)).scan()
        assertEquals(listOf("/q/.l2s.a0001", "/q/a"), old.brokenLinks)
        assertEquals(listOf("/q/.l2s.lone0001.0001"), old.orphans)
    }

    @Test
    fun f5_doctorDoesNotFailWhileDpkgIsBusy() {
        val env = EnvDirs("debian", tmp.newFolder("env")).also { it.rootfs.mkdirs() }
        val manifest = EnvManifest(
            "debian", "Debian", EnvManifest.Source("bundled", "debian-13.8-1"),
            os = EnvManifest.Os("debian", versionId = "13", prettyName = "Debian"), packageManager = "apt",
        )
        val base = Compat.parse(java.io.File("src/main/assets/compat.json").readText())
        val busyReport = EnvDoctor.Report(
            emptyList(), emptyList(), emptyList(), emptyList(), 0, listOf("foo"), mapOf("foo" to emptyList()), busy = true,
        )
        val facts = Doctor.Facts(34, true, { true }, { busyReport })
        val results = Doctor(env, manifest, Compat.forEnv(base, manifest), facts).run().associateBy { it.id }
        val st = results.getValue("link2symlink-damage").status
        assertTrue("status=$st while dpkg is running", st != Doctor.FAIL)
    }

    @Test
    fun f6_staleReportDoesNotOverwriteHealthyStatus() {
        // 检查时 status 不见了，status-new 是完整的
        file("/var/lib/dpkg/status-new", okStatus)
        val d = doctor()
        val stale = d.scan()
        assertEquals(listOf(EnvDoctor.DbFile("/var/lib/dpkg/status", "/var/lib/dpkg/status-new")), stale.dbFiles)
        // 之后 status 已经好了（dpkg 跑完了或人手修过），还装了新包
        val newer = "Package: a\nStatus: install ok installed\n\nPackage: b\nStatus: install ok installed\n"
        file("/var/lib/dpkg/status", newer)
        d.repair(stale, setOf(EnvDoctor.Fix.DB), "f6")
        assertEquals(newer, read("/var/lib/dpkg/status"))
    }

    @Test
    fun f7_interruptedDpkgJournalIsDetected() {
        file("/var/lib/dpkg/status", okStatus)
        // apt 装到一半被杀：status 还是旧的，journal 里记着 half-configured
        file("/var/lib/dpkg/updates/0000", "Package: a\nStatus: install ok half-configured\n\n")
        val d = doctor()
        val r = d.scan()
        assertTrue(r.journalPending)
        assertTrue(r.damagedEnv)
        assertFalse(r.ok)
        // 配置修复会带上 dpkg --configure -a
        val out = d.repair(r, setOf(EnvDoctor.Fix.CONFIGURE), "f7")
        assertTrue(out.command.orEmpty(), "dpkg --configure -a" in out.command.orEmpty())
    }

    @Test
    fun journalIgnoredWhenEmptyOrNonNumericOrBusy() {
        file("/var/lib/dpkg/status", okStatus)
        file("/var/lib/dpkg/updates/0000", "")
        file("/var/lib/dpkg/updates/tmp.i", "x")
        assertFalse(doctor().scan().journalPending)
        file("/var/lib/dpkg/updates/0001", "Package: a\n")
        assertTrue(doctor().scan().journalPending)
        // dpkg 在跑（锁被占着）：日志是它自己的，不报
        val lock = root.resolve("var/lib/dpkg/lock")
        java.nio.channels.FileChannel.open(lock, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE).use { ch ->
            ch.lock().use {
                val r = doctor().scan()
                assertTrue(r.busy)
                assertFalse(r.journalPending)
            }
        }
    }

    @Test
    fun f9_repairCompleteIsNotPrintedWhenAuditFindsProblems() {
        file("/var/lib/dpkg/status", "Package: foo\nStatus: install reinstreq half-installed\nArchitecture: all\n")
        val d = doctor()
        val out = d.repair(d.scan(), setOf(EnvDoctor.Fix.CONFIGURE, EnvDoctor.Fix.REINSTALL), "f9")
        val bin = tmp.newFolder("bin")
        // 照真的 dpkg 1.22 的行为：--audit 列出「in a mess」的包，退出码仍是 0；离线时 apt-get 失败
        fun stub(name: String, body: String) = java.io.File(bin, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        stub("dpkg", "case \"\$1\" in --audit) echo 'The following packages are in a mess due to serious problems'; echo ' foo'; exit 0;; *) exit 1;; esac")
        stub("apt-get", "echo 'E: Failed to fetch'; exit 100")
        val pb = ProcessBuilder("/bin/sh", "-c", out.command!!).redirectErrorStream(true)
        pb.environment()["PATH"] = bin.path
        val p = pb.start()
        val text = p.inputStream.readBytes().toString(Charsets.UTF_8)
        p.waitFor()
        assertFalse(text, "Repair complete" in text)
    }

    /** 在子进程里按 [bin] 里的桩命令跑 [command]，返回输出。 */
    private fun runCommand(command: String, bin: java.io.File): String {
        val pb = ProcessBuilder("/bin/sh", "-c", command).redirectErrorStream(true)
        pb.environment()["PATH"] = bin.path
        val p = pb.start()
        val text = p.inputStream.readBytes().toString(Charsets.UTF_8)
        p.waitFor()
        return text
    }

    private fun stub(bin: java.io.File, name: String, body: String) =
        java.io.File(bin, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }

    @Test
    fun f11_reinstallSkipsPackagesTheUserWantedRemoved() {
        file(
            "/var/lib/dpkg/status",
            "Package: foo\nStatus: deinstall reinstreq half-installed\nArchitecture: all\n\n" +
                "Package: bar\nStatus: install reinstreq half-installed\nArchitecture: all\n\n" +
                "Package: baz\nStatus: purge reinstreq half-installed\nArchitecture: all\n",
        )
        val d = doctor()
        val r = d.scan()
        assertEquals(setOf("baz", "foo"), r.removeWanted)
        val cmd = d.repair(r, setOf(EnvDoctor.Fix.REINSTALL), "f11").command.orEmpty()
        // 重装只有 bar；foo、baz 走 dpkg --remove --force-remove-reinstreq
        assertTrue(cmd, "for p in bar; do apt-get install --reinstall -y" in cmd)
        assertTrue(cmd, "for p in baz foo; do dpkg --remove --force-remove-reinstreq" in cmd)
        assertFalse(cmd, Regex("install --reinstall[^;]*\\b(foo|baz)\\b").containsMatchIn(cmd))
    }

    @Test
    fun repairCommandReportsEachFailedStep() {
        file(
            "/var/lib/dpkg/status",
            "Package: foo\nStatus: install reinstreq half-installed\nArchitecture: all\n\n" +
                "Package: bar\nStatus: install reinstreq half-installed\nArchitecture: all\n\n" +
                "Package: old\nStatus: deinstall reinstreq half-installed\nArchitecture: all\n",
        )
        val d = doctor()
        val out = d.repair(d.scan(), setOf(EnvDoctor.Fix.CONFIGURE, EnvDoctor.Fix.REINSTALL), "f8")
        val bin = tmp.newFolder("bin")
        val log = tmp.newFile("calls")
        stub(bin, "dpkg", "echo \"dpkg \$*\" >> ${log.path}; exit 0")
        // 只有 foo 装不上：别的包照常装
        stub(bin, "apt-get", "echo \"apt-get \$*\" >> ${log.path}; case \"\$*\" in *foo*) exit 100;; esac; exit 0")
        val text = runCommand(out.command!!, bin)
        assertFalse(text, "Repair complete" in text)
        assertTrue(text, "Repair incomplete, failed: foo" in text)
        val calls = log.readText()
        assertTrue(calls, "apt-get install --reinstall -y bar" in calls)
        assertTrue(calls, "dpkg --remove --force-remove-reinstreq old" in calls)
    }

    @Test
    fun repairCommandPrintsCompleteWhenEverythingSucceeds() {
        file("/var/lib/dpkg/status", "Package: foo\nStatus: install reinstreq half-installed\nArchitecture: all\n")
        val d = doctor()
        val out = d.repair(d.scan(), setOf(EnvDoctor.Fix.CONFIGURE, EnvDoctor.Fix.REINSTALL), "f8b")
        val bin = tmp.newFolder("bin")
        stub(bin, "dpkg", "exit 0")
        stub(bin, "apt-get", "exit 0")
        assertTrue(runCommand(out.command!!, bin).contains("Repair complete"))
    }

    @Test
    fun doctorWarnsWhenBusyButStillFailsWhenDamagedAndIdle() {
        val env = EnvDirs("debian", tmp.newFolder("env")).also { it.rootfs.mkdirs() }
        val manifest = EnvManifest(
            "debian", "Debian", EnvManifest.Source("bundled", "debian-13.8-1"),
            os = EnvManifest.Os("debian", versionId = "13", prettyName = "Debian"), packageManager = "apt",
        )
        val base = Compat.parse(java.io.File("src/main/assets/compat.json").readText())
        fun status(busy: Boolean): Doctor.Result {
            val rep = EnvDoctor.Report(emptyList(), emptyList(), emptyList(), emptyList(), 0, listOf("foo"), emptyMap(), busy = busy)
            val facts = Doctor.Facts(34, true, { true }, { rep })
            return Doctor(env, manifest, Compat.forEnv(base, manifest), facts).run().first { it.id == "link2symlink-damage" }
        }
        val busy = status(true)
        assertEquals(Doctor.WARN, busy.status)
        assertTrue(busy.detail, "running" in busy.detail && "again" in busy.detail)
        assertEquals(Doctor.FAIL, status(false).status)
    }

    @Test
    fun busyIsDetectedWhenLockHeldBeforeAndDuringScan() {
        file("/var/lib/dpkg/status", okStatus)
        val lock = root.resolve("var/lib/dpkg/lock-frontend")
        java.nio.channels.FileChannel.open(lock, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE).use { ch ->
            ch.lock().use { assertTrue(doctor().scan().busy) }
        }
        assertFalse(doctor().scan().busy)
    }

    // ---------- 目录搬家：改指，不删 ----------

    /** mv /root/a /root/b 之后：链接里写的还是 /root/a，内容文件跟着搬到了 /root/b（新版布局）。 */
    private fun movedDir() {
        file("/var/lib/dpkg/status", okStatus)
        file("/root/b/.l2s.x0001.data", "precious")
        link("/root/b/.l2s.x0001", "$hostRoot/root/a/.l2s.x0001.data")
        link("/root/b/.l2s.x0001.nlink", "2")
        link("/root/b/x", "$hostRoot/root/a/.l2s.x0001")
        link("/root/b/y", "$hostRoot/root/a/.l2s.x0001")
    }

    @Test
    fun movedDirectoryLinksAreRelinkableNotBrokenOrOrphans() {
        movedDir()
        val r = doctor().scan()
        assertEquals(listOf("/root/b/x", "/root/b/y"), r.relinkable)
        assertTrue(r.toString(), r.brokenLinks.isEmpty() && r.orphans.isEmpty() && r.damaged.isEmpty())
        assertTrue(r.damagedEnv)
        assertFalse(r.ok)
    }

    @Test
    fun repairRepointsMovedDirectoryLinks() {
        movedDir()
        val d = doctor()
        val out = d.repair(d.scan(), setOf(EnvDoctor.Fix.LINKS), "mv")
        assertTrue(out.done.toString(), out.done.contains(EnvDoctor.Done.Repointed(2)))
        // 链接写宿主绝对路径，和 PRoot 的格式一致（用 hostRoots 的第一个）
        assertEquals("$hostRoot/root/b/.l2s.x0001", Files.readSymbolicLink(root.resolve("root/b/x")).toString())
        assertEquals("$hostRoot/root/b/.l2s.x0001", Files.readSymbolicLink(root.resolve("root/b/y")).toString())
        assertEquals("$hostRoot/root/b/.l2s.x0001.data", Files.readSymbolicLink(root.resolve("root/b/.l2s.x0001")).toString())
        assertEquals("precious", read("/root/b/.l2s.x0001.data"))
        assertTrue(read("/var/backups/antty-repair/mv/README").contains("repoint /root/b/x -> /root/b/.l2s.x0001"))
        // 没有临时链接留下
        assertFalse(exists("/root/b/x.antty-relink"))
        val after = d.scan()
        assertTrue(after.toString(), after.ok)
    }

    @Test
    fun movedDirectoryNeedsMidLinkToExist() {
        // 同目录里没有对应的中间链接：不是搬家，按断链处理
        file("/var/lib/dpkg/status", okStatus)
        link("/root/b/x", "$hostRoot/root/a/.l2s.x0001")
        val r = doctor().scan()
        assertTrue(r.relinkable.isEmpty())
        assertEquals(listOf("/root/b/x"), r.brokenLinks)
    }

    @Test
    fun movedDirectoryLinkIsNotBlamedOnPackage() {
        file("/var/lib/dpkg/status", okStatus)
        file("/var/lib/dpkg/info/a.list", "/root/b/x\n")
        movedDir()
        val r = doctor().scan()
        assertTrue(r.toString(), r.damaged.isEmpty())
    }

    // ---------- 目录搬家：别的名字留在没搬的目录里 ----------

    @Test
    fun movedGroupWithNameOutsideMovedDirIsRelinkedAcrossDirectories() {
        file("/var/lib/dpkg/status", okStatus)
        // /root/a 搬成 /root/a2，只剩 /root/b/l2 这一个名字指着旧位置
        file("/root/a2/.l2s.x0001.data", "precious")
        link("/root/a2/.l2s.x0001", "$hostRoot/root/a/.l2s.x0001.data")
        link("/root/a2/.l2s.x0001.nlink", "1")
        link("/root/b/l2", "$hostRoot/root/a/.l2s.x0001")
        val d = doctor()
        val r = d.scan()
        assertEquals(listOf("/root/b/l2"), r.relinkable)
        assertTrue(r.toString(), r.brokenLinks.isEmpty() && r.orphans.isEmpty())
        d.repair(r, EnvDoctor.Fix.values().toSet(), "x")
        assertEquals("$hostRoot/root/a2/.l2s.x0001", Files.readSymbolicLink(root.resolve("root/b/l2")).toString())
        assertEquals("precious", read("/root/a2/.l2s.x0001.data"))
        assertTrue(d.scan().toString(), d.scan().ok)
    }

    @Test
    fun ambiguousCandidatesAreNotGuessedAndTheirContentIsNotOrphaned() {
        file("/var/lib/dpkg/status", okStatus)
        for (dir in listOf("a2", "a3")) {
            file("/root/$dir/.l2s.x0001.data", "data-$dir")
            link("/root/$dir/.l2s.x0001", "$hostRoot/root/a/.l2s.x0001.data")
        }
        link("/root/b/l2", "$hostRoot/root/a/.l2s.x0001")
        val d = doctor()
        val r = d.scan()
        assertTrue(r.relinkable.isEmpty())
        assertEquals(listOf("/root/b/l2"), r.brokenLinks)
        assertTrue(r.toString(), r.orphans.isEmpty())
        d.repair(r, EnvDoctor.Fix.values().toSet(), "x")
        assertTrue(contentSurvives("data-a2") && contentSurvives("data-a3"))
    }

    @Test
    fun siblingIntermediateOwnedByHealthyLinkIsNotUsedForRelocation() {
        file("/var/lib/dpkg/status", okStatus)
        // b/bar 原来指向 a/.l2s.foo0001（a 已被删）；b 里有自己的、好好的 foo 组，名字碰巧一样
        file("/root/b/.l2s.foo0001.data", "other")
        link("/root/b/.l2s.foo0001", "$hostRoot/root/b/.l2s.foo0001.data")
        link("/root/b/foo", "$hostRoot/root/b/.l2s.foo0001")
        link("/root/b/bar", "$hostRoot/root/a/.l2s.foo0001")
        val r = doctor().scan()
        assertTrue(r.relinkable.isEmpty())
        assertEquals(listOf("/root/b/bar"), r.brokenLinks)
    }

    @Test
    fun repointWorksInReadOnlyDirectory() {
        movedDir()
        val dir = root.resolve("root/b")
        val mode = Files.getPosixFilePermissions(dir)
        Files.setPosixFilePermissions(dir, setOf(java.nio.file.attribute.PosixFilePermission.OWNER_READ, java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE))
        try {
            val d = doctor()
            d.repair(d.scan(), setOf(EnvDoctor.Fix.LINKS), "ro")
        } finally {
            Files.setPosixFilePermissions(dir, mode)
        }
        assertEquals("$hostRoot/root/b/.l2s.x0001", Files.readSymbolicLink(root.resolve("root/b/x")).toString())
    }

    /** 不是 dpkg 的环境（Alpine、Arch…）：只查断链和残留，不碰 dpkg 数据库、包状态、*.dpkg-tmp。 */
    @Test fun nonDpkgEnvironmentsOnlyGetGenericChecks() {
        damage()
        val r = EnvDoctor(root, listOf(hostRoot, root.toString()), clock = later(24 * 3_600_000L), dpkg = false).scan()
        assertTrue(r.dbFiles.isEmpty())
        assertTrue(r.unconfigured.isEmpty())
        assertTrue(r.damaged.isEmpty())
        assertTrue(r.leftoverTmp.isEmpty())
        assertFalse(r.busy)
        // 断掉的假硬链接照样报
        assertTrue(r.brokenLinks.toString(), "/usr/lib/aarch64-linux-gnu/ossl-modules/legacy.so" in r.brokenLinks)
    }
}
