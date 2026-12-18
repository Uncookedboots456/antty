package dev.antty.sandbox

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * 发行版适配（architecture.md 1.6）：数据（assets/distros.json），不是脚本。
 *
 * 按 os-release 的 ID / ID_LIKE 选包管理器，认不出时按根里有哪些文件猜；都不行就是「通用」（null）：
 * 只绑 /.antty、DNS、hosts，不给包管理器提示。包管理器决定给 Agent 的提示（AGENTS.md）、找不到命令时的安装提示（profile），
 * 以及安装时要在 rootfs 里改的配置（[Fix]，比如 pacman.conf 没有 drop-in 目录，只能改一次，记进 env.json 的 appliedFixes）。
 * 能绑定的（apt 的 APT::Sandbox::User）由 [AnttyOverlay] 绑，不写 rootfs。
 *
 * 只用 java.nio 和 kotlinx.serialization，可以在 JVM 上做单元测试。
 */
object Distros {
    @Serializable
    data class Base(val version: Int = 1, val distros: List<Distro> = emptyList(), val packageManagers: List<PackageManager> = emptyList()) {
        fun packageManager(id: String?): PackageManager? = id?.let { pm -> packageManagers.firstOrNull { it.id == pm } }
    }

    /** 一个发行版：os-release 的 [id]、显示名、包管理器；[probeHost] 是它的软件源域名（`antty doctor` 看 DNS 用），没有就用包管理器的。 */
    @Serializable
    data class Distro(val id: String, val name: String, val packageManager: String? = null, val probeHost: String? = null)

    /**
     * 包管理器。[detect] 是根里有就算这个包管理器的文件；[install] 是安装命令的前半截（后面跟包名）；
     * [agentHint] 是给 Agent 的一句（英文，写进 AGENTS.md）；[packages] 是命令名 → 提供它的包（找不到命令时的提示）。
     */
    @Serializable
    data class PackageManager(
        val id: String,
        val detect: List<String> = emptyList(),
        val install: String,
        val agentHint: String,
        val packages: Map<String, String> = emptyMap(),
        val fixes: List<Fix> = emptyList(),
        val probeHost: String? = null,
    )

    /**
     * 安装时对 rootfs 里一个配置文件做的修改（id 和 compat.json 的条目一致）：[commentOut] 里的键注释掉，
     * [ensure] 里的键在 [section]（ini 的 `[section]`）里没有就加上。文件不存在时不算应用。
     */
    @Serializable
    data class Fix(
        val id: String,
        val file: String,
        val commentOut: List<String> = emptyList(),
        val section: String? = null,
        val ensure: List<String> = emptyList(),
    )

    /** 选出来的适配：[distro] 只在 ID 认出来时有；[packageManager] 为 null 是「通用」。 */
    data class Match(val distro: Distro?, val packageManager: PackageManager?) {
        /** `antty doctor` 检查 DNS 时解析的域名：发行版的、包管理器的，都没有时是 null（调用方用默认）。 */
        val probeHost: String? get() = distro?.probeHost ?: packageManager?.probeHost
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(text: String): Base = json.decodeFromString(Base.serializer(), text)

    /** 按 os-release（[os]）和根里的文件（[rootfs]）选适配。 */
    fun select(base: Base, os: EnvManifest.Os?, rootfs: Path?): Match {
        val byId = os?.id?.let { id -> base.distros.firstOrNull { it.id == id } }
        val byLike = byId ?: os?.idLike.orEmpty().firstNotNullOfOrNull { like -> base.distros.firstOrNull { it.id == like } }
        val pm = base.packageManager(byLike?.packageManager)
            ?: rootfs?.let { r -> base.packageManagers.firstOrNull { pm -> pm.detect.any { exists(r, it) } } }
        // 只有 ID 本身认出来才算这个发行版（显示名用它）；靠 ID_LIKE 认出来的只借它的包管理器
        return Match(byId, pm)
    }

    /** 环境的显示名：认得的发行版用数据里的名字，否则 os-release 的 NAME，再不行就是「Linux」。 */
    fun displayName(match: Match, os: EnvManifest.Os?): String =
        match.distro?.name ?: os?.name?.takeIf { it.isNotBlank() }?.take(40) ?: os?.id?.replaceFirstChar { it.uppercase() } ?: "Linux"

    /** 应用包管理器 [pm] 的所有修改，返回应用了的 id（文件不存在的跳过）。 */
    fun applyFixes(rootfs: Path, pm: PackageManager?): List<String> =
        pm?.fixes.orEmpty().filter { runCatching { apply(rootfs, it) }.getOrDefault(false) }.map { it.id }

    /** 应用一项修改；文件不存在返回 false。已经是想要的样子也算应用了（可以重做）。 */
    fun apply(rootfs: Path, fix: Fix): Boolean {
        val f = RootPath.resolve(rootfs, fix.file, followLast = true)
        if (f == rootfs || !Files.isRegularFile(f, NOFOLLOW_LINKS) || Files.size(f) > MAX_CONFIG) return false
        val original = String(Files.readAllBytes(f), Charsets.UTF_8)
        val edited = edit(original, fix)
        if (edited != original) {
            val mode = runCatching { Files.getPosixFilePermissions(f, NOFOLLOW_LINKS) }.getOrNull()
            Files.write(f, edited.toByteArray(Charsets.UTF_8))
            if (mode != null) runCatching { Files.setPosixFilePermissions(f, mode) }
        }
        return true
    }

    /** 对配置文本做 [fix] 的修改（纯函数）。 */
    fun edit(text: String, fix: Fix): String {
        val lines = text.split('\n').toMutableList()
        for (key in fix.commentOut) {
            for (i in lines.indices) if (isKey(lines[i], key)) lines[i] = "#" + lines[i] + "  # antty: disabled under proot"
        }
        for (key in fix.ensure) {
            if (lines.any { isKey(it, key) }) continue
            val header = fix.section?.let { s -> lines.indexOfFirst { it.trim() == "[$s]" } } ?: -1
            val line = "$key  # antty: added for proot"
            if (header >= 0) lines.add(header + 1, line) else if (fix.section == null) lines.add(line) else continue
        }
        return lines.joinToString("\n")
    }

    /** 这一行是不是没注释掉的 [key]（`Key`、`Key = 值`）。 */
    private fun isKey(line: String, key: String): Boolean {
        val t = line.trim()
        if (!t.startsWith(key)) return false
        val rest = t.substring(key.length)
        return rest.isEmpty() || rest[0] == ' ' || rest[0] == '\t' || rest[0] == '='
    }

    private fun exists(rootfs: Path, path: String): Boolean =
        runCatching { Files.exists(RootPath.resolve(rootfs, path), NOFOLLOW_LINKS) }.getOrDefault(false)

    private const val MAX_CONFIG = 1L shl 20
}
