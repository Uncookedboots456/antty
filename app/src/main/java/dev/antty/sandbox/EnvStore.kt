package dev.antty.sandbox

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * 环境列表、迁移和搬家。只用 java.nio，可以在 JVM 上做单元测试。
 *
 * 环境是用户的数据：App 升级不重装已有环境（architecture.md 1.4）。APK 里的 rootfs 换了版本只影响新建的环境，
 * 已有环境在设置里提示「有新版本」（[bundledUpdate]），由用户自己选「重置」。
 */
class EnvStore(private val dirs: SandboxDirs) {

    /** 一个环境：目录和清单。 */
    data class Env(val dirs: EnvDirs, val manifest: EnvManifest) {
        val id: String get() = dirs.id
        val name: String get() = manifest.name
    }

    /**
     * 默认环境（「+」点按开的那个）：[preferred]（设置里选的）装好了就用它，否则内置的 debian，再不然第一个装好的；
     * 一个都没有时是 debian（要新装）。
     */
    fun defaultEnv(preferred: String? = null): EnvDirs {
        preferred?.takeIf { SandboxDirs.isValidId(it) }?.let { dirs.env(it) }?.takeIf { isReady(it) }?.let { return it }
        val builtin = dirs.env(DEFAULT_ID)
        if (isReady(builtin)) return builtin
        return list().firstOrNull()?.dirs ?: builtin
    }

    /** 所有装好了的环境，按建立时间排。 */
    fun list(): List<Env> {
        val ids = dirs.envsRoot.list()?.filter { SandboxDirs.isValidId(it) }.orEmpty()
        return ids.mapNotNull { get(it) }.filter { isReady(it.dirs) }.sortedWith(compareBy({ it.manifest.createdAt }, { it.id }))
    }

    fun get(id: String): Env? {
        if (!SandboxDirs.isValidId(id)) return null
        val d = dirs.env(id)
        return EnvManifest.read(d.manifest)?.let { Env(d, it) }
    }

    /**
     * 环境能用：清单和根文件系统都在，也没有被打断的重置（[EnvDirs.previous] 还在时要先让安装器接着做完）。
     * 和 APK 里的版本无关。
     */
    fun isReady(env: EnvDirs): Boolean =
        env.manifest.isFile && env.rootfs.isDirectory && !Files.exists(env.previous.toPath(), NOFOLLOW_LINKS)

    /** 重置做到一半被打断的内置环境（rootfs.old 还在）：要让安装器接着做完，不然它不出现在列表里。 */
    fun interruptedResets(): List<EnvDirs> =
        dirs.envsRoot.list()?.filter { SandboxDirs.isValidId(it) }.orEmpty().map { dirs.env(it) }.filter { d ->
            Files.exists(d.previous.toPath(), NOFOLLOW_LINKS) &&
                EnvManifest.read(d.manifest)?.source?.kind.let { it == null || it == EnvManifest.SOURCE_BUNDLED }
        }

    /** 内置环境有新版本：返回新版本号，没有（或不是内置来的）返回 null。 */
    fun bundledUpdate(env: Env): String? =
        RootfsInstaller.BUNDLED_VERSION.takeIf {
            env.manifest.source.kind == EnvManifest.SOURCE_BUNDLED && env.manifest.source.version != it
        }

    /** 还有老版本的 files/sandbox 要搬。 */
    fun needsMigration(): Boolean = Files.exists(dirs.legacyRoot.toPath(), NOFOLLOW_LINKS)

    /**
     * 把老版本的 files/sandbox/{rootfs, rootfs.staging, rootfs.old, shm, antty} 搬到 files/envs/debian，
     * 改写根文件系统里指向旧位置的链接（见 [relink]），补上清单（版本取旧的 installed-version），最后删掉 files/sandbox。
     *
     * 每一步都可以重做：中途被杀，下次启动接着做。files/sandbox 最后才删，它还在就说明没做完。
     * [oldHostRoots] 是旧根文件系统在宿主上的各种写法（/data/data/<包名>/… 和 /data/user/<n>/<包名>/…）。
     */
    fun migrateLegacy(oldHostRoots: List<String>) {
        val legacy = dirs.legacyRoot
        if (!needsMigration()) return
        val env = dirs.env(DEFAULT_ID)
        Files.createDirectories(env.root.toPath())
        val marker = File(legacy, "installed-version")
        val version = marker.takeIf { it.isFile }?.readText()?.trim().orEmpty()

        for (name in listOf("rootfs", "rootfs.staging", "rootfs.old", "shm", "antty")) {
            val src = File(legacy, name).toPath()
            val dst = File(env.root, name).toPath()
            if (Files.exists(src, NOFOLLOW_LINKS) && !Files.exists(dst, NOFOLLOW_LINKS)) Files.move(src, dst)
        }

        // 两套根文件系统里的假硬链接都是在 files/sandbox/rootfs 时建的，都改写到新的 rootfs
        val newRoot = hostRoot(env.rootfs)
        for (tree in listOf(env.rootfs, env.previous)) {
            if (Files.isDirectory(tree.toPath(), NOFOLLOW_LINKS)) relink(tree.toPath(), oldHostRoots, newRoot)
        }

        if (!env.manifest.isFile && env.rootfs.isDirectory) {
            EnvManifest.write(env.manifest, manifestFor(env, version, createdAt = env.rootfs.lastModified()))
        }
        // 清单写好了才删标记和老目录；里面要是还有别的东西（不认识的文件）就留着，不删用户的东西
        Files.deleteIfExists(marker.toPath())
        Files.deleteIfExists(File(legacy, "installed-version.tmp").toPath())
        runCatching { Files.deleteIfExists(legacy.toPath()) }
    }


    // ---------- 新建、改名、删除、克隆、备份（architecture.md 1.4） ----------

    /** 根文件系统用不了：架构不对、找不到 /bin/sh 等，[result] 是 [ArchCheck] 的结论。 */
    class NotInstallable(val result: ArchCheck.Result) : IOException("not installable: $result")

    /**
     * 新环境的 id：[base] 规范化成小写字母、数字和 `-`，和已有的目录（含没装完的）不重复：ubuntu、ubuntu-2……
     * id 是目录名，也写进 ANTTY_ENV，建好就不改（改名只改 [EnvManifest.name]）。
     */
    fun newId(base: String): String {
        val clean = base.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("")
            .replace(Regex("-+"), "-").trim('-').take(24).ifEmpty { "env" }
        val stem = if (clean[0] in 'a'..'z' || clean[0] in '0'..'9') clean else "env"
        val taken = dirs.envsRoot.list()?.toSet().orEmpty()
        var n = 1
        while (true) {
            val id = if (n == 1) stem else "$stem-$n"
            if (id !in taken && SandboxDirs.isValidId(id)) return id
            n++
        }
    }

    /** 和别的环境不重名的显示名：[base]、「[base] 2」……（[except] 是正在改名的那个环境自己）。 */
    fun uniqueName(base: String, except: String? = null): String {
        val names = list().filter { it.id != except }.map { it.name }.toSet()
        var n = 1
        while (true) {
            val name = if (n == 1) base else "$base $n"
            if (name !in names) return name
            n++
        }
    }

    /** 新建环境用的临时目录 files/envs/.new-…（名字不是合法的 id，列环境时看不见）；装完由 [finishNew] 改名。 */
    fun newStaging(): File {
        Files.createDirectories(dirs.envsRoot.toPath())
        return File(dirs.envsRoot, ".new-" + java.util.UUID.randomUUID().toString().take(8)).also { Files.createDirectory(it.toPath()) }
    }

    /** 删掉上次没做完的新建（.new-…）和删除（.del-…）留下的目录。不能和新建、删除同时跑。 */
    fun cleanupIncomplete() {
        for (name in dirs.envsRoot.list().orEmpty()) {
            if (name.startsWith(".new-") || name.startsWith(".del-")) runCatching { RootPath.deleteTree(File(dirs.envsRoot, name).toPath()) }
        }
    }

    /**
     * 把 [staging]/rootfs 装成一个新环境：检查架构（[ArchCheck]，不对就抛 [NotInstallable]）、读 os-release、
     * 选适配（[Distros]）并应用要改 rootfs 的项、找登录 shell、改写从别的环境带来的假硬链接（导入 antty 自己的备份时有），
     * 写清单，最后把整个目录改名成 files/envs/<id>。返回装好的环境。
     */
    fun finishNew(staging: File, source: EnvManifest.Source, adapters: Distros.Base, now: Long = System.currentTimeMillis(), name: String? = null): Env {
        val rootfs = File(staging, "rootfs").toPath()
        val arch = ArchCheck.check(rootfs)
        if (arch != ArchCheck.Result.Ok) throw NotInstallable(arch)
        val os = EnvManifest.readOs(rootfs)
        val match = Distros.select(adapters, os, rootfs)
        val applied = Distros.applyFixes(rootfs, match.packageManager)
        val display = name ?: uniqueName(Distros.displayName(match, os))
        val id = newId(os?.id ?: display)
        val final = dirs.env(id)
        // 链接里写的是宿主路径：按搬过去以后的位置改（先改再搬，中途被杀时整个 .new- 目录会被清掉）
        relink(rootfs, foreignRoots(rootfs, hostRoot(final.rootfs)), hostRoot(final.rootfs))
        val manifest = EnvManifest(
            id = id,
            name = display,
            source = source,
            os = os ?: EnvManifest.Os(id = "unknown"),
            packageManager = match.packageManager?.id,
            shell = EnvManifest.rootShell(rootfs),
            createdAt = now,
            appliedFixes = applied,
        )
        EnvManifest.write(File(staging, "env.json"), manifest)
        Files.move(staging.toPath(), final.root.toPath())
        return Env(final, manifest)
    }

    /**
     * 新建的内置环境：[staging] 里已经由 [RootfsInstaller] 装好（清单里的 id 是临时的），换上正式的 id 和不重名的名字再改名搬过去。
     */
    fun finishBundled(staging: File): Env {
        val m0 = EnvManifest.read(File(staging, "env.json")) ?: throw IOException("missing env.json")
        val id = newId(m0.os?.id ?: DEFAULT_ID)
        val final = dirs.env(id)
        val m = m0.copy(id = id, name = uniqueName(RootfsInstaller.DISTRO_NAME), createdAt = System.currentTimeMillis())
        EnvManifest.write(File(staging, "env.json"), m)
        Files.move(staging.toPath(), final.root.toPath())
        return Env(final, m)
    }

    /** 改显示名。名字去掉首尾空白，不能空、不能有控制字符，最长 [MAX_NAME] 个字。 */
    fun rename(id: String, name: String): Env {
        val env = get(id) ?: throw IOException("no environment $id")
        val clean = cleanName(name) ?: throw IllegalArgumentException("bad name")
        val m = env.manifest.copy(name = clean)
        EnvManifest.write(env.dirs.manifest, m)
        return Env(env.dirs, m)
    }

    /**
     * 删掉环境的整个目录。先改名成 .del-…（之后列环境就看不见了，中途被杀下次启动接着删），再删；
     * proot 留下的权限 000 的占位目录先给自己加回权限（[RootPath.deleteTree]）。会话要调用方先关掉。
     */
    fun delete(id: String) {
        if (!SandboxDirs.isValidId(id)) throw IOException("bad environment id: $id")
        val env = dirs.env(id)
        if (!Files.exists(env.root.toPath(), NOFOLLOW_LINKS)) return
        val trash = File(dirs.envsRoot, ".del-" + java.util.UUID.randomUUID().toString().take(8))
        Files.move(env.root.toPath(), trash.toPath())
        RootPath.deleteTree(trash.toPath())
    }

    /**
     * 克隆环境 [id]：根文件系统整个复制一份（链接原样、权限照旧，权限 000 的也复制），假硬链接里写的宿主路径改到新位置
     * （[relink]；[oldRoots] 是源环境 rootfs 在宿主上的各种写法），清单换 id 和名字。[onEntry] 收到复制了几项。
     */
    fun clone(id: String, oldRoots: List<String>, onEntry: (Int) -> Unit = {}, checkCancel: () -> Unit = {}): Env {
        val src = get(id) ?: throw IOException("no environment $id")
        val staging = newStaging()
        try {
            var n = 0
            copyTree(src.dirs.rootfs.toPath(), File(staging, "rootfs").toPath()) { if (++n % 200 == 0) { onEntry(n); checkCancel() } }
            val newId = newId(src.manifest.os?.id?.takeIf { it != "unknown" } ?: src.id)
            val final = dirs.env(newId)
            val rootfs = File(staging, "rootfs").toPath()
            relink(rootfs, oldRoots + hostRoot(src.dirs.rootfs), hostRoot(final.rootfs))
            val m = src.manifest.copy(id = newId, name = uniqueName(baseName(src.manifest.name)), createdAt = System.currentTimeMillis())
            EnvManifest.write(File(staging, "env.json"), m)
            Files.move(staging.toPath(), final.root.toPath())
            return Env(final, m)
        } catch (e: Throwable) {
            runCatching { RootPath.deleteTree(staging.toPath()) }
            throw e
        }
    }

    /**
     * 把环境 [id] 的根文件系统打成 tar.gz 写到 [out]（条目是 `./…`，能原样再导入成新环境）。
     * 链接原样写（假硬链接里的宿主路径导入时会改写），权限 000 的文件临时加读权限再读；套接字、FIFO 跳过。
     */
    fun backup(id: String, out: java.io.OutputStream, onEntry: (Int) -> Unit = {}, checkCancel: () -> Unit = {}) {
        val env = get(id) ?: throw IOException("no environment $id")
        val root = env.dirs.rootfs.toPath()
        val gz = java.util.zip.GZIPOutputStream(java.io.BufferedOutputStream(out, 1 shl 16), 1 shl 16)
        org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(gz).use { tar ->
            tar.setLongFileMode(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream.LONGFILE_POSIX)
            tar.setBigNumberMode(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream.BIGNUMBER_POSIX)
            var n = 0
            walk(root) { p, attrs ->
                val rel = root.relativize(p).toString()
                val name = if (rel.isEmpty()) "./" else "./$rel"
                val mode = modeOf(p)
                val entry = when {
                    attrs.isSymbolicLink -> org.apache.commons.compress.archivers.tar.TarArchiveEntry(name,
                        org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK).apply { linkName = Files.readSymbolicLink(p).toString() }
                    attrs.isDirectory -> org.apache.commons.compress.archivers.tar.TarArchiveEntry(if (name.endsWith("/")) name else "$name/")
                    attrs.isRegularFile -> org.apache.commons.compress.archivers.tar.TarArchiveEntry(name).apply { size = attrs.size() }
                    else -> return@walk
                }
                entry.mode = (entry.mode and 0x1FF.inv()) or mode
                entry.modTime = java.util.Date(attrs.lastModifiedTime().toMillis())
                tar.putArchiveEntry(entry)
                if (attrs.isRegularFile && !attrs.isSymbolicLink) withReadable(p) { Files.newInputStream(p, NOFOLLOW_LINKS).use { it.copyTo(tar) } }
                tar.closeArchiveEntry()
                if (++n % 200 == 0) { onEntry(n); checkCancel() }
            }
            tar.finish()
        }
    }

    companion object {
        const val DEFAULT_ID = "debian"

        /** 内置环境的清单。[version] 是来源的版本（老版本迁过来的取 installed-version，可能为空）。 */
        fun manifestFor(env: EnvDirs, version: String, createdAt: Long, previous: EnvManifest? = null): EnvManifest {
            val rootfs = env.rootfs.toPath()
            return EnvManifest(
                id = env.id,
                name = previous?.name ?: RootfsInstaller.DISTRO_NAME,
                source = EnvManifest.Source(EnvManifest.SOURCE_BUNDLED, version),
                os = EnvManifest.readOs(rootfs),
                packageManager = EnvManifest.detectPackageManager(rootfs),
                shell = EnvManifest.rootShell(rootfs).takeIf { it != "/bin/sh" } ?: previous?.shell ?: "/bin/bash",
                createdAt = previous?.createdAt ?: createdAt,
                appliedFixes = previous?.appliedFixes.orEmpty(),
            )
        }

        /**
         * 根文件系统在宿主上的规范路径。PRoot 用 realpath 处理 `-r`（/data/user/0 是指向 /data/data 的链接），
         * link2symlink 写进假硬链接的就是这个路径。
         */
        fun hostRoot(rootfs: File): String = runCatching { rootfs.canonicalPath }.getOrDefault(rootfs.absolutePath)

        /**
         * 根文件系统搬家后改写里面的链接。PRoot 的 link2symlink 在假硬链接里写宿主上的绝对路径
         * （`status -> /data/data/<包名>/files/sandbox/rootfs/var/lib/dpkg/.l2s.status0001`），只在前缀等于当前根目录时
         * 才当成环境里的路径，所以 rootfs 一搬家这些链接就断了（dpkg 的数据库就是这样的链接）。
         *
         * 把 [tree] 里目标以 [oldRoots] 之一开头的链接改成以 [newRoot] 开头，保持 link2symlink 的格式（它自己也按宿主路径读写这些链接）。
         * 用「建临时链接再改名覆盖」换掉，可以重做：中途被杀也不会丢链接，下次接着改。返回改了几个。
         */
        fun relink(tree: Path, oldRoots: List<String>, newRoot: String): Int {
            val olds = oldRoots.map { it.trimEnd('/') }.filter { it.isNotEmpty() && it != newRoot.trimEnd('/') }.distinct()
            var count = 0
            Files.walkFileTree(tree, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                    val name = file.fileName.toString()
                    // 上次改到一半留下的临时链接
                    if (name.endsWith(RELINK_SUFFIX)) {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }
                    val target = Files.readSymbolicLink(file).toString()
                    val old = olds.firstOrNull { target == it || target.startsWith("$it/") } ?: return FileVisitResult.CONTINUE
                    val replace = {
                        val tmp = file.resolveSibling(name + RELINK_SUFFIX)
                        Files.deleteIfExists(tmp)
                        Files.createSymbolicLink(tmp, Paths.get(newRoot.trimEnd('/') + target.removePrefix(old)))
                        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    }
                    try {
                        replace()
                    } catch (e: java.nio.file.AccessDeniedException) {
                        // 所在目录对自己没有写权限（比如 0555）：临时加上，改完还原
                        val dir = file.parent
                        val mode = Files.getPosixFilePermissions(dir, NOFOLLOW_LINKS)
                        Files.setPosixFilePermissions(dir, mode + java.nio.file.attribute.PosixFilePermission.OWNER_WRITE)
                        try { replace() } finally { Files.setPosixFilePermissions(dir, mode) }
                    }
                    count++
                    return FileVisitResult.CONTINUE
                }

                // 读不了的目录（权限 000 的占位等）跳过，不让整个迁移失败
                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
            return count
        }

        private const val RELINK_SUFFIX = ".antty-relink"

        const val MAX_NAME = 40

        /** 规范化显示名；不合法返回 null。 */
        fun cleanName(name: String): String? =
            name.trim().takeIf { n -> n.isNotEmpty() && n.length <= MAX_NAME && n.none { it.isISOControl() } }

        /** 「Debian 2」→「Debian」：克隆时从基础名字重新编号。 */
        private fun baseName(name: String): String =
            name.substringBeforeLast(' ').takeIf { ' ' in name && name.substringAfterLast(' ').all(Char::isDigit) } ?: name

        /** Android 上环境根文件系统在宿主上的路径的样子（新旧两种布局、/data/data 和 /data/user/<n> 两种写法）。 */
        val ANDROID_ROOTS = Regex("^(/data/(?:data|user/[0-9]+)/[^/]+/files/(?:envs/[a-z0-9][a-z0-9-]*|sandbox)/rootfs)(?:/|$)")

        /**
         * [tree] 里指向「别的环境的根文件系统」的链接用的前缀（[pattern] 的第一组），不含 [self]。
         * 导入 antty 的备份、克隆时用：PRoot 的假硬链接里写的是建它时那个环境在宿主上的路径。
         */
        fun foreignRoots(tree: Path, self: String, pattern: Regex = ANDROID_ROOTS): List<String> {
            val found = LinkedHashSet<String>()
            walk(tree) { p, attrs ->
                if (!attrs.isSymbolicLink) return@walk
                val target = runCatching { Files.readSymbolicLink(p).toString() }.getOrNull() ?: return@walk
                pattern.find(target)?.groupValues?.get(1)?.let { if (it != self.trimEnd('/')) found += it }
            }
            return found.toList()
        }

        /** 按深度优先走一遍（不跟随链接），每一项（含 [root] 自己）调一次 [visit]；读不了的目录临时加权限再读。 */
        internal fun walk(root: Path, visit: (Path, BasicFileAttributes) -> Unit) {
            val attrs = runCatching { Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }.getOrNull() ?: return
            visit(root, attrs)
            if (!attrs.isDirectory || attrs.isSymbolicLink) return
            val children = withReadable(root, dir = true) { Files.newDirectoryStream(root).use { it.toList() } }
            for (c in children.sortedBy { it.fileName.toString() }) walk(c, visit)
        }

        /** 复制一棵树（不跟随链接，保留权限和文件的修改时间；套接字、FIFO 跳过）。 */
        internal fun copyTree(src: Path, dst: Path, onEntry: () -> Unit = {}) {
            val attrs = Files.readAttributes(src, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            when {
                attrs.isSymbolicLink -> Files.createSymbolicLink(dst, Files.readSymbolicLink(src))
                attrs.isDirectory -> {
                    Files.createDirectory(dst)
                    val children = withReadable(src, dir = true) { Files.newDirectoryStream(src).use { it.toList() } }
                    for (c in children) copyTree(c, dst.resolve(c.fileName.toString()), onEntry)
                    Files.setPosixFilePermissions(dst, Files.getPosixFilePermissions(src, NOFOLLOW_LINKS))
                }
                attrs.isRegularFile -> {
                    val perms = Files.getPosixFilePermissions(src, NOFOLLOW_LINKS)
                    withReadable(src) { Files.copy(src, dst, StandardCopyOption.COPY_ATTRIBUTES, NOFOLLOW_LINKS) }
                    // 复制时源文件可能临时加了读权限：按原来的设
                    Files.setPosixFilePermissions(dst, perms)
                }
                else -> return
            }
            onEntry()
        }

        /** 普通的 9 位权限（RootPath.permissions 的反过来）。 */
        private fun modeOf(p: Path): Int = runCatching {
            val perms = Files.getPosixFilePermissions(p, NOFOLLOW_LINKS)
            (0 until 9).sumOf { bit -> if (RootPath.permissions(1 shl bit).first() in perms) 1 shl bit else 0 }
        }.getOrDefault(0x1A4)

        /**
         * 自己读不了 [p]（环境里 chmod 000 过、proot 留的占位）时临时给自己加上读（目录再加执行）权限，做完 [block] 还原。
         * 链接不动。
         */
        private fun <T> withReadable(p: Path, dir: Boolean = false, block: () -> T): T {
            if (Files.isSymbolicLink(p)) return block()
            val perms = runCatching { Files.getPosixFilePermissions(p, NOFOLLOW_LINKS) }.getOrNull() ?: return block()
            val need = buildSet {
                add(java.nio.file.attribute.PosixFilePermission.OWNER_READ)
                if (dir) add(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE)
            }
            if (perms.containsAll(need)) return block()
            Files.setPosixFilePermissions(p, perms + need)
            try { return block() } finally { runCatching { Files.setPosixFilePermissions(p, perms) } }
        }
    }
}
