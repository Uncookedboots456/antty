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

    /** 默认环境（「+」点按开的那个）。现在只有内置的 Debian。 */
    fun defaultEnv(): EnvDirs = dirs.env(DEFAULT_ID)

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
        val env = defaultEnv()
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
                createdAt = previous?.createdAt ?: createdAt,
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
    }
}
