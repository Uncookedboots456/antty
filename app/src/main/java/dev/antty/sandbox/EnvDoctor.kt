package dev.antty.sandbox

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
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
    /** 改写链接时写进去的宿主根路径（PRoot 会写的那种，规范路径）；默认取 [hostRoots] 的第一个。 */
    linkRoot: String? = null,
    /** 现在的时间（毫秒），测试里注入；默认系统时钟。 */
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * 环境用 dpkg（apt 系）。不是的话只做通用检查（断掉的假硬链接、`.l2s.*` 残留），
     * 不看 dpkg 数据库、包状态和 `*.dpkg-tmp`（architecture.md 1.4）。
     */
    private val dpkg: Boolean = true,
) {
    private val hostRoots = hostRoots.map { it.trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
    private val linkRootPath = (linkRoot ?: this.hostRoots.firstOrNull()).orEmpty().trimEnd('/')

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
        /**
         * 搬过家的假硬链接（目录被改名 / 移动，链接里写的还是旧路径，内容文件跟着搬了）：现在对程序来说是断的，
         * 但内容还在，能改指到新位置，不用删。环境里的路径；它们的中间链接、内容文件不算 [orphans]，所属的包也不算 [damaged]。
         */
        val relinkable: List<String> = emptyList(),
        /** `/var/lib/dpkg/updates/` 里有没做完的日志（dpkg 被打断），`dpkg --configure -a` 会接着做。dpkg 在运行时不报。 */
        val journalPending: Boolean = false,
        /** [damaged] 里 dpkg 的「期望」是删除（deinstall / purge）的包：不重装，只清掉它的状态。 */
        val removeWanted: Set<String> = emptySet(),
        /** [relinkable] 每一项的改指计划（环境路径）：链接 → [中间链接, 内容文件?]；修复时照它核对后再改，不重新猜。 */
        val relinkPlan: Map<String, List<String>> = emptyMap(),
    ) {
        /** 真的坏了（数据库、包、断链）；只有残留文件（[leftoverTmp]、[orphans]）时为 false，只是占地方。 */
        val damagedEnv: Boolean get() = dbFiles.isNotEmpty() || brokenLinks.isNotEmpty() || relinkable.isNotEmpty() ||
            unconfigured.isNotEmpty() || damaged.isNotEmpty() || journalPending

        val ok: Boolean get() = dbFiles.isEmpty() && brokenLinks.isEmpty() && relinkable.isEmpty() && leftoverTmp.isEmpty() &&
            orphans.isEmpty() && unconfigured.isEmpty() && damaged.isEmpty() && !journalPending
    }

    enum class Fix {
        /** 用 `-new` / `-old` 恢复 dpkg 数据库。 */
        DB,
        /** 删掉断掉的假硬链接；搬过家的（[Report.relinkable]）改指到新位置。 */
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
        /** 搬过家的假硬链接改指到了新位置。 */
        data class Repointed(val count: Int) : Done
        data class RemovedTmp(val count: Int) : Done
        data class RemovedOrphans(val count: Int) : Done
    }

    /** dpkg 或 apt 正在运行（数据库的锁被占着），这时不能修。 */
    class BusyException : IOException("dpkg is running")

    // ---------- 检查 ----------

    fun scan(): Report {
        // 先探一次锁：扫描要一阵子，dpkg 可能在中途起来或结束，前后任何一次拿不到都算忙
        val busyBefore = dpkg && dpkgBusy()
        val now = clock()
        val broken = ArrayList<String>()
        val tmp = ArrayList<String>()
        val l2s = ArrayList<Path>()
        // 刚改过（PRoot 可能正在更新）的 .l2s.* 和假硬链接：不报断链、不报孤儿
        val fresh = HashSet<String>()
        // 每个普通名字的假硬链接 → 它经过的 .l2s 文件（中间链接、内容文件）
        val chains = ArrayList<Pair<String, List<Path>>>()
        // 现在好好的假硬链接已经用着的中间链接：它们有主了，不会是别处搬家搬来的
        val claimed = HashSet<Path>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val guest = guestOf(dir)
                return if (guest in SKIP_DIRS) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = file.fileName.toString()
                // attrs 是 lstat：链接本身的修改时间
                val age = now - attrs.lastModifiedTime().toMillis()
                // PRoot 改链接数 / 建新符号链接时的临时文件，几微秒后就会改名；留得久了才是被杀留下的残留
                if (isL2sName(name) && TEMP_NAME.matches(name) && age < INFLIGHT_MS) return FileVisitResult.CONTINUE
                val fake = attrs.isSymbolicLink && isFakeLink(file)
                val internal = isL2sName(name) && isInternal(file)
                val young = (internal || fake) && age < FRESH_MS
                if (young) fresh += guestOf(file)
                if (internal) l2s.add(file)
                else if (fake) {
                    val chain = chainOf(file)
                    chains += guestOf(file) to chain
                    if (fakeLinkOk(file)) chain.firstOrNull()?.let { claimed.add(it) }
                }
                if (fake && !fakeLinkOk(file)) {
                    if (!young) broken += guestOf(file)
                } else if (dpkg && name.endsWith(DPKG_TMP) && name.length > DPKG_TMP.length) {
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

        // 目录搬过家的链接：内容还在旁边，能改指过去，不算断掉、也不能连累它的 .l2s 文件被当成孤儿
        // 链接和中间链接可能不在同一个目录（别的名字留在没搬的目录里），所以也按名字在全环境里找
        val byName = HashMap<String, MutableList<Path>>()
        for (p in l2s) if (Files.isSymbolicLink(p) && isFakeLink(p)) byName.getOrPut(p.fileName.toString()) { ArrayList() }.add(p)
        val groups = LinkedHashMap<String, Relocation>()
        // 认不出是哪一组的候选：不能让它们的内容被当孤儿删掉（可能是这个链接唯一的数据）
        val protect = HashSet<Path>()
        for (g in broken) {
            // PRoot 自己的 .l2s 文件不改指；被复制出来、名字像 .l2s 的普通名字照常（见 isInternal）
            if (isL2sName(g.substringAfterLast('/')) && isInternal(host(g)) || g in DB_PATHS) continue
            val link = host(g)
            val found = relocation(link, claimed, byName)
            if (found != null) groups[g] = found
            else candidatesOf(link, byName).forEach { c ->
                protect.add(c)
                targetOf(c)?.fileName?.let { protect.add(c.resolveSibling(it)) }
            }
        }
        val groupMids = groups.values.mapTo(HashSet()) { guestOf(it.mid) }
        val groupFiles = groups.values.flatMapTo(HashSet()) { listOfNotNull(it.mid, it.content) } + protect
        // 认不出的候选中间链接也不报、不删：它们可能是某个链接唯一的数据入口
        val protectGuests = protect.mapTo(HashSet(), ::guestOf)
        val brokenAll = broken.filter { it !in groups && it !in groupMids && it !in protectGuests }

        val removable = tmp.toSet() + brokenAll
        val referenced = chains.filter { it.first !in removable }.flatMapTo(HashSet()) { it.second } + groupFiles
        // .l2s.名字NNNN.nlink 是新版 PRoot 记链接数的地方，跟着它的中间链接算
        val orphanPaths = l2s.filter { p ->
            val owner = p.fileName.toString().takeIf { it.endsWith(NLINK_SUFFIX) }
                ?.let { p.resolveSibling(it.removeSuffix(NLINK_SUFFIX)) } ?: p
            val g = guestOf(p)
            owner !in referenced && g !in removable && g !in fresh
        }
        val orphans = orphanPaths.map(::guestOf).sorted()
        val orphanBytes = orphanPaths.sumOf { p ->
            if (Files.isRegularFile(p, NOFOLLOW_LINKS)) runCatching { Files.size(p) }.getOrDefault(0L) else 0L
        }

        val db = ArrayList<DbFile>()
        if (dpkg) for (name in DB_FILES) {
            val path = "$DPKG_DIR/$name"
            val p = host(path)
            val missing = !Files.exists(p, NOFOLLOW_LINKS)
            // 只有 status 缺了算坏（diversions、statoverride 没有也正常）
            if ((missing && name == STATUS) || path in brokenAll) {
                db += DbFile(path, listOf("$path-new", "$path-old").firstOrNull { validDb(name, host(it)) })
            }
        }
        val dbPaths = db.map { it.path }.toSet()
        val links = brokenAll.filter { it !in dbPaths }

        // 数据库坏了就按能恢复的那份算包的状态
        val statusText = db.firstOrNull { it.path == "$DPKG_DIR/$STATUS" }
            ?.let { d -> d.restoreFrom?.let { readText(host(it)) } }
            ?: readText(host("$DPKG_DIR/$STATUS"))
        val packages = statusText?.takeIf { dpkg }?.let(::parseStatus).orEmpty()

        val unconfigured = packages.filter { it.state in CONFIGURE_STATES && !it.reinstreq }.map { it.name }.sorted()
        val damaged = sortedMapOf<String, MutableList<String>>()
        packages.filter { it.reinstreq || it.state == "half-installed" }.forEach { damaged.getOrPut(it.name) { ArrayList() } }
        // 丢了内容的文件属于哪个包（.dpkg-tmp、.l2s.* 这些中间文件不属于任何包）
        val owned = links.filter { !it.endsWith(DPKG_TMP) && !isL2sName(it.substringAfterLast('/')) }
        if (dpkg && owned.isNotEmpty()) {
            val owners = owners(owned.map(::mergedUsr).toSet())
            for (path in owned) owners[mergedUsr(path)]?.let { damaged.getOrPut(it) { ArrayList() } += path }
        }
        val removeWanted = packages.filter { it.want in REMOVE_WANTS && it.name in damaged }.mapTo(sortedSetOf()) { it.name }
        val busy = dpkg && (busyBefore || dpkgBusy())
        // dpkg 没在跑，updates 里还有日志：上次被打断了
        val journal = dpkg && !busy && journalPending()
        return Report(db, links, tmp, orphans, orphanBytes, unconfigured, damaged, busy, groups.keys.sorted(), journal, removeWanted,
            groups.entries.associate { (k, v) -> k to listOfNotNull(guestOf(v.mid), v.content?.let(::guestOf)) })
    }

    /** dpkg 的锁被占着（dpkg / apt 在运行）。 */
    private fun dpkgBusy(): Boolean = runCatching { withDpkgLocks { false } }.getOrElse { it is BusyException }

    /** `updates/` 里有名字全是数字、非空的日志文件：dpkg 做到一半被打断。 */
    private fun journalPending(): Boolean {
        val dir = host("$DPKG_DIR/updates")
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return false
        return runCatching {
            Files.newDirectoryStream(dir).use { s ->
                s.any { f ->
                    f.fileName.toString().all(Char::isDigit) && Files.isRegularFile(f, NOFOLLOW_LINKS) && Files.size(f) > 0
                }
            }
        }.getOrDefault(false)
    }

    /** 搬过家的一组假硬链接：[link] → [mid]（`.l2s.` 中间链接）→ [content]；[content] 为 null 表示 [mid] 到内容那一段本来就是好的。 */
    private class Relocation(val link: Path, val mid: Path, val content: Path?)

    /** 假硬链接 [link] 的目标不见了时，全环境里名字和目标最后一段相同的中间链接（候选）。 */
    private fun candidatesOf(link: Path, byName: Map<String, List<Path>>): List<Path> {
        if (!Files.isSymbolicLink(link) || !isFakeLink(link)) return emptyList()
        val t = targetOf(link) ?: return emptyList()
        if (Files.exists(t, NOFOLLOW_LINKS)) return emptyList()
        return byName[t.fileName?.toString()].orEmpty()
    }

    /**
     * 假硬链接 [link] 的目标不见了时，看目录是不是搬过家：先看同目录下有没有同名的中间链接 C，没有再在全环境里按名字找
     * （[byName]，只有一个候选才信）。C 的内容要在记录的位置或 C 同目录里，而且 C 不能已经是别的好链接的中间链接（[claimed]）：
     * 每个目录里的 `.l2s.名字NNNN` 计数是各自的，同名不等于同一组。找不到、认不出返回 null。
     */
    private fun relocation(link: Path, claimed: Set<Path>, byName: Map<String, List<Path>>): Relocation? {
        val t = targetOf(link) ?: return null
        val sibling = link.resolveSibling(t.fileName ?: return null)
        if (sibling !in claimed) relocationVia(link, sibling)?.let { return it }
        val found = candidatesOf(link, byName).filter { it != sibling && it !in claimed }.mapNotNull { relocationVia(link, it) }
        return found.singleOrNull()
    }

    /** 假硬链接 [link] 改指到中间链接 [c] 行不行：[link] 的目标确实不见了，[c] 是完好的（或内容文件在 [c] 同目录里）。 */
    private fun relocationVia(link: Path, c: Path): Relocation? {
        if (!Files.isSymbolicLink(link) || !isFakeLink(link)) return null
        val t = targetOf(link) ?: return null
        if (Files.exists(t, NOFOLLOW_LINKS)) return null // 目标在，坏在更里面，不是搬家
        if (c == link || !isL2sName(c.fileName.toString()) || !Files.isSymbolicLink(c) || !isFakeLink(c)) return null
        if (contentOf(c, anyType = true) != null) return Relocation(link, c, null)
        val tc = targetOf(c) ?: return null
        val content = c.resolveSibling(tc.fileName ?: return null)
        if (!Files.exists(content, NOFOLLOW_LINKS)) return null
        // 内容文件自己若还是假硬链接，它的链条也得是好的
        if (isFakeLink(content) && contentOf(content, anyType = true) == null) return null
        return Relocation(link, c, content)
    }

    private class Pkg(val name: String, val want: String, val state: String, val reinstreq: Boolean)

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
        Pkg(qualified, status[0], status[2], status[1] == "reinstreq")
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
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING)
            backedUp = true
        }

        // README 在出错时也要写下来：前面已经改过的东西得有记录
        fun writeManifest() {
            if (manifest.isNotEmpty()) {
                RootPath.writeText(root, "$backupGuest/README", MANIFEST_HEADER + manifest)
                backedUp = true
            }
        }
        withDpkgLocks {
          try {
            if (Fix.DB in fixes) for (f in report.dbFiles) {
                val from = f.restoreFrom ?: continue
                // 检查之后 dpkg 可能已经跑完、或人手修过：现在是好的就不能拿旧副本覆盖
                if (validDb(f.path.substringAfterLast('/'), host(f.path))) continue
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
            if (Fix.LINKS in fixes) {
                var n = 0
                for (path in report.relinkable.sorted()) {
                    // 检查之后可能已经变了：现在还是搬过家的才改
                    val link = host(path)
                    val planned = report.relinkPlan[path]?.firstOrNull()
                    val g = (planned?.let { relocationVia(link, host(it)) }
                        ?: targetOf(link)?.fileName?.let { relocationVia(link, link.resolveSibling(it)) }) ?: continue
                    if (g.content != null) {
                        manifest.append("repoint ${guestOf(g.mid)} -> ${guestOf(g.content)} (was ${describe(g.mid)})\n")
                        repoint(g.mid, guestOf(g.content))
                    }
                    manifest.append("repoint $path -> ${guestOf(g.mid)} (was ${describe(g.link)})\n")
                    repoint(g.link, guestOf(g.mid))
                    n++
                }
                if (n > 0) done += Done.Repointed(n)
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
                    // 检查之后 PRoot 又动过它：正在用，不删
                    if (clock() - Files.getLastModifiedTime(p, NOFOLLOW_LINKS).toMillis() < FRESH_MS) continue
                    manifest.append("rm $path (${describe(p)})\n")
                    RootPath.deleteTree(p)
                    o++
                }
                if (o > 0) done += Done.RemovedOrphans(o)
            }
          } catch (e: Throwable) {
            runCatching { writeManifest() }
            throw e
          }
          writeManifest()
        }

        val restoredStatus = done.any { it is Done.RestoredDb }
        val configure = Fix.CONFIGURE in fixes && (report.unconfigured.isNotEmpty() || report.journalPending || restoredStatus) ||
            Fix.REINSTALL in fixes && report.damaged.isNotEmpty()
        val damagedNames = if (Fix.REINSTALL in fixes) report.damaged.keys.filter { SAFE_PKG.matches(it) } else emptyList()
        val command = repairCommand(
            configure = configure,
            reinstall = damagedNames.filter { it !in report.removeWanted },
            remove = damagedNames.filter { it in report.removeWanted },
        )
        return Outcome(done, command, backupGuest.takeIf { backedUp })
    }

    /**
     * 交给终端的修复命令（一行，括在子 shell 里，变量不留在会话里）。每一步都看退出码，最后再看 `dpkg --audit` 有没有输出，
     * 全部成功才打印「Repair complete」，否则列出失败的步骤 / 包。包名只放安全字符的。
     */
    private fun repairCommand(configure: Boolean, reinstall: List<String>, remove: List<String>): String? {
        val steps = ArrayList<String>()
        // 期望删除的包（dpkg 状态停在半装）：重装它们没意义，只清掉状态
        if (remove.isNotEmpty()) {
            steps += "for p in ${remove.joinToString(" ")}; do dpkg --remove --force-remove-reinstreq \"\$p\" || f=\"\$f remove:\$p\"; done"
        }
        if (configure) steps += "dpkg --configure -a || f=\"\$f configure\""
        if (reinstall.isNotEmpty()) {
            steps += "apt-get update || f=\"\$f update\""
            // 一个一个装：缺一个包不会让别的也装不上
            steps += "for p in ${reinstall.joinToString(" ")}; do apt-get install --reinstall -y \"\$p\" || f=\"\$f \$p\"; done"
        }
        if (steps.isEmpty()) return null
        steps += "a=\$(dpkg --audit 2>&1); if [ -n \"\$a\" ]; then f=\"\$f audit\"; echo \"\$a\"; fi"
        steps += "if [ -z \"\$f\" ]; then echo 'Repair complete'; else echo \"Repair incomplete, failed:\$f\"; fi"
        return "(f=; " + steps.joinToString("; ") + ")"
    }

    /** 把 [link] 改指到环境里的 [targetGuest]（写宿主绝对路径，和 PRoot 自己写的格式一样）：建临时链接再改名覆盖，中途被杀不丢链接。 */
    private fun repoint(link: Path, targetGuest: String) {
        val replace = {
            val tmp = link.resolveSibling(link.fileName.toString() + RELINK_SUFFIX)
            Files.deleteIfExists(tmp)
            Files.createSymbolicLink(tmp, Paths.get(linkRootPath + targetGuest))
            Files.move(tmp, link, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        try {
            replace()
        } catch (e: java.nio.file.AccessDeniedException) {
            // 所在目录对自己没有写权限（比如 0555）：临时加上，改完还原（和 EnvStore.relink 一样）
            val dir = link.parent
            val mode = Files.getPosixFilePermissions(dir, NOFOLLOW_LINKS)
            Files.setPosixFilePermissions(dir, mode + java.nio.file.attribute.PosixFilePermission.OWNER_WRITE)
            try { replace() } finally { Files.setPosixFilePermissions(dir, mode) }
        }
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
    /**
     * 名字是 `.l2s.*` 的 [p] 是不是 PRoot 自己的文件（中间链接、内容文件、.nlink、临时文件）。
     * 不一定是：getdents 能看到中间链接和内容文件，bun 这类按目录内容逐个建硬链接的程序会把它们也「硬链接」到别处，
     * 得到名字像 `.l2s.*`、其实是一组的又一个名字的假硬链接（指向别的目录里的中间链接）。它们要当普通名字算，不能当孤儿删。
     * 真的中间链接指向「自己的名字 + 后缀」的内容文件；内容文件由同名去掉后缀的中间链接指着。
     */
    private fun isInternal(p: Path): Boolean {
        if (!Files.isSymbolicLink(p) || !isFakeLink(p)) return true
        val name = p.fileName.toString()
        val t = targetOf(p) ?: return true
        val tn = t.fileName?.toString().orEmpty()
        // PRoot 的临时名 `<中间链接>.tmp<pid>`：指向同目录里的中间链接（或它的内容文件）。只看名字分不出
        // 名为 `foo.tmp` 的文件的中间链接 `.l2s.foo.tmp0001` 被复制出来的名字，所以还要目标在同一目录
        if (TEMP_NAME.matches(name)) {
            val base = name.substringBeforeLast(".tmp")
            if (t.parent == p.parent && (tn == base || tn.startsWith("$base."))) return true
        }
        // 只比文件名：目录搬过家时中间链接还指着旧目录里的内容文件
        if (tn.startsWith("$name.")) return true
        // 硬链接到符号链接时内容文件本身是符号链接，可能正好指向某个 .l2s 名字：看同目录的中间链接是不是指着它
        val mid = Regex("""^(.*)\.(data|\d{4})$""").find(name)?.groupValues?.get(1) ?: return false
        val m = p.resolveSibling(mid)
        return Files.isSymbolicLink(m) && targetOf(m)?.fileName?.toString() == name
    }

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

    /**
     * 顺着假硬链接走到内容文件（新版 `.l2s.名字NNNN.data`，旧版 `.l2s.名字NNNN.NNNN`），它还在就算完好。
     * 对符号链接、FIFO 做的硬链接，内容文件本身就是符号链接 / FIFO，所以最后一个元素是什么类型都行，只要在。
     */
    private fun fakeLinkOk(link: Path): Boolean = contentOf(link, anyType = true) != null

    /**
     * [p] 的内容在宿主上的哪个文件：普通文件是它自己，假硬链接顺着走到内容文件；断掉的、别的链接返回 null。
     * 链接不能让宿主直接跟随：新版 PRoot 在链接里写环境里的路径，宿主上那个路径是别的东西。
     *
     * [anyType] 为 true 时，走过至少一个 `.l2s.` 中间文件之后，最后一个元素只要存在（NOFOLLOW_LINKS）就算数，
     * 不管它是普通文件、符号链接还是 FIFO，也不会跟随它。要读字节（读文本、验数据库、备份）的地方不开，只认普通文件。
     */
    private fun contentOf(p: Path, anyType: Boolean = false): Path? {
        var cur = p
        repeat(4) { hop ->
            val passed = anyType && hop > 0
            if (!Files.isSymbolicLink(cur)) {
                return cur.takeIf { if (passed) Files.exists(it, NOFOLLOW_LINKS) else Files.isRegularFile(it, NOFOLLOW_LINKS) }
            }
            if (!isFakeLink(cur)) return if (passed) cur else null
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
        /**
         * PRoot 更新链接时的临时文件：`.l2s.<名字>NNNN.tmp<pid>`、`.l2s.<名字>NNNN.nlink.tmp<pid>`，
         * 存放处里（补丁 0016）是 `.l2s.i<inode>[-n].tmp<pid>`、`.l2s.i<inode>[-n].nlink.tmp<pid>`。
         */
        private val TEMP_NAME = Regex("""\.l2s\.(.+\d{4}|i\d+(-\d+)?)(\.nlink)?\.tmp\d+""")
        /** 临时文件年轻于这个时间当作 PRoot 正在用，不报；更老的是被杀留下的。 */
        private const val INFLIGHT_MS = 10 * 60_000L
        /** .l2s.* 和假硬链接修改时间年轻于这个时间当作 PRoot 正在更新，不报断链和孤儿。 */
        private const val FRESH_MS = 60_000L
        private const val RELINK_SUFFIX = ".antty-relink"
        private val SAFE_PKG = Regex("""[A-Za-z0-9][A-Za-z0-9+._:-]*""")
        private val REMOVE_WANTS = setOf("deinstall", "purge")
        /** dpkg 用「写 -new → 链接成 -old → 改名」更新的数据库文件。 */
        private val DB_FILES = listOf(STATUS, "diversions", "statoverride", "available")
        private val DB_PATHS = DB_FILES.map { "$DPKG_DIR/$it" }.toSet()
        private val CONFIGURE_STATES = setOf("unpacked", "half-configured", "triggers-awaited", "triggers-pending")
        /** 宿主上只是空挂载点的目录（proot 绑进来的），不用看。 */
        private val SKIP_DIRS = setOf("/proc", "/sys", "/dev", "/root/.config/antty")

        private val MANIFEST_HEADER = """
            |Record of an antty environment repair. Files touched by this repair:
            |copies made before restoring the database are in this directory (under their original paths);
            |removed items are links whose content was already lost (with the target they pointed to)
            |and .dpkg-tmp files whose original file still exists;
            |"repoint" lines are links of a moved directory that were pointed at the new location of their content.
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
