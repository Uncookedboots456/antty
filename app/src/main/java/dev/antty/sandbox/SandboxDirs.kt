package dev.antty.sandbox

import android.content.Context
import java.io.File

/**
 * Linux 环境在宿主上的目录。
 *
 * 可执行文件（proot、载入器、antty 命令）只放在 [nativeDir]：Android 10 起，targetSdk ≥ 29 的应用
 * 不能 execve 数据目录里的文件（W^X），而 nativeLibraryDir 的 SELinux 上下文允许执行。
 * 这个做法参考了 Mika（Apache-2.0）的 SandboxDirs。
 */
class SandboxDirs(
    val root: File,
    val tmp: File,
    val nativeDir: File,
    /** 普通设置的目录（settings.json），绑到环境里的 ~/.config/antty。审批相关的设置不在这里。 */
    val config: File = File(root.parentFile, "config"),
) {
    constructor(context: Context) : this(
        root = File(context.filesDir, "sandbox"),
        tmp = File(context.cacheDir, "proot-tmp"),
        nativeDir = File(context.applicationInfo.nativeLibraryDir),
        config = File(context.filesDir, "config"),
    )

    val rootfs: File get() = File(root, "rootfs")
    /** 解压到一半的根文件系统；解完再改名成 [rootfs]，避免留下半套环境。 */
    val rootfsStaging: File get() = File(root, "rootfs.staging")
    /** 记录已安装的运行环境版本；和 [RootfsInstaller.BUNDLED_VERSION] 不同时重新解压。 */
    val installedMarker: File get() = File(root, "installed-version")

    /** 绑到环境里 /.antty 的目录（[AnttyOverlay]），放在根文件系统旁边，不在里面。 */
    val overlay: File get() = File(root, "antty")

    fun lib(name: String): File = File(nativeDir, name)

    val proot: File get() = lib("libproot.so")
    val prootLoader: File get() = lib("libproot_loader.so")
    /** 静态链接的 antty 命令，绑到环境里的 /.antty/bin/antty。 */
    val anttyCli: File get() = lib("libantty.so")

    /** 原生程序都在才算这台设备能跑 Linux 环境（目前只有 arm64 版本）。 */
    fun nativeReady(): Boolean = proot.canExecute() && prootLoader.exists() && anttyCli.canExecute()

    fun ensure() {
        root.mkdirs()
        tmp.mkdirs()
    }
}
