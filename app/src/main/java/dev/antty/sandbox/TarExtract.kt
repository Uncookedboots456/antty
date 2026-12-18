package dev.antty.sandbox

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * 把 tar 条目解进根文件系统 [root]：内置 rootfs、导入的 tar、OCI 镜像的每一层共用。
 *
 * 路径全部经 [RootPath] 在根里解析：`bin -> usr/bin` 这样的合并 /usr 链接、`var/run -> /run` 这样的绝对链接
 * 都按环境里的意思走，不会顺着链接写到宿主的同名目录；跳出根目录的条目（绝对路径、`..`）直接拒绝。
 * 设备文件、FIFO 跳过（proot 下用不上，普通用户也建不出来）。
 *
 * [strip]：去掉每个条目开头几层目录（导入「只有一个顶层目录」的 tar 时是 1）。
 * [layer]：按 OCI 镜像层解（architecture.md 1.5）：`.wh.<名字>` 删掉下层的同名文件，`.wh..wh..opq` 清空所在目录里
 * 下层留下的东西（这一层自己建的不动），这两种标记本身不落盘。
 *
 * 只用 java.nio 和 commons-compress，可以在 JVM 上做单元测试。
 */
class TarExtract(private val root: Path, private val strip: Int = 0, private val layer: Boolean = false) {

    /** 这一层建过的路径（含它们的上级目录），给不透明目录用：清空时不删这一层自己的东西。 */
    private val created = HashSet<String>()

    /** 解完的条目数（跳过的也算）。 */
    var count = 0
        private set

    /** 解完整个 tar 流。[onEntry] 每个条目之后调一次（进度、检查取消）。 */
    fun all(tar: TarArchiveInputStream, onEntry: (Int) -> Unit = {}) {
        while (true) {
            val entry = tar.nextEntry ?: break
            entry(tar, entry)
            onEntry(count)
        }
    }

    /** 解一个条目（[tar] 当前停在它的数据上）。 */
    fun entry(tar: TarArchiveInputStream, entry: TarArchiveEntry) {
        count++
        val name = normalize(entry.name, strip) ?: return
        if (layer) {
            val base = name.substringAfterLast('/')
            val dir = if ('/' in name) name.substringBeforeLast('/') else ""
            if (base == OPAQUE) { opaque(dir); return }
            if (base.startsWith(WHITEOUT)) {
                val victim = base.removePrefix(WHITEOUT)
                if (victim.isEmpty() || victim == "." || victim == "..") throw IOException("bad whiteout: ${entry.name}")
                RootPath.deleteTree(RootPath.resolve(root, if (dir.isEmpty()) victim else "$dir/$victim", followLast = false))
                return
            }
            markCreated(name)
        }
        when {
            // commons-compress 的 isFile 会把设备文件、FIFO 也算成文件，先排除
            entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO -> Unit
            entry.isDirectory -> {
                // 目录条目碰上已有的目录链接（比如 bin -> usr/bin）就顺着链接，和 GNU tar 的 --keep-directory-symlink 一样；
                // 上一层在这里放的是文件时（镜像层可以把文件换成目录）先删掉
                val existing = RootPath.resolve(root, name, followLast = true, create = true)
                if (Files.exists(existing, NOFOLLOW_LINKS) && !Files.isDirectory(existing, NOFOLLOW_LINKS)) RootPath.deleteTree(existing)
                val dir = RootPath.mkdirs(root, name)
                // 目录权限只保证自己能进能写：0555 的 proc、sys 照原样设会让后面的条目写不进去
                RootPath.chmod(dir, (entry.mode and 0x1FF) or 0x1C0)
            }
            entry.isSymbolicLink -> RootPath.symlink(root, name, entry.linkName)
            entry.isLink -> {
                // 硬链接：安卓不让 App 建硬链接（proot 的 link2symlink 在运行时处理新建的），解压时复制一份
                val linkName = normalize(entry.linkName, strip) ?: throw IOException("unsafe tar link: ${entry.linkName}")
                val source = RootPath.resolve(root, linkName, followLast = false)
                when {
                    Files.isSymbolicLink(source) -> RootPath.symlink(root, name, Files.readSymbolicLink(source).toString())
                    Files.isRegularFile(source, NOFOLLOW_LINKS) -> {
                        val target = newFile(name)
                        // 硬链接和源文件是同一个 inode，权限取源文件的（条目头里的 mode 不一定可靠）
                        Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES, NOFOLLOW_LINKS)
                    }
                    else -> throw IOException("hard link to missing file: ${entry.name} -> ${entry.linkName}")
                }
            }
            entry.isFile -> {
                val target = newFile(name)
                Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { tar.copyTo(it) }
                RootPath.chmod(target, entry.mode and 0x1FF)
            }
            else -> Unit
        }
    }

    /** 条目要写的位置：父目录在根里解析，原来的东西（包括链接本身）先删掉。 */
    private fun newFile(name: String): Path {
        val target = RootPath.resolve(root, name, followLast = false, create = true)
        if (target == root) throw IOException("unsafe tar entry: $name")
        RootPath.deleteTree(target)
        return target
    }

    private fun markCreated(name: String) {
        var p = name
        while (created.add(p)) {
            if ('/' !in p) break
            p = p.substringBeforeLast('/')
        }
    }

    /** 不透明目录：[dir] 里下层留下的东西全删掉，这一层自己建的留着。 */
    private fun opaque(dir: String) {
        if (dir.isNotEmpty()) markCreated(dir)
        val d = if (dir.isEmpty()) root else RootPath.resolve(root, dir, followLast = true)
        if (!Files.isDirectory(d, NOFOLLOW_LINKS)) return
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        val children = Files.newDirectoryStream(d).use { it.toList() }
        for (child in children) {
            if ("$prefix${child.fileName}" !in created) RootPath.deleteTree(child)
        }
    }

    companion object {
        const val WHITEOUT = ".wh."
        const val OPAQUE = ".wh..wh..opq"

        /**
         * 条目名规范化：去掉开头的 `./` 和结尾的 `/`，再去掉开头 [strip] 层。剩下为空（顶层目录本身）返回 null。
         * 绝对路径和带 `..` 的抛 IOException。
         */
        fun normalize(raw: String, strip: Int = 0): String? {
            if (raw.startsWith("/")) throw IOException("unsafe tar entry: $raw")
            val parts = raw.split('/').filter { it.isNotEmpty() && it != "." }
            if (parts.any { it == ".." }) throw IOException("unsafe tar entry: $raw")
            if (parts.size <= strip) return null
            return parts.drop(strip).joinToString("/")
        }
    }
}
