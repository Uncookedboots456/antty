package dev.antty.sandbox

import android.content.Context
import java.io.File

/**
 * Linux 环境在宿主上的目录。全局的东西在这里（原生程序、proot 临时目录、设置），每个环境的目录见 [EnvDirs]：
 *
 * ```
 * files/envs/<id>/env.json   清单（EnvManifest）
 *                 rootfs/    根文件系统
 *                 shm/       绑到 /dev/shm
 *                 antty/     绑到 /.antty（AnttyOverlay）
 * files/config/              普通设置，所有环境共用，绑到 ~/.config/antty
 * ```
 * 老版本只有一个环境，放在 files/sandbox，由 [EnvStore.migrateLegacy] 搬到 files/envs/debian。
 *
 * 可执行文件（proot、载入器、antty 命令）只放在 [nativeDir]：Android 10 起，targetSdk ≥ 29 的应用
 * 不能 execve 数据目录里的文件（W^X），而 nativeLibraryDir 的 SELinux 上下文允许执行。
 * 这个做法参考了 Mika（Apache-2.0）的 SandboxDirs。
 */
class SandboxDirs(
    /** App 的 files 目录。 */
    val files: File,
    val tmp: File,
    val nativeDir: File,
    /** 普通设置的目录（settings.json），绑到环境里的 ~/.config/antty。审批相关的设置不在这里。 */
    val config: File = File(files, "config"),
) {
    constructor(context: Context) : this(
        files = context.filesDir,
        tmp = File(context.cacheDir, "proot-tmp"),
        nativeDir = File(context.applicationInfo.nativeLibraryDir),
        config = File(context.filesDir, "config"),
    )

    /** 所有环境的上级目录。 */
    val envsRoot: File get() = File(files, "envs")

    /** 老版本唯一的环境所在的目录（迁移前）。 */
    val legacyRoot: File get() = File(files, "sandbox")

    /** 环境 [id] 的目录。[id] 只能是小写字母、数字和 `-`（它是目录名，也写进 ANTTY_ENV）。 */
    fun env(id: String): EnvDirs {
        require(isValidId(id)) { "bad environment id: $id" }
        return EnvDirs(id, File(envsRoot, id))
    }

    fun lib(name: String): File = File(nativeDir, name)

    val proot: File get() = lib("libproot.so")
    val prootLoader: File get() = lib("libproot_loader.so")
    /** 静态链接的 antty 命令，绑到环境里的 /.antty/bin/antty。 */
    val anttyCli: File get() = lib("libantty.so")

    /** 原生程序都在才算这台设备能跑 Linux 环境（目前只有 arm64 版本）。 */
    fun nativeReady(): Boolean = proot.canExecute() && prootLoader.exists() && anttyCli.canExecute()

    fun ensure() {
        envsRoot.mkdirs()
        tmp.mkdirs()
    }

    companion object {
        private val ID = Regex("[a-z0-9][a-z0-9-]{0,31}")
        fun isValidId(id: String): Boolean = ID.matches(id)
    }
}

/** 一个环境的目录（见 [SandboxDirs]）。 */
class EnvDirs(val id: String, val root: File) {
    val rootfs: File get() = File(root, "rootfs")
    /** 解压到一半的根文件系统；解完再改名成 [rootfs]，避免留下半套环境。 */
    val rootfsStaging: File get() = File(root, "rootfs.staging")
    /** 重置时上一套根文件系统先挪到这里，搬完主目录再删。还在说明上次重置被打断了。 */
    val previous: File get() = File(root, "rootfs.old")
    /** 清单（[EnvManifest]）。 */
    val manifest: File get() = File(root, "env.json")
    /**
     * 绑到 /dev/shm 的目录。放在根文件系统旁边而不是里面（照 proot-distro）：绑定的源是个路径名，
     * 放在根文件系统里的话，环境里的进程可以把它换成指向宿主任意目录的链接，下一个会话就会把那个目录绑进来。
     */
    val shm: File get() = File(root, "shm")
    /** 绑到环境里 /.antty 的目录（[AnttyOverlay]），同样放在根文件系统旁边。 */
    val overlay: File get() = File(root, "antty")
}
