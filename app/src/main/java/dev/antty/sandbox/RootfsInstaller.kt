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
import java.nio.file.Paths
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
            val distro = resolveOldDistro(old, oldVersion)
            val dest = homeDestination(rootfs, distro)
            moveHome(old, rootfs, distro, dest)
            if (dest == rootfs.resolve("root")) {
                exportUpgradedPackages(old, rootfs, oldVersion, distro)
            }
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
            val moved = homeDestination(rootfs, resolveOldDistro(old, oldVersion))
            if (!Files.exists(oldHome, NOFOLLOW_LINKS) && Files.exists(moved, NOFOLLOW_LINKS)) {
                Files.move(moved, oldHome)
            }
            RootPath.deleteTree(rootfs)
        } else if (Files.exists(rootfs, NOFOLLOW_LINKS)) {
            Files.move(rootfs, old)
        }
    }

    /**
     * 上一套环境的 `/root` 在新环境里放在哪：
     * - 同一个发行版就是新环境的 `/root`；
     * - 换了发行版是 `/root/<旧发行版>-home`；
     * - `installed-version` 缺失/为空且 `os-release` 也无法识别时（[distro] 为 `null`），
     *   兜底迁入新环境的 `/root`，避免旧主目录随 `deleteTree(old)` 被误删（[moveHome] 仅在旧 `/root` 非空时才替换）。
     */
    private fun homeDestination(rootfs: Path, distro: String?): Path =
        if (distro == null || distro == distroOf(BUNDLED_VERSION)) {
            rootfs.resolve("root")
        } else {
            rootfs.resolve("root").resolve(oldHomeName(distro))
        }

    private fun moveHome(old: Path, rootfs: Path, distro: String?, dest: Path) {
        val oldHome = old.resolve("root")
        if (!Files.exists(oldHome, NOFOLLOW_LINKS)) return
        // 发行版完全无法识别时，仅在旧 /root 为非空目录时兜底保留，防止空目录覆盖全新安装的默认骨架
        if (distro == null && !isNonEmptyDir(oldHome)) return
        if (dest == rootfs.resolve("root")) {
            // 同一个发行版（或无法识别但非空的兜底）：用旧的 /root 换掉新环境自带的空骨架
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

    /**
     * 推断旧环境的发行版名：优先使用 `installed-version`；缺失或为空时，
     * 通过 [RootPath] 安全读取旧根里的 `etc/os-release` / `usr/lib/os-release`（不跳出 [old]）。
     */
    private fun resolveOldDistro(old: Path, oldVersion: String): String? =
        distroOf(oldVersion) ?: readOsReleaseDistro(old)

    private fun readOsReleaseDistro(old: Path): String? {
        if (!Files.isDirectory(old, NOFOLLOW_LINKS)) return null
        for (candidate in listOf("etc/os-release", "usr/lib/os-release")) {
            val distro = runCatching {
                val file = RootPath.resolve(old, candidate, followLast = true)
                if (file == old || !Files.isRegularFile(file, NOFOLLOW_LINKS)) return@runCatching null
                val size = Files.size(file)
                if (size <= 0 || size > MAX_OS_RELEASE_BYTES) return@runCatching null
                val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readBytesBounded(MAX_OS_RELEASE_BYTES) }
                    ?: return@runCatching null
                parseOsReleaseId(String(bytes, Charsets.UTF_8))
            }.getOrNull()
            if (distro != null) return distro
        }
        return null
    }

    /**
     * 同发行版升级重建系统层前，安全读取旧 `var/lib/dpkg/status` 并导出已安装包清单到
     * `/root/antty-upgraded-packages.txt`。导出失败只降级跳过，不阻断安装主流程。
     */
    private fun exportUpgradedPackages(old: Path, rootfs: Path, oldVersion: String, distro: String?) {
        runCatching {
            val targetRoot = rootfs.resolve("root")
            if (!Files.isDirectory(targetRoot, NOFOLLOW_LINKS)) return
            val oldStatus = resolveOldDpkgStatus(old, rootfs) ?: return
            val oldInstalled = parseDpkgInstalled(oldStatus)
            if (oldInstalled.isEmpty()) return

            val newBaseNames = runCatching {
                val newStatus = RootPath.resolve(rootfs, "var/lib/dpkg/status", followLast = true)
                if (newStatus != rootfs && Files.isRegularFile(newStatus, NOFOLLOW_LINKS)) {
                    parseDpkgInstalled(newStatus).mapTo(hashSetOf()) { it.name }
                } else {
                    emptySet()
                }
            }.getOrDefault(emptySet())

            val extra = oldInstalled.filter { !it.essential && it.name !in newBaseNames }.map { it.name }
            val base = oldInstalled.filter { it.essential || it.name in newBaseNames }.map { it.name }
            val fromLabel = oldVersion.ifBlank { distro ?: "unknown version" }

            val content = buildString {
                append("# antty: packages installed in the previous environment\n")
                append("# Previous version: ").append(fromLabel).append(" -> new version: ").append(BUNDLED_VERSION).append('\n')
                append("# The system layer (/usr, /etc, /var ...) was rebuilt from the new image; the old /root home directory was kept.\n")
                append("# Packages installed earlier with apt are not migrated automatically. To restore them as needed, run:\n")
                append("#   apt update && apt install -y <package...>\n")
                append("# ").append(oldInstalled.size).append(" installed packages in total (deduplicated, sorted).\n")
                if (extra.isNotEmpty()) {
                    append("\n# === Non-essential / extra packages (").append(extra.size).append(") ===\n")
                    for (name in extra) append(name).append('\n')
                }
                if (base.isNotEmpty()) {
                    append("\n# === Essential / base packages (").append(base.size).append(") ===\n")
                    for (name in base) append(name).append('\n')
                }
            }
            RootPath.writeText(rootfs, "root/$UPGRADED_PACKAGES_FILE", content)
        }
    }

    /**
     * 在 [old] 根内安全解析 `var/lib/dpkg/status`：
     * - 跑过 `apt`/`dpkg` 后，PRoot `--link2symlink` 会把 `status` 改写为两跳符号链接链，
     *   且链接目标可能带有原挂载根（[rootfs]）的宿主绝对路径前缀；
     * - 若符号链接目标以 [rootfs] 前缀开头且文件名以 `.l2s.` 开头，则剥离前缀映射回 [old] 内继续解析；
     * - 其他符号链接（如指向宿主外部的普通链接）只允许在 [old] 内部解析，绝不跳出 [old] 或读取新 [rootfs]。
     */
    private fun resolveOldDpkgStatus(old: Path, rootfs: Path): Path? {
        val oldNorm = old.toAbsolutePath().normalize()
        val prefixes = buildList {
            val base = listOfNotNull(
                rootfs.toAbsolutePath().normalize(),
                runCatching { rootfs.toRealPath() }.getOrNull(),
            )
            for (p in base) {
                add(p)
                // Android 上 /data/user/0/<包名> 与 /data/data/<包名> 指向同一目录，
                // PRoot link2symlink 写出的绝对链接可能采用其中任意一种前缀
                val s = p.toString()
                if (s.startsWith("/data/user/0/")) {
                    add(Paths.get("/data/data/" + s.removePrefix("/data/user/0/")))
                } else if (s.startsWith("/data/data/")) {
                    add(Paths.get("/data/user/0/" + s.removePrefix("/data/data/")))
                }
            }
        }.distinct()

        var current = "var/lib/dpkg/status"
        for (hop in 0 until MAX_DPKG_STATUS_LINKS) {
            val candidate = RootPath.resolve(oldNorm, current, followLast = false)
            if (candidate == oldNorm || !Files.exists(candidate, NOFOLLOW_LINKS)) return null
            if (Files.isRegularFile(candidate, NOFOLLOW_LINKS)) return candidate
            if (!Files.isSymbolicLink(candidate)) return null

            val rawTarget = Files.readSymbolicLink(candidate).toString()
            val targetPath = runCatching { Paths.get(rawTarget) }.getOrNull()
            val matchedL2sRel = if (targetPath != null && targetPath.isAbsolute) {
                val normTarget = targetPath.normalize()
                val fileName = normTarget.fileName?.toString().orEmpty()
                if (fileName.startsWith(".l2s.")) {
                    prefixes.firstOrNull { normTarget.startsWith(it) && normTarget.nameCount > it.nameCount }
                        ?.relativize(normTarget)
                        ?.toString()
                        ?.replace(File.separatorChar, '/')
                } else {
                    null
                }
            } else {
                null
            }

            current = when {
                matchedL2sRel != null -> matchedL2sRel
                rawTarget.startsWith("/") -> rawTarget
                else -> {
                    val parentRel = oldNorm.relativize(candidate.toAbsolutePath().normalize().parent)
                        .toString()
                        .replace(File.separatorChar, '/')
                    if (parentRel.isEmpty()) rawTarget else "$parentRel/$rawTarget"
                }
            }
        }
        return null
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
            |// antty (written by RootfsInstaller): the root under proot is fake, so dropping apt to _apt is pointless; downloads run as the fake root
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
            |# antty (written by RootfsInstaller, overwritten when the environment is reinstalled): prompt and hints for login shells.
            |# /etc/profile reads this after bash.bashrc, so this PS1 wins. Not exported: /bin/sh is dash, which does not understand \w.
            |if [ -n "${'$'}{BASH_VERSION-}" ]; then
            |  PS1='\w \$ '
            |  # Debian slim is minimal (no vi, nano, curl). On a missing command, suggest installing it with apt; the command-not-found package takes over if installed.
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
            |      printf 'bash: %s: command not found. Try: apt update && apt install -y %s\n' "${'$'}1" "${'$'}pkg" >&2
            |      return 127
            |    }
            |  fi
            |else
            |  PS1='$ '
            |fi
            |# Hints only for interactive shells: agents often run bash -lc 'command' (a non-interactive login shell), and the hints would mix into the command output
            |case "${'$'}-" in *i*)
            |  if [ -z "${'$'}{ANTTY_QUIET-}" ]; then
            |    [ -f "${'$'}HOME/AGENTS.md" ] && echo "antty: see ~/AGENTS.md for this environment; bridge commands: antty --help"
            |    [ -d "${'$'}HOME/${oldHomeName("alpine")}" ] && echo "antty: the home directory from before Debian is in ~/${oldHomeName("alpine")}"
            |  fi
            |esac
            |true
            |""".trimMargin()

        /** 同发行版升级前导出的旧已安装包清单文件名（位于新 `/root` 下）。 */
        const val UPGRADED_PACKAGES_FILE = "antty-upgraded-packages.txt"

        private const val MAX_OS_RELEASE_BYTES = 64 * 1024
        private const val MAX_DPKG_STATUS_BYTES = 16 * 1024 * 1024
        private const val MAX_DPKG_STATUS_LINKS = 40
        private val WHITESPACE = Regex("\\s+")

        internal data class InstalledPackage(val name: String, val essential: Boolean)

        /** 版本标记的发行版部分（「alpine-3.22-1」→「alpine」）；空的返回 null。 */
        internal fun distroOf(version: String): String? = version.substringBefore('-').trim().lowercase().ifEmpty { null }

        /** 换发行版时旧 /root 在新 /root 里的名字。 */
        fun oldHomeName(distro: String) = "$distro-home"

        private fun isNonEmptyDir(dir: Path): Boolean {
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return false
            return Files.newDirectoryStream(dir).use { it.iterator().hasNext() }
        }

        private fun InputStream.readBytesBounded(limit: Int): ByteArray? {
            val buf = ByteArray(limit)
            var total = 0
            while (total < limit) {
                val n = read(buf, total, limit - total)
                if (n <= 0) break
                total += n
            }
            if (total == limit && read() != -1) return null
            return buf.copyOf(total)
        }

        internal fun parseOsReleaseId(text: String): String? {
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#") || !line.startsWith("ID=")) continue
                val id = line.removePrefix("ID=")
                    .trim()
                    .removeSurrounding("\"")
                    .removeSurrounding("'")
                    .trim()
                    .lowercase()
                if (id.isNotEmpty() && id.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }) {
                    return id
                }
            }
            return null
        }

        internal fun parseDpkgInstalled(statusFile: Path): List<InstalledPackage> {
            if (!Files.isRegularFile(statusFile, NOFOLLOW_LINKS)) return emptyList()
            if (Files.size(statusFile) > MAX_DPKG_STATUS_BYTES) return emptyList()

            val packages = linkedMapOf<String, Boolean>()
            var pkg: String? = null
            var installed = false
            var essential = false
            var readChars = 0L

            fun flush() {
                val name = pkg?.trim().orEmpty()
                if (name.isNotEmpty() && installed) {
                    packages[name] = (packages[name] == true) || essential
                }
                pkg = null
                installed = false
                essential = false
            }

            Files.newInputStream(statusFile, NOFOLLOW_LINKS).bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    readChars += line.length + 1
                    if (readChars > MAX_DPKG_STATUS_BYTES) throw IOException("dpkg status too large")
                    if (line.isBlank()) {
                        flush()
                        continue
                    }
                    if (line[0].isWhitespace()) continue
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val key = line.substring(0, colon).trim()
                    val value = line.substring(colon + 1).trim()
                    when {
                        key.equals("Package", ignoreCase = true) -> pkg = value
                        key.equals("Status", ignoreCase = true) -> {
                            val parts = value.split(WHITESPACE)
                            installed = parts.size == 3 &&
                                (parts[0] == "install" || parts[0] == "hold") &&
                                parts[1] == "ok" &&
                                parts[2] == "installed"
                        }
                        key.equals("Essential", ignoreCase = true) -> {
                            essential = value.equals("yes", ignoreCase = true)
                        }
                    }
                }
            }
            flush()

            return packages.entries
                .sortedBy { it.key }
                .map { InstalledPackage(it.key, it.value) }
        }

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
