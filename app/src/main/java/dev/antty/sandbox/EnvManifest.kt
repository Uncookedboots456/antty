package dev.antty.sandbox

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 环境的清单 `files/envs/<id>/env.json`（architecture.md 1.4）。[name] 是标签上显示的名字（「Debian」「Debian 2」…）。
 * 只用 java.nio 和 kotlinx.serialization，可以在 JVM 上做单元测试。
 */
@Serializable
data class EnvManifest(
    val id: String,
    val name: String,
    val source: Source,
    val os: Os? = null,
    /** apt / apk / …；null 表示没认出来。EnvDoctor 只对 apt（dpkg）做数据库检查。 */
    val packageManager: String? = null,
    val shell: String = "/bin/bash",
    val arch: String = "aarch64",
    val createdAt: Long = 0,
    /** 安装时适配器改过根文件系统的项（compat.json 的 id，比如 pacman-checkspace），环境详情里列出来。 */
    val appliedFixes: List<String> = emptyList(),
) {
    /**
     * 环境从哪来。[kind]：bundled（APK 内置）/ imported（导入的文件）/ catalog（发行版目录）/ oci（镜像）。
     * [version] 是来源的版本（内置的是 BUNDLED_VERSION）。导入的文件记 [sha256] 和 [fileName]；
     * 镜像记 [ref]（用户填的名字，比如 ubuntu:24.04）和 [digest]（拉下来的清单的摘要，sha256:…）。
     */
    @Serializable
    data class Source(
        val kind: String,
        val version: String = "",
        val sha256: String? = null,
        val fileName: String? = null,
        val ref: String? = null,
        val digest: String? = null,
    )

    /** os-release 里的几项。 */
    @Serializable
    data class Os(
        val id: String? = null,
        /** os-release 的 NAME（「Alpine Linux」）。 */
        val name: String? = null,
        val idLike: List<String> = emptyList(),
        val versionId: String? = null,
        val prettyName: String? = null,
    )

    companion object {
        const val SOURCE_BUNDLED = "bundled"
        const val SOURCE_IMPORTED = "imported"
        const val SOURCE_CATALOG = "catalog"
        const val SOURCE_OCI = "oci"
        private const val MAX_BYTES = 64 * 1024
        private const val MAX_OS_RELEASE = 64 * 1024

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false; prettyPrint = true }

        /** 读清单；不存在、太大或格式不对时返回 null。 */
        fun read(file: File): EnvManifest? = runCatching {
            val p = file.toPath()
            if (!Files.isRegularFile(p, NOFOLLOW_LINKS) || Files.size(p) > MAX_BYTES) return null
            json.decodeFromString(serializer(), String(Files.readAllBytes(p), Charsets.UTF_8))
        }.getOrNull()

        /** 写清单：先写临时文件再改名，中途断掉不会留下半个文件。 */
        fun write(file: File, manifest: EnvManifest) {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(serializer(), manifest) + "\n")
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }

        /** 读根文件系统里的 os-release（经 [RootPath] 在根里解析，不跟着链接跑到宿主别处）。认不出来返回 null。 */
        fun readOs(rootfs: Path): Os? {
            for (candidate in listOf("etc/os-release", "usr/lib/os-release")) {
                val os = runCatching {
                    val f = RootPath.resolve(rootfs, candidate, followLast = true)
                    if (f == rootfs || !Files.isRegularFile(f, NOFOLLOW_LINKS) || Files.size(f) > MAX_OS_RELEASE) return@runCatching null
                    parseOsRelease(String(Files.readAllBytes(f), Charsets.UTF_8))
                }.getOrNull()
                if (os != null) return os
            }
            return null
        }

        internal fun parseOsRelease(text: String): Os? {
            val kv = text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
                .associate { line ->
                    val k = line.substringBefore('=').trim()
                    val v = line.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")
                    k to v
                }
            if (kv.isEmpty()) return null
            return Os(
                id = kv["ID"]?.lowercase()?.ifEmpty { null },
                name = kv["NAME"]?.ifEmpty { null },
                idLike = kv["ID_LIKE"]?.lowercase()?.split(' ')?.filter { it.isNotEmpty() }.orEmpty(),
                versionId = kv["VERSION_ID"]?.ifEmpty { null },
                prettyName = kv["PRETTY_NAME"]?.ifEmpty { null },
            )
        }

        /** 按根文件系统里有什么猜包管理器（内置环境用；导入的环境由 [Distros] 按数据认）。 */
        fun detectPackageManager(rootfs: Path): String? {
            fun has(p: String) = runCatching { Files.exists(RootPath.resolve(rootfs, p), NOFOLLOW_LINKS) }.getOrDefault(false)
            return when {
                has("var/lib/dpkg/status") || has("usr/bin/apt") -> "apt"
                has("sbin/apk") || has("lib/apk/db") -> "apk"
                has("usr/bin/pacman") -> "pacman"
                has("usr/bin/dnf") || has("usr/bin/rpm") -> "dnf"
                has("usr/bin/zypper") -> "zypper"
                has("usr/bin/xbps-install") -> "xbps"
                else -> null
            }
        }

        /**
         * 环境里 root 的登录 shell：/etc/passwd 里 root 那一行的第 7 段，根里找不到这个程序时退回 /bin/sh。
         */
        fun rootShell(rootfs: Path): String {
            val shell = runCatching {
                val f = RootPath.resolve(rootfs, "/etc/passwd", followLast = true)
                if (f == rootfs || !Files.isRegularFile(f, NOFOLLOW_LINKS) || Files.size(f) > MAX_OS_RELEASE * 16) return@runCatching null
                String(Files.readAllBytes(f), Charsets.UTF_8).lineSequence()
                    .firstOrNull { it.startsWith("root:") }?.split(':')?.getOrNull(6)?.trim()
            }.getOrNull()
            if (shell != null && shell.startsWith("/") && isFile(rootfs, shell)) return shell
            return "/bin/sh"
        }

        /** 根里的 [path] 是普通文件（跟随根里的链接）。 */
        fun isFile(rootfs: Path, path: String): Boolean = runCatching {
            val f = RootPath.resolve(rootfs, path, followLast = true)
            f != rootfs && Files.isRegularFile(f, NOFOLLOW_LINKS)
        }.getOrDefault(false)
    }
}
