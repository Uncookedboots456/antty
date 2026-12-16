package dev.antty.sandbox

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * 环境检查与修复：找出旧版 PRoot（补丁 0006 之前）的 link2symlink 留下的损坏，按用户勾选的项修复。
 *
 * 旧版把假硬链接（`a -> .l2s.a0001 -> .l2s.a0001.0002`）在 unlink / rename 时换成了内容文件，
 * dpkg 删 `status-old`、`*.dpkg-tmp` 时把还有别的名字指着的内容删掉了，留下断掉的链接：
 * - `/var/lib/dpkg/status` 断掉，dpkg 读不到数据库（`status-new` 通常是完整的）；
 * - 软件包里的文件断掉（内容没了），只能重装那个包；
 * - 升级到一半的包停在 unpacked / half-installed，旁边留着 `*.dpkg-tmp`。
 *
 * 新版 PRoot 不会再弄坏，这里只修之前留下的。检查只读文件，不起 proot；修复分两步：
 * 能在宿主上做的（恢复数据库、删断链、删残留）在这里做，做之前把要动的文件备份到 [BACKUP_DIR]；
 * 要在环境里跑的（`dpkg --configure -a`、联网重装）作为命令交给终端，由人看着执行。
 *
 * 只用 java.nio，可以在 JVM 上做单元测试。
 */
class EnvDoctor(
    private val root: Path,
    /** 链接里写的宿主上的根文件系统路径（旧版 PRoot 写绝对的宿主路径，比如 /data/data/<包名>/files/sandbox/rootfs）。 */
    hostRoots: List<String>,
) {
    private val hostRoots = hostRoots.map { it.trimEnd('/') }.filter { it.isNotEmpty() }.distinct()

    /** dpkg 数据库里的一个文件坏了：[path] 断掉或不见了，能从 [restoreFrom]（`-new` 或 `-old`）恢复；为 null 时没有能用的副本。 */
    data class DbFile(val path: String, val restoreFrom: String?)

    data class Report(
        val dbFiles: List<DbFile>,
        /** 断掉的假硬链接（内容已经没了），环境里的路径。不含 [dbFiles]。 */
        val brokenLinks: List<String>,
        /** 原文件还在的 `*.dpkg-tmp`：升级时的旧版本备份，没清掉。 */
        val leftoverTmp: List<String>,
        /** 没有名字指着的 `.l2s.*`（删掉 [leftoverTmp] 之后也算）：旧版 PRoot 没删干净的中间链接和内容文件。 */
        val orphans: List<String>,
        /** [orphans] 占的空间（字节）。 */
        val orphanBytes: Long,
        /** 没配置完的包（unpacked、half-configured、等待触发器等），`dpkg --configure -a` 能接着做。 */
        val unconfigured: List<String>,
        /** 要重装的包 → 它丢了内容的文件（装到一半的包文件列表为空）。 */
        val damaged: Map<String, List<String>>,
        /** 检查时 dpkg / apt 正在运行：没装完的包可能只是还在装，结果不一定准。 */
        val busy: Boolean = false,
    ) {
        /** 真的坏了（数据库、包、断链）；只有残留文件（[leftoverTmp]、[orphans]）时为 false，只是占地方。 */
        val damagedEnv: Boolean get() = dbFiles.isNotEmpty() || brokenLinks.isNotEmpty() || unconfigured.isNotEmpty() || damaged.isNotEmpty()

        val ok: Boolean get() = dbFiles.isEmpty() && brokenLinks.isEmpty() && leftoverTmp.isEmpty() && orphans.isEmpty() &&
            unconfigured.isEmpty() && damaged.isEmpty()
    }

    enum class Fix {
        /** 用 `-new` / `-old` 恢复 dpkg 数据库。 */
        DB,
        /** 删掉断掉的假硬链接。 */
        LINKS,
        /** 删掉原文件还在的 `*.dpkg-tmp` 和没人用的 `.l2s.*`。 */
        TMP,
        /** 在终端里跑 `dpkg --configure -a`。 */
        CONFIGURE,
        /** 在终端里联网重装丢了文件的包。 */
        REINSTALL,
    }

    class Outcome(
        /** 宿主上已经做完的事，一条一件；界面按种类查资源渲染。 */
        val done: List<Done>,
        /** 要在环境的终端里接着跑的命令（一行），没有时为 null。 */
        val command: String?,
        /** 备份放在环境里的哪儿；什么都没动时为 null。 */
        val backup: String?,
    )

    /** 宿主上做完的一件事（结构化，不带文字）。 */
    sealed interface Done {
        /** 用 [from]（文件名，`status-new` 或 `status-old`）恢复了 [path]。 */
        data class RestoredDb(val from: String, val path: String) : Done
        data class RemovedLinks(val count: Int) : Done
        data class RemovedTmp(val count: Int) : Done
        data class RemovedOrphans(val count: Int) : Done
    }

    /** dpkg 或 apt 正在运行（数据库的锁被占着），这时不能修。 */
    class BusyException : IOException("dpkg is running")

    // ---------- 检查 ----------

    fun scan(): Report {
        val broken = ArrayList<String>()
        val tmp = ArrayList<String>()
        val l2s = ArrayList<Path>()
        // 每个普通名字的假硬链接 → 它经过的 .l2s 文件（中间链接、内容文件）
        val chains = ArrayList<Pair<String, List<Path>>>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val guest = guestOf(dir)
                return if (guest in SKIP_DIRS) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = file.fileName.toString()
                if (isL2sName(name)) l2s.add(file)
                else if (attrs.isSymbolicLink && isFakeLink(file)) chains += guestOf(file) to chainOf(file)
                if (attrs.isSymbolicLink && isFakeLink(file) && !fakeLinkOk(file)) {
                    broken += guestOf(file)
                } else if (name.endsWith(DPKG_TMP) && name.length > DPKG_TMP.length) {
                    // 能读到内容（普通文件或完好的假硬链接），原文件也在：dpkg 没来得及删的旧版本
                    val base = file.resolveSibling(name.removeSuffix(DPKG_TMP))
                    if (readable(file) && Files.exists(base, NOFOLLOW_LINKS)) tmp += guestOf(file)
                }
                return FileVisitResult.CONTINUE
            }

            // 读不了的目录（环境里 chmod 000 过）跳过
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        broken.sort()
        tmp.sort()
        val removable = tmp.toSet() + broken
        val referenced = chains.filter { it.first !in removable }.flatMapTo(HashSet()) { it.second }
        // .l2s.名字NNNN.nlink 是新版 PRoot 记链接数的地方，跟着它的中间链接算
        val orphanPaths = l2s.filter { p ->
            val owner = p.fileName.toString().takeIf { it.endsWith(NLINK_SUFFIX) }
                ?.let { p.resolveSibling(it.removeSuffix(NLINK_SUFFIX)) } ?: p
            owner !in referenced && guestOf(p) !in removable
        }
        val orphans = orphanPaths.map(::guestOf).sorted()
        val orphanBytes = orphanPaths.sumOf { p ->
            if (Files.isRegularFile(p, NOFOLLOW_LINKS)) runCatching { Files.size(p) }.getOrDefault(0L) else 0L
        }

        val db = ArrayList<DbFile>()
        for (name in DB_FILES) {
            val path = "$DPKG_DIR/$name"
            val p = host(path)
            val missing = !Files.exists(p, NOFOLLOW_LINKS)
            // 只有 status 缺了算坏（diversions、statoverride 没有也正常）
            if ((missing && name == STATUS) || path in broken) {
                db += DbFile(path, listOf("$path-new", "$path-old").firstOrNull { validDb(name, host(it)) })
            }
        }
        val dbPaths = db.map { it.path }.toSet()
        val links = broken.filter { it !in dbPaths }

        // 数据库坏了就按能恢复的那份算包的状态
        val statusText = db.firstOrNull { it.path == "$DPKG_DIR/$STATUS" }
            ?.let { d -> d.restoreFrom?.let { readText(host(it)) } }
            ?: readText(host("$DPKG_DIR/$STATUS"))
        val packages = statusText?.let(::parseStatus).orEmpty()

        val unconfigured = packages.filter { it.state in CONFIGURE_STATES && !it.reinstreq }.map { it.name }.sorted()
        val damaged = sortedMapOf<String, MutableList<String>>()
        packages.filter { it.reinstreq || it.state == "half-installed" }.forEach { damaged.getOrPut(it.name) { ArrayList() } }
        // 丢了内容的文件属于哪个包（.dpkg-tmp、.l2s.* 这些中间文件不属于任何包）
        val owned = links.filter { !it.endsWith(DPKG_TMP) && !isL2sName(it.substringAfterLast('/')) }
        if (owned.isNotEmpty()) {
            val owners = owners(owned.map(::mergedUsr).toSet())
            for (path in owned) owners[mergedUsr(path)]?.let { damaged.getOrPut(it) { ArrayList() } += path }
        }
        val busy = runCatching { withDpkgLocks { false } }.getOrElse { it is BusyException }
        return Report(db, links, tmp, orphans, orphanBytes, unconfigured, damaged, busy)
    }

    private class Pkg(val name: String, val state: String, val reinstreq: Boolean)

    /** 从 status 里读出每个包的名字（Multi-Arch: same 的带 :架构，和 info 下的 .list 的文件名一致）和状态。 */
    private fun parseStatus(text: String): List<Pkg> = text.split(Regex("\n\\s*\n")).mapNotNull { stanza ->
        val fields = HashMap<String, String>()
        for (line in stanza.lineSequence()) {
            if (line.isEmpty() || line[0] == ' ' || line[0] == '\t') continue
            val i = line.indexOf(':')
            if (i > 0) fields[line.substring(0, i)] = line.substring(i + 1).trim()
        }
        val name = fields["Package"] ?: return@mapNotNull null
        val status = fields["Status"]?.split(' ') ?: return@mapNotNull null
        if (status.size < 3) return@mapNotNull null
        val arch = fields["Architecture"]
        val qualified = if (fields["Multi-Arch"] == "same" && arch != null && arch != "all") "$name:$arch" else name
        Pkg(qualified, status[2], status[1] == "reinstreq")
    }

    /** 读 info 下的 .list，找 [paths]（已按合并 /usr 规范化）各自属于哪个包。 */
    private fun owners(paths: Set<String>): Map<String, String> {
        val out = HashMap<String, String>()
        val info = host("$DPKG_DIR/info")
        if (!Files.isDirectory(info, NOFOLLOW_LINKS)) return out
        Files.newDirectoryStream(info, "*.list").use { lists ->
            for (list in lists) {
                if (!Files.isRegularFile(list, NOFOLLOW_LINKS)) continue
                val pkg = list.fileName.toString().removeSuffix(".list")
                runCatching {
                    Files.newBufferedReader(list).useLines { lines ->
                        lines.forEach { l -> mergedUsr(l).takeIf { it in paths }?.let { out.putIfAbsent(it, pkg) } }
                    }
                }
            }
        }
        return out
    }

    // ---------- 修复 ----------

    /**
     * 按 [fixes] 修 [report] 里的问题（[report] 应该是刚检查出来的）。宿主上的改动先备份到 [BACKUP_DIR]/[stamp]，
     * 期间拿着 dpkg 的两把锁，apt / dpkg 这时起不来；dpkg 正在运行时抛 [BusyException]，什么也不动。
     */
    fun repair(report: Report, fixes: Set<Fix>, stamp: String): Outcome {
        val done = ArrayList<Done>()
        val backupGuest = "$BACKUP_DIR/$stamp"
        val manifest = StringBuilder()
        var backedUp = false
        fun backup(guestPath: String) {
            val src = contentOf(host(guestPath)) ?: return // 断掉的就没什么可备份
            val dst = RootPath.resolve(root, backupGuest + guestPath, followLast = false, create = true)
            Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            backedUp = true
        }

        withDpkgLocks {
            if (Fix.DB in fixes) for (f in report.dbFiles) {
                val from = f.restoreFrom ?: continue
                backup(from)
                val target = host(f.path)
                manifest.append("restore ${f.path} <- $from (was ${describe(target)})\n")
                val bytes = Files.readAllBytes(contentOf(host(from)) ?: continue)
                RootPath.writeFile(root, f.path, bytes)
                // -new 是 dpkg 写好还没换上去的那份，换上去之后就不该再在了（和 dpkg 自己 rename 的结果一样）
                if (from.endsWith("-new")) RootPath.deleteTree(host(from))
                done += Done.RestoredDb(from.substringAfterLast('/'), f.path)
            }
            val links = buildSet {
                if (Fix.LINKS in fixes) addAll(report.brokenLinks)
                // 重装前先删掉那些包里断掉的文件，dpkg 解包时才不会撞上
                if (Fix.REINSTALL in fixes) report.damaged.values.forEach { addAll(it) }
            }
            var removed = 0
            for (path in links.sorted()) {
                val p = host(path)
                // 检查之后可能已经变了：只删仍然是断掉的假硬链接的
                if (!Files.isSymbolicLink(p) || !isFakeLink(p) || fakeLinkOk(p)) continue
                manifest.append("rm $path -> ${Files.readSymbolicLink(p)}\n")
                Files.delete(p)
                removed++
            }
            if (removed > 0) done += Done.RemovedLinks(removed)
            if (Fix.TMP in fixes) {
                var n = 0
                for (path in report.leftoverTmp) {
                    val p = host(path)
                    val base = p.resolveSibling(p.fileName.toString().removeSuffix(DPKG_TMP))
                    if (!Files.exists(p, NOFOLLOW_LINKS) || !Files.exists(base, NOFOLLOW_LINKS)) continue
                    manifest.append("rm $path (${describe(p)})\n")
                    RootPath.deleteTree(p)
                    n++
                }
                if (n > 0) done += Done.RemovedTmp(n)
                var o = 0
                for (path in report.orphans) {
                    val p = host(path)
                    if (!isL2sName(p.fileName.toString()) || !Files.exists(p, NOFOLLOW_LINKS)) continue
                    manifest.append("rm $path (${describe(p)})\n")
                    RootPath.deleteTree(p)
                    o++
                }
                if (o > 0) done += Done.RemovedOrphans(o)
            }
            if (manifest.isNotEmpty()) {
                RootPath.writeText(root, "$backupGuest/README", MANIFEST_HEADER + manifest)
                backedUp = true
            }
        }

        val commands = ArrayList<String>()
        val restoredStatus = Fix.DB in fixes && report.dbFiles.any { it.restoreFrom != null }
        if (Fix.CONFIGURE in fixes && (report.unconfigured.isNotEmpty() || restoredStatus) ||
            Fix.REINSTALL in fixes && report.damaged.isNotEmpty()
        ) commands += "dpkg --configure -a"
        if (Fix.REINSTALL in fixes && report.damaged.isNotEmpty()) {
            commands += "apt-get update && apt-get install --reinstall " + report.damaged.keys.joinToString(" ")
        }
        // 用 ; 接：configure 失败（比如某个包的脚本要的文件丢了）时，重装往往正好能修好它
        val command = if (commands.isEmpty()) null else commands.joinToString("; ") + "; dpkg --audit && echo 'Repair complete'"
        return Outcome(done, command, backupGuest.takeIf { backedUp })
    }

    /** 拿着 dpkg 的前端锁和数据库锁做 [block]（和 apt / dpkg 一样用 fcntl 锁）。拿不到就是 dpkg 正在运行。 */
    private fun <T> withDpkgLocks(block: () -> T): T {
        val channels = ArrayList<FileChannel>()
        val locks = ArrayList<FileLock>()
        try {
            for (name in listOf("lock-frontend", "lock")) {
                val p = host("$DPKG_DIR/$name")
                if (Files.exists(p, NOFOLLOW_LINKS) && !Files.isRegularFile(p, NOFOLLOW_LINKS)) continue
                if (!Files.isDirectory(p.parent, NOFOLLOW_LINKS)) continue
                val ch = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS)
                channels += ch
                // 同一个进程里已经有人拿着（另一次修复）时 tryLock 抛 OverlappingFileLockException，也算忙
                locks += runCatching { ch.tryLock() }.getOrNull() ?: throw BusyException()
            }
            return block()
        } finally {
            locks.forEach { runCatching { it.release() } }
            channels.forEach { runCatching { it.close() } }
        }
    }

    // ---------- 假硬链接 ----------

    /** link2symlink 造的链接：目标的最后一段是 `.l2s.` 开头。 */
    private fun isFakeLink(p: Path): Boolean =
        runCatching { isL2sName(Files.readSymbolicLink(p).fileName?.toString().orEmpty()) }.getOrDefault(false)

    /** 假硬链接 [link] 一路经过的、还在的文件（中间链接、内容文件）。 */
    private fun chainOf(link: Path): List<Path> {
        val out = ArrayList<Path>()
        var cur = link
        repeat(4) {
            if (!Files.isSymbolicLink(cur) || !isFakeLink(cur)) return out
            cur = targetOf(cur) ?: return out
            if (!Files.exists(cur, NOFOLLOW_LINKS)) return out
            out.add(cur)
        }
        return out
    }

    /** 顺着假硬链接走到内容文件（新版 `.l2s.名字NNNN.data`，旧版 `.l2s.名字NNNN.NNNN`），它还在就算完好。 */
    private fun fakeLinkOk(link: Path): Boolean = contentOf(link) != null

    /**
     * [p] 的内容在宿主上的哪个文件：普通文件是它自己，假硬链接顺着走到内容文件；断掉的、别的链接返回 null。
     * 链接不能让宿主直接跟随：新版 PRoot 在链接里写环境里的路径，宿主上那个路径是别的东西。
     */
    private fun contentOf(p: Path): Path? {
        var cur = p
        repeat(4) {
            if (!Files.isSymbolicLink(cur)) return cur.takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }
            if (!isFakeLink(cur)) return null
            cur = targetOf(cur) ?: return null
        }
        return null
    }

    /** 链接 [link] 指向宿主上的哪儿：宿主路径去掉根文件系统前缀，环境路径在根里解析，相对路径从链接所在目录算。 */
    private fun targetOf(link: Path): Path? = runCatching {
        val t = Files.readSymbolicLink(link).toString()
        val guest = hostRoots.firstOrNull { t == it || t.startsWith("$it/") }?.let { t.removePrefix(it).ifEmpty { "/" } }
            ?: if (t.startsWith("/")) t else guestOf(link.parent).trimEnd('/') + "/" + t
        RootPath.resolve(root, guest, followLast = false)
    }.getOrNull()

    private fun readable(p: Path): Boolean = contentOf(p) != null

    private fun validDb(name: String, p: Path): Boolean {
        if (!readable(p)) return false
        if (name != STATUS) return true
        val text = readText(p) ?: return false
        return text.startsWith("Package: ") && "\nStatus: " in text && text.endsWith("\n")
    }

    /** 读环境里的文件（最后一段若是完好的假硬链接就读它的内容），读不了返回 null。 */
    private fun readText(p: Path): String? = runCatching { String(Files.readAllBytes(contentOf(p) ?: return null)) }.getOrNull()

    private fun describe(p: Path): String = when {
        Files.isSymbolicLink(p) -> "link -> " + runCatching { Files.readSymbolicLink(p).toString() }.getOrDefault("?")
        Files.exists(p, NOFOLLOW_LINKS) -> "file"
        else -> "missing"
    }

    private fun host(guest: String): Path = RootPath.resolve(root, guest, followLast = false)

    private fun guestOf(p: Path): String = "/" + root.relativize(p).toString()

    companion object {
        const val DPKG_DIR = "/var/lib/dpkg"
        const val STATUS = "status"
        /** 修复前的备份放在环境里的这里，每次一个子目录。 */
        const val BACKUP_DIR = "/var/backups/antty-repair"
        private const val DPKG_TMP = ".dpkg-tmp"
        /** 新版 PRoot（补丁 0015）把一组假硬链接的链接数记在 `.l2s.名字NNNN.nlink`（符号链接，目标是数字）。 */
        private const val NLINK_SUFFIX = ".nlink"
        /** dpkg 用「写 -new → 链接成 -old → 改名」更新的数据库文件。 */
        private val DB_FILES = listOf(STATUS, "diversions", "statoverride", "available")
        private val CONFIGURE_STATES = setOf("unpacked", "half-configured", "triggers-awaited", "triggers-pending")
        /** 宿主上只是空挂载点的目录（proot 绑进来的），不用看。 */
        private val SKIP_DIRS = setOf("/proc", "/sys", "/dev", "/root/.config/antty")

        private val MANIFEST_HEADER = """
            |Record of an antty environment repair. Files touched by this repair:
            |copies made before restoring the database are in this directory (under their original paths);
            |removed items are links whose content was already lost (with the target they pointed to)
            |and .dpkg-tmp files whose original file still exists.
            |
            |""".trimMargin()

        private fun isL2sName(name: String) = name.startsWith(".l2s.")

        /** 合并 /usr 之后 /bin、/sbin、/lib* 都是 /usr 下的链接；dpkg 的文件列表两种写法都有。 */
        internal fun mergedUsr(path: String): String {
            for (d in listOf("/bin/", "/sbin/", "/lib/", "/lib64/", "/lib32/", "/libx32/")) if (path.startsWith(d)) return "/usr$path"
            return path
        }
    }
}
