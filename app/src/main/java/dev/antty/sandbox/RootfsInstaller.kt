package dev.antty.sandbox

import android.system.Os
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * 把 APK 里自带的 Alpine 根文件系统（assets/runtime/rootfs.tar.xz）解到 files/sandbox/rootfs。
 * 第一版照 Mika 的思路走：运行环境随 APK 发布、离线安装，先把地基跑通，之后再换 Debian。
 *
 * 解压先进 staging 目录，全部成功后再改名，中途失败不会留下半套环境。
 */
class RootfsInstaller(private val dirs: SandboxDirs) {

    fun isInstalled(): Boolean =
        dirs.rootfs.isDirectory && dirs.installedMarker.takeIf { it.exists() }?.readText()?.trim() == BUNDLED_VERSION

    /** [open] 打开 assets 里的 rootfs.tar.xz；[onProgress] 收到已解出的条目数。 */
    fun install(open: () -> InputStream, onProgress: (Int) -> Unit = {}) {
        dirs.ensure()
        val staging = dirs.rootfsStaging
        staging.deleteRecursively()
        staging.mkdirs()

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
        writeHostFiles(staging)
        writeShims(staging)

        dirs.rootfs.deleteRecursively()
        if (!staging.renameTo(dirs.rootfs)) throw IOException("cannot move rootfs into place")
        dirs.installedMarker.writeText(BUNDLED_VERSION)
        onProgress(count)
    }

    private fun extract(tar: TarArchiveInputStream, entry: TarArchiveEntry, into: File) {
        val name = entry.name.removePrefix("./").trimEnd('/')
        if (name.isEmpty()) return
        // 拒绝跳出根目录的条目
        require(!name.startsWith("/") && name.split('/').none { it == ".." }) { "unsafe tar entry: ${entry.name}" }
        val target = File(into, name)
        target.parentFile?.mkdirs()
        when {
            entry.isDirectory -> target.mkdirs()
            entry.isSymbolicLink -> {
                target.delete()
                Os.symlink(entry.linkName, target.path)
            }
            entry.isLink -> {
                // 硬链接：proot 的 link2symlink 在运行时处理新建的硬链接；解压时直接复制一份最省事
                val source = File(into, entry.linkName.removePrefix("./"))
                source.copyTo(target, overwrite = true)
                Os.chmod(target.path, entry.mode and 0x1FF)
            }
            entry.isFile -> {
                target.outputStream().use { tar.copyTo(it) }
                Os.chmod(target.path, entry.mode and 0x1FF)
            }
            // 设备文件、FIFO 等在 proot 下用不上，跳过
            else -> Unit
        }
    }

    /** Android 上没有 musl 能读的 /etc/resolv.conf 和 /etc/hosts，需要自己写。 */
    private fun writeHostFiles(root: File) {
        File(root, "etc").mkdirs()
        File(root, "etc/resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        File(root, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
        File(root, "dev").mkdirs()
        for ((name, link) in mapOf(
            "fd" to "/proc/self/fd", "stdin" to "/proc/self/fd/0",
            "stdout" to "/proc/self/fd/1", "stderr" to "/proc/self/fd/2",
        )) {
            val f = File(root, "dev/$name")
            f.delete()
            Os.symlink(link, f.path)
        }
        File(root, "etc/profile.d").mkdirs()
        File(root, "etc/profile.d/antty.sh").writeText(
            """
            |# antty: 登录 shell 的提示符和提示
            |export PS1='\w \$ '
            |[ -f "${'$'}HOME/AGENTS.md" ] && [ -z "${'$'}ANTTY_QUIET" ] && echo "antty: 环境说明见 ~/AGENTS.md，桥接命令用 antty --help"
            |""".trimMargin(),
        )
    }

    /**
     * 审批放在桥接入口，不在命令字符串上做匹配：环境里的 su 和 adb 都是转给 antty 的小脚本，
     * 无论是用户手敲、写进脚本还是 Agent 用 sh -c 调用，都会走到同一个桥接（画布 06 屏）。
     */
    private fun writeShims(root: File) {
        val bin = File(root, "usr/local/bin").apply { mkdirs() }
        for (name in listOf("su", "adb")) {
            val f = File(bin, name)
            f.writeText("#!/bin/sh\nexec /usr/local/bin/antty $name \"\$@\"\n")
            Os.chmod(f.path, 0x1ED) // 0755
        }
    }

    companion object {
        /** 换了 assets 里的 rootfs.tar.xz 就改这个值，已安装的设备会重新解压。 */
        const val BUNDLED_VERSION = "alpine-3.22-1"
        const val ASSET_PATH = "runtime/rootfs.tar.xz"
    }
}
