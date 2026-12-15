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
) {
    /** 环境从哪来。[kind]：bundled（APK 内置）/ imported / catalog / oci。[version] 是来源的版本（内置的是 BUNDLED_VERSION）。 */
    @Serializable
    data class Source(val kind: String, val version: String = "", val sha256: String? = null)

    /** os-release 里的几项。 */
    @Serializable
    data class Os(
        val id: String? = null,
        val idLike: List<String> = emptyList(),
        val versionId: String? = null,
        val prettyName: String? = null,
    )

    companion object {
        const val SOURCE_BUNDLED = "bundled"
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
                idLike = kv["ID_LIKE"]?.split(' ')?.filter { it.isNotEmpty() }.orEmpty(),
                versionId = kv["VERSION_ID"]?.ifEmpty { null },
                prettyName = kv["PRETTY_NAME"]?.ifEmpty { null },
            )
        }

        /** 按根文件系统里有什么猜包管理器。 */
        fun detectPackageManager(rootfs: Path): String? {
            fun has(p: String) = runCatching { Files.exists(RootPath.resolve(rootfs, p), NOFOLLOW_LINKS) }.getOrDefault(false)
            return when {
                has("var/lib/dpkg/status") || has("usr/bin/apt") -> "apt"
                has("sbin/apk") || has("lib/apk/db") -> "apk"
                has("usr/bin/pacman") -> "pacman"
                has("usr/bin/dnf") || has("usr/bin/rpm") -> "dnf"
                else -> null
            }
        }
    }
}
