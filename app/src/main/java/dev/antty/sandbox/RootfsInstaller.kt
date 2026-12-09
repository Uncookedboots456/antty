package dev.antty.sandbox

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * 把 APK 里自带的 Debian 13（trixie）slim 根文件系统（assets/runtime/rootfs.tar.xz，
 * 由 tools/sandbox/build-rootfs.sh 从 Debian 官方的 debuerreotype 构建生成）解到 files/sandbox/rootfs。
 * 运行环境随 APK 发布、离线安装（照 Mika 的思路）。
 *
 * 解压先进 staging 目录，全部成功后再换上去，中途失败不会留下半套环境。换版本时用户的主目录（/root）不丢：
 * 同一个发行版直接搬到新环境的 /root；换了发行版（之前是 Alpine）就搬到新环境的 /root/alpine-home。
 * 每一步都能从中断里恢复，见 [recover]。
 *
 * 只用 java.nio（不用 android.system.Os），可以在 JVM 上做单元测试。
 */
class RootfsInstaller(private val dirs: SandboxDirs) {

    /** 换版本时上一套环境先挪到这里，搬完主目录再删。 */
    private val previous: File get() = File(dirs.root, "rootfs.old")

    fun isInstalled(): Boolean = dirs.rootfs.isDirectory && installedVersion() == BUNDLED_VERSION

    private fun installedVersion(): String? =
        dirs.installedMarker.takeIf { it.isFile }?.readText()?.trim()

    /** [open] 打开 assets 里的 rootfs.tar.xz；[onProgress] 收到已解出的条目数。 */
    fun install(open: () -> InputStream, onProgress: (Int) -> Unit = {}) {
        dirs.ensure()
        val oldVersion = installedVersion().orEmpty()
        recover(oldVersion)

        val staging = dirs.rootfsStaging.toPath()
        RootPath.deleteTree(staging)
        Files.createDirectories(staging)

        var count = 0
        open().use { raw ->
            TarArchiveInputStream(XZCompressorInputStream(BufferedInputStream(raw))).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    extract(tar, entry, staging)
                    if (++count % 200 == 0) onProgress(count)
                }
            }
        }
        prepare(staging)

        // 上一套环境（如果有）已经在 rootfs.old；新的换上去，再把主目录搬过来
        val rootfs = dirs.rootfs.toPath()
        Files.move(staging, rootfs)
        val old = previous.toPath()
        if (Files.isDirectory(old, NOFOLLOW_LINKS)) {
            moveHome(old, rootfs, oldVersion)
            RootPath.deleteTree(old)
        }
        writeMarker(BUNDLED_VERSION)
        onProgress(count)
    }

    /**
     * 让上一次中断的安装回到一个确定的状态：上一套环境（如果有）在 rootfs.old 里、主目录还在它的 /root，
     * rootfs 不存在。
     *
     * - 有 rootfs.old：说明上次换到一半，rootfs 是没装完的新环境。主目录要是已经搬进了新环境，先搬回来，再删新环境。
     * - 没有 rootfs.old：rootfs 就是上一套环境，挪到 rootfs.old。
     */
    private fun recover(oldVersion: String) {
        val rootfs = dirs.rootfs.toPath()
        val old = previous.toPath()
        if (Files.exists(old, NOFOLLOW_LINKS)) {
            val oldHome = old.resolve("root")
            val moved = homeDestination(rootfs, oldVersion)
            if (moved != null && !Files.exists(oldHome, NOFOLLOW_LINKS) && Files.exists(moved, NOFOLLOW_LINKS)) {
                Files.move(moved, oldHome)
            }
            RootPath.deleteTree(rootfs)
        } else if (Files.exists(rootfs, NOFOLLOW_LINKS)) {
            Files.move(rootfs, old)
        }
    }

    /**
     * 上一套环境（版本 [oldVersion]）的 /root 在新环境里放在哪：同一个发行版就是新环境的 /root，
     * 换了发行版是 /root/<旧发行版>-home。版本不明（没有标记文件）时返回 null，不搬。
     */
    private fun homeDestination(rootfs: Path, oldVersion: String): Path? {
        val distro = distroOf(oldVersion) ?: return null
        return if (distro == distroOf(BUNDLED_VERSION)) rootfs.resolve("root") else rootfs.resolve("root").resolve(oldHomeName(distro))
    }

    private fun moveHome(old: Path, rootfs: Path, oldVersion: String) {
        val oldHome = old.resolve("root")
        val dest = homeDestination(rootfs, oldVersion) ?: return
        if (!Files.exists(oldHome, NOFOLLOW_LINKS)) return
        if (dest == rootfs.resolve("root")) {
            // 同一个发行版：用旧的 /root 换掉新环境自带的空骨架
            RootPath.deleteTree(dest)
            Files.move(oldHome, dest)
        } else {
            Files.createDirectories(dest.parent)
            if (Files.exists(dest, NOFOLLOW_LINKS)) return
            Files.move(oldHome, dest)
            // 旧环境的 AGENTS.md 是 antty 生成的，内容已经过时，删掉免得 Agent 读错；绑定设置目录用的空挂载点也删掉
            if (Files.isDirectory(dest, NOFOLLOW_LINKS)) {
                dest.resolve("AGENTS.md").takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }?.let(Files::delete)
                for (empty in listOf(".config/antty", ".config")) {
                    val d = dest.resolve(empty)
                    if (Files.isDirectory(d, NOFOLLOW_LINKS)) runCatching { Files.delete(d) } // 不空就留着
                }
            }
        }
    }

    private fun writeMarker(version: String) {
        val tmp = File(dirs.root, "installed-version.tmp")
        tmp.writeText(version)
        Files.move(tmp.toPath(), dirs.installedMarker.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    /**
     * 解一个条目。路径全部经 [RootPath] 在根里解析：`bin -> usr/bin` 这样的合并 /usr 链接、
     * `var/run -> /run` 这样的绝对链接都按环境里的意思走，不会顺着链接写到宿主的同名目录。
     */
    private fun extract(tar: TarArchiveInputStream, entry: TarArchiveEntry, into: Path) {
        val name = entry.name.removePrefix("./").trimEnd('/')
        if (name.isEmpty() || name == ".") return
        // 拒绝跳出根目录的条目
        if (name.startsWith("/") || name.split('/').any { it == ".." }) throw IOException("unsafe tar entry: ${entry.name}")
        when {
            // 设备文件、FIFO 在 proot 下用不上，普通用户也建不出来，跳过（commons-compress 的 isFile 会把它们算成文件，先排除）
            entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO -> Unit
            entry.isDirectory -> {
                // 目录条目碰上已有的目录链接（比如 bin -> usr/bin）就顺着链接，和 GNU tar 的 --keep-directory-symlink 一样
                val dir = RootPath.mkdirs(into, name)
                // 目录权限只保证自己能进能写：0555 的 proc、sys 照原样设会让后面的条目写不进去
                RootPath.chmod(dir, (entry.mode and 0x1FF) or 0x1C0)
            }
            entry.isSymbolicLink -> RootPath.symlink(into, name, entry.linkName)
            entry.isLink -> {
                // 硬链接：安卓不让 App 建硬链接（proot 的 link2symlink 在运行时处理新建的），解压时复制一份
                val linkName = entry.linkName.removePrefix("./")
                if (linkName.startsWith("/") || linkName.split('/').any { it == ".." }) throw IOException("unsafe tar link: ${entry.linkName}")
                val source = RootPath.resolve(into, linkName, followLast = false)
                when {
                    Files.isSymbolicLink(source) -> RootPath.symlink(into, name, Files.readSymbolicLink(source).toString())
                    Files.isRegularFile(source, NOFOLLOW_LINKS) -> {
                        val target = newFile(into, name)
                        // 硬链接和源文件是同一个 inode，权限取源文件的（条目头里的 mode 不一定可靠）
                        Files.copy(source, target, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES, NOFOLLOW_LINKS)
                    }
                    else -> throw IOException("hard link to missing file: ${entry.name} -> ${entry.linkName}")
                }
            }
            entry.isFile -> {
                val target = newFile(into, name)
                Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { tar.copyTo(it) }
                RootPath.chmod(target, entry.mode and 0x1FF)
            }
            else -> Unit
        }
    }

    /** 条目要写的位置：父目录在根里解析，原来的东西（包括链接本身）先删掉。 */
    private fun newFile(root: Path, name: String): Path {
        val target = RootPath.resolve(root, name, followLast = false, create = true)
        if (target == root) throw IOException("unsafe tar entry: $name")
        RootPath.deleteTree(target)
        return target
    }

    /** 解完之后、换上去之前对新环境做的改动。都写在这里（而不是 build-rootfs.sh 里），好在 JVM 上测。 */
    private fun prepare(root: Path) {
        writeHostFiles(root)
        writeAptConfig(root)
        writeShims(root)
    }

    /**
     * Docker 镜像里 resolv.conf、hosts、hostname 是空的（容器运行时会挂进来），这里自己写。
     * /dev 不整个绑进来（见 ProotCommand），fd / stdin 这几个链接和 /dev/shm 的挂载点放在根文件系统里。
     */
    private fun writeHostFiles(root: Path) {
        RootPath.writeText(root, "etc/resolv.conf", "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        RootPath.writeText(root, "etc/hosts", "127.0.0.1 localhost $HOSTNAME\n::1 localhost ip6-localhost ip6-loopback\n")
        RootPath.writeText(root, "etc/hostname", "$HOSTNAME\n")
        RootPath.mkdirs(root, "dev")
        for ((name, link) in mapOf(
            "fd" to "/proc/self/fd", "stdin" to "/proc/self/fd/0",
            "stdout" to "/proc/self/fd/1", "stderr" to "/proc/self/fd/2",
        )) RootPath.symlink(root, "dev/$name", link)
        RootPath.mkdirs(root, "dev/shm")
        RootPath.writeText(root, "etc/profile.d/antty.sh", PROFILE)
    }

    /**
     * apt 在 proot 里：环境里的 root 是 proot 的假 root（进程仍是 App 的 uid），apt 下载时降权成 _apt
     * 没有任何隔离作用，反而要靠 proot 模拟 setgroups / setresuid 再切回来的语义，容易出错，所以直接以（假）root 下载。
     * 不启动服务（usr/sbin/policy-rc.d 返回 101）、dpkg 不 fsync（force-unsafe-io）这两条 Debian 的 Docker 镜像里已经有了。
     */
    private fun writeAptConfig(root: Path) {
        if (!Files.isDirectory(RootPath.resolve(root, "etc/apt"), NOFOLLOW_LINKS)) return
        RootPath.writeText(
            root, "etc/apt/apt.conf.d/99antty-proot",
            """
            |// antty（RootfsInstaller 写入）：proot 的 root 是假的，apt 降权成 _apt 没有意义，下载直接以假 root 进行
            |APT::Sandbox::User "root";
            |""".trimMargin(),
        )
    }

    /**
     * 审批放在桥接入口，不在命令字符串上做匹配：环境里的 su 和 adb 都是转给 antty 的小脚本，
     * 无论是用户手敲、写进脚本还是 Agent 用 sh -c 调用，都会走到同一个桥接（画布 06 屏）。
     *
     * 用绝对路径也绕不开：Debian 自己的 /usr/bin/su 用 dpkg 本地转移（diversion）改名成 su.distrib，
     * 原处放同样的小脚本，util-linux 升级时 dpkg 会把新版本装到 su.distrib，不会把小脚本覆盖掉。
     * /usr/bin/adb 也预先转移：以后 `apt install adb` 装的真 adb 落在 adb.distrib。
     * su.distrib 本身在 proot 里只能切换环境里的假用户，碰不到宿主。
     */
    private fun writeShims(root: Path) {
        for (path in DIVERTED) divert(root, path)
        for ((path, bridge) in SHIMS) {
            RootPath.writeText(root, path, "#!/bin/sh\nexec /usr/local/bin/antty $bridge \"\$@\"\n", 0x1ED) // 0755
        }
    }

    companion object {
        /** 发行版的显示名：会话标签用它起名（「Debian」「Debian 2」…）。 */
        const val DISTRO_NAME = "Debian"

        /**
         * 换了 assets 里的 rootfs.tar.xz 就改这个值，已安装的设备会重新解压。
         * 格式「发行版-版本-修订号」：第一段用来判断换没换发行版（决定旧主目录搬到哪）。
         * Debian 版本号见 tools/sandbox/rootfs.lock 的 debian_version。
         */
        const val BUNDLED_VERSION = "debian-13.8-1"
        const val ASSET_PATH = "runtime/rootfs.tar.xz"

        /** 环境里的主机名（/etc/hostname、/etc/hosts）。 */
        const val HOSTNAME = "antty"

        /** 转给 antty 的小脚本：环境里的路径 → 桥接名。 */
        val SHIMS = linkedMapOf(
            "/usr/local/bin/su" to "su",
            "/usr/local/bin/adb" to "adb",
            "/usr/bin/su" to "su",
            "/usr/bin/adb" to "adb",
        )

        /** 用 dpkg 本地转移让出位置的路径（build-rootfs.sh 会检查 rootfs 里的 su 只在这些位置）。 */
        val DIVERTED = listOf("/usr/bin/su", "/usr/bin/adb")

        internal val PROFILE = """
            |# antty（RootfsInstaller 写入，重装环境时会覆盖）：登录 shell 的提示符和提示。
            |# /etc/profile 在 bash.bashrc 之后才读这里，所以这里的 PS1 生效。不 export：/bin/sh 是 dash，认不得 \w。
            |if [ -n "${'$'}{BASH_VERSION-}" ]; then
            |  PS1='\w \$ '
            |  # Debian slim 很精简（没有 vi、nano、curl）。找不到命令时提示用 apt 装；装了 command-not-found 包就用它的。
            |  if ! declare -F command_not_found_handle >/dev/null; then
            |    command_not_found_handle() {
            |      local pkg
            |      case "${'$'}1" in
            |        vi|vim|view) pkg=vim ;;
            |        python|pip|pip3) pkg="python3 python3-pip" ;;
            |        node|npm|npx) pkg="nodejs npm" ;;
            |        ps|top|free) pkg=procps ;;
            |        ping) pkg=iputils-ping ;;
            |        ip) pkg=iproute2 ;;
            |        *) pkg="${'$'}1" ;;
            |      esac
            |      printf 'bash: %s: 找不到命令。可以试试：apt update && apt install -y %s\n' "${'$'}1" "${'$'}pkg" >&2
            |      return 127
            |    }
            |  fi
            |else
            |  PS1='$ '
            |fi
            |if [ -z "${'$'}{ANTTY_QUIET-}" ]; then
            |  [ -f "${'$'}HOME/AGENTS.md" ] && echo "antty: 环境说明见 ~/AGENTS.md，桥接命令用 antty --help"
            |  [ -d "${'$'}HOME/${oldHomeName("alpine")}" ] && echo "antty: 换成 Debian 之前的主目录在 ~/${oldHomeName("alpine")}"
            |fi
            |true
            |""".trimMargin()

        /** 版本标记的发行版部分（「alpine-3.22-1」→「alpine」）；空的返回 null。 */
        internal fun distroOf(version: String): String? = version.substringBefore('-').trim().lowercase().ifEmpty { null }

        /** 换发行版时旧 /root 在新 /root 里的名字。 */
        fun oldHomeName(distro: String) = "$distro-home"

        /**
         * 给 dpkg 登记一条本地转移：[path] 改名成 [path].distrib，以后这个包装到 [path] 的文件都改装到 .distrib。
         * 已经登记过就不动。没有 dpkg（不是 Debian 系）时什么也不做。
         */
        internal fun divert(root: Path, path: String) {
            val dpkg = RootPath.resolve(root, "var/lib/dpkg")
            if (!Files.isDirectory(dpkg, NOFOLLOW_LINKS)) return
            val file = dpkg.resolve("diversions")
            val text = if (Files.isRegularFile(file, NOFOLLOW_LINKS)) String(Files.readAllBytes(file)) else ""
            val records = text.split('\n').dropLastWhile { it.isEmpty() }.chunked(3)
            if (records.any { it.firstOrNull() == path }) return
            val real = RootPath.resolve(root, path, followLast = false, create = true)
            val diverted = real.resolveSibling(real.fileName.toString() + ".distrib")
            if (Files.exists(real, NOFOLLOW_LINKS)) {
                RootPath.deleteTree(diverted)
                Files.move(real, diverted)
            }
            val sep = if (text.isEmpty() || text.endsWith("\n")) "" else "\n"
            RootPath.writeText(root, "var/lib/dpkg/diversions", "$text$sep$path\n$path.distrib\n:\n")
        }
    }
}
