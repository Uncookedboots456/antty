package dev.antty.sandbox

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission

/**
 * 在宿主上操作根文件系统里的路径。
 *
 * 根文件系统里的符号链接是写给环境看的：Debian 自带 `var/run -> /run`、`bin -> usr/bin`，
 * 环境里的程序（包括 Agent）也能随手建 `~/x -> /data/...`。宿主上直接用 File 跟随它们，
 * 绝对链接会指到宿主的同名路径，等于让环境替 App 选写到哪儿。这里像 chroot 一样解析：
 * 绝对链接从根算起，`..` 到根为止，结果永远在根里面。
 *
 * 只防「事先摆好的」链接。会话正在运行时，环境里的进程可以在检查和使用之间换掉路径，
 * 写环境里的文件时最后一段用 NOFOLLOW_LINKS 打开，能挡住大部分，但不是完全没有竞争。
 */
object RootPath {
    private const val MAX_LINKS = 40

    private fun parts(path: String): List<String> = path.split('/').filter { it.isNotEmpty() && it != "." }

    /**
     * 解析环境里的路径 [path]（以 / 开头或相对根都行），返回宿主上的真实路径。
     * 中间的符号链接都在根里跟随；[followLast] 决定最后一段是不是符号链接时也跟随。
     * [create] 为 true 时按需建出中间的目录。中间一段存在但不是目录时抛 IOException。
     */
    fun resolve(root: Path, path: String, followLast: Boolean = true, create: Boolean = false): Path {
        val pending = ArrayDeque(parts(path))
        val cur = ArrayList<String>()
        var links = 0
        while (pending.isNotEmpty()) {
            val c = pending.removeFirst()
            if (c == "..") {
                if (cur.isNotEmpty()) cur.removeAt(cur.lastIndex)
                continue
            }
            // 后面还有 ".." 时这一段也要跟随（和内核一样：b/.. 是 b 指向的目录的上一级）
            val last = pending.isEmpty()
            val p = join(root, cur).resolve(c)
            if (Files.isSymbolicLink(p) && (!last || followLast)) {
                if (++links > MAX_LINKS) throw IOException("too many levels of symbolic links: $path")
                val target = Files.readSymbolicLink(p).toString()
                if (target.startsWith("/")) cur.clear()
                parts(target).asReversed().forEach { pending.addFirst(it) }
                continue
            }
            if (!last) {
                if (!Files.exists(p, NOFOLLOW_LINKS)) {
                    if (create) Files.createDirectory(p)
                } else if (!Files.isDirectory(p, NOFOLLOW_LINKS)) {
                    throw IOException("not a directory: ${cur.joinToString("/")}/$c (in $path)")
                }
            }
            cur += c
        }
        return join(root, cur)
    }

    private fun join(root: Path, parts: List<String>): Path = parts.fold(root) { p, c -> p.resolve(c) }

    /** 建目录 [path]（跟随根里的链接），返回真实路径。 */
    fun mkdirs(root: Path, path: String): Path {
        val dir = resolve(root, path, followLast = true, create = true)
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) {
            if (Files.exists(dir, NOFOLLOW_LINKS)) throw IOException("not a directory: $path")
            Files.createDirectory(dir)
        }
        return dir
    }

    /**
     * 写环境里的文件 [path]：父目录按根里的链接解析，最后一段是符号链接、目录或别的特殊文件时先删掉，
     * 再以 NOFOLLOW_LINKS 打开写入，不会顺着链接写到别处。
     */
    fun writeFile(root: Path, path: String, bytes: ByteArray, mode: Int = 0x1A4 /* 0644 */): Path {
        val target = resolve(root, path, followLast = false, create = true)
        if (target == root) throw IOException("not a file: $path")
        if (Files.exists(target, NOFOLLOW_LINKS) && !Files.isRegularFile(target, NOFOLLOW_LINKS)) deleteTree(target)
        Files.newOutputStream(
            target,
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
            java.nio.file.StandardOpenOption.WRITE,
            NOFOLLOW_LINKS,
        ).use { it.write(bytes) }
        chmod(target, mode)
        return target
    }

    fun writeText(root: Path, path: String, text: String, mode: Int = 0x1A4): Path =
        writeFile(root, path, text.toByteArray(), mode)

    /** 在环境里建符号链接 [path] -> [target]（[target] 原样写入，由环境解释）。原来有东西就先删掉。 */
    fun symlink(root: Path, path: String, target: String): Path {
        val link = resolve(root, path, followLast = false, create = true)
        if (link == root) throw IOException("not a link: $path")
        deleteTree(link)
        Files.createSymbolicLink(link, java.nio.file.Paths.get(target))
        return link
    }

    /**
     * 删掉 [path]（文件、链接或整棵目录树），不跟随任何符号链接：链接本身被删，链接指向的东西不动。
     * 环境里 chmod 000 过的目录也删得掉（先给自己加回 rwx）。不存在时什么也不做。
     */
    fun deleteTree(path: Path) {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) {
            Files.delete(path)
            return
        }
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                ensureOwnerRwx(dir)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                // 读不了的目录：加回权限再删一次
                if (Files.isDirectory(file, NOFOLLOW_LINKS)) {
                    ensureOwnerRwx(file)
                    deleteTree(file)
                    return FileVisitResult.CONTINUE
                }
                throw exc
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun ensureOwnerRwx(dir: Path) {
        if (Files.isSymbolicLink(dir)) return
        runCatching {
            val p = Files.getPosixFilePermissions(dir, NOFOLLOW_LINKS)
            val want = p + setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
            if (want != p) Files.setPosixFilePermissions(dir, want)
        }
    }

    /** 只设普通的 9 位权限；setuid / setgid / 粘滞位在 proot 里没有意义，Java 也设不了。 */
    fun chmod(path: Path, mode: Int) {
        Files.setPosixFilePermissions(path, permissions(mode))
    }

    fun permissions(mode: Int): Set<PosixFilePermission> {
        val all = listOf(
            PosixFilePermission.OTHERS_EXECUTE, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_READ,
            PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_READ,
            PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_READ,
        )
        return all.filterIndexed { i, _ -> mode and (1 shl i) != 0 }.toSet()
    }
}
