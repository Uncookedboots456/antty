package dev.antty.ssh

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** 一台 SSH 主机。[keyId] 为 null 时用密码登录（密码不保存，每次连接时问）。 */
@Serializable
data class SshHost(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String,
    val keyId: String? = null,
) {
    /** `user@host` 或 `user@host:port` */
    val address: String get() = "$user@$host" + if (port == 22) "" else ":$port"
}

/** 一把私钥的公开信息；私钥本体加密后单独存一个文件 */
@Serializable
data class SshKeyInfo(
    val id: String,
    val name: String,
    val algorithm: String,
    val publicKey: String,
    val fingerprint: String,
    val createdAt: Long,
)

/** 记住的主机公钥（相当于 known_hosts 的一行） */
@Serializable
data class KnownHost(
    /** `host` 或 `[host]:port`（和 OpenSSH 的写法一样） */
    val hostPort: String,
    val algorithm: String,
    val fingerprint: String,
    val openssh: String,
    val addedAt: Long,
)

/** 加密 / 解密私钥的办法；App 里是 Android Keystore（[KeystoreCipher]），测试里换成假的 */
interface KeyCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(sealed: ByteArray): ByteArray
}

/** 服务器给出的主机公钥和已知的比 */
enum class HostKeyStatus { KNOWN, NEW, CHANGED }

/**
 * SSH 的主机、密钥、已知主机。都在 App 私有目录 `files/private/ssh/`，**不绑进任何环境**（环境里的 Agent 读不到）：
 * hosts.json、keys.json（公开信息）、keys/<id>.key（Keystore 加密的私钥）、known_hosts.json。
 * 写文件都是先写临时文件再改名。线程安全（一把锁）。
 */
class SshStore(private val dir: File, private val cipher: KeyCipher, private val clock: () -> Long = System::currentTimeMillis) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val lock = Any()
    private val _version = MutableStateFlow(0)
    /** 任何东西变了就加一（界面据此重画） */
    val version: StateFlow<Int> = _version

    private fun file(name: String) = File(dir, name)
    private fun keyFile(id: String) = File(File(dir, "keys"), "$id.key")

    private fun <T> read(name: String, s: kotlinx.serialization.KSerializer<T>): List<T> {
        val f = file(name)
        if (!f.isFile) return emptyList()
        return runCatching { json.decodeFromString(ListSerializer(s), f.readText()) }.getOrDefault(emptyList())
    }

    private fun write(f: File, bytes: ByteArray) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, ".${f.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            tmp.delete()
            error("rename failed: $f")
        }
    }

    private fun <T> save(name: String, s: kotlinx.serialization.KSerializer<T>, items: List<T>) {
        write(file(name), json.encodeToString(ListSerializer(s), items).toByteArray())
        _version.value++
    }

    // ---------- 主机 ----------

    fun hosts(): List<SshHost> = synchronized(lock) { read(HOSTS, SshHost.serializer()) }

    fun host(id: String): SshHost? = hosts().firstOrNull { it.id == id }

    /** 新增或按 id 替换 */
    fun saveHost(h: SshHost): Unit = synchronized(lock) {
        val list = read(HOSTS, SshHost.serializer()).toMutableList()
        val i = list.indexOfFirst { it.id == h.id }
        if (i >= 0) list[i] = h else list += h
        save(HOSTS, SshHost.serializer(), list)
    }

    fun deleteHost(id: String): Unit = synchronized(lock) {
        save(HOSTS, SshHost.serializer(), read(HOSTS, SshHost.serializer()).filter { it.id != id })
    }

    // ---------- 密钥 ----------

    fun keys(): List<SshKeyInfo> = synchronized(lock) { read(KEYS, SshKeyInfo.serializer()) }

    /** 存一把新密钥：[privateOpenssh] 加密后落盘，返回它的公开信息 */
    fun addKey(name: String, privateOpenssh: String, publicKey: String, algorithm: String, fingerprint: String): SshKeyInfo = synchronized(lock) {
        val info = SshKeyInfo(newId(), name, algorithm, publicKey.trim(), fingerprint, clock())
        write(keyFile(info.id), cipher.encrypt(privateOpenssh.toByteArray()))
        save(KEYS, SshKeyInfo.serializer(), read(KEYS, SshKeyInfo.serializer()) + info)
        info
    }

    fun renameKey(id: String, name: String): Unit = synchronized(lock) {
        save(KEYS, SshKeyInfo.serializer(), read(KEYS, SshKeyInfo.serializer()).map { if (it.id == id) it.copy(name = name) else it })
    }

    /** 删密钥；用着它的主机改回密码登录 */
    fun deleteKey(id: String): Unit = synchronized(lock) {
        keyFile(id).delete()
        save(KEYS, SshKeyInfo.serializer(), read(KEYS, SshKeyInfo.serializer()).filter { it.id != id })
        val hosts = read(HOSTS, SshHost.serializer())
        if (hosts.any { it.keyId == id }) save(HOSTS, SshHost.serializer(), hosts.map { if (it.keyId == id) it.copy(keyId = null) else it })
    }

    /** 解开的私钥；没有或解不开返回 null */
    fun privateKey(id: String): String? = synchronized(lock) {
        val f = keyFile(id)
        if (!f.isFile) return null
        runCatching { String(cipher.decrypt(f.readBytes())) }.getOrNull()
    }

    // ---------- 已知主机 ----------

    fun knownHosts(): List<KnownHost> = synchronized(lock) { read(KNOWN, KnownHost.serializer()) }

    fun check(host: String, port: Int, openssh: String): HostKeyStatus {
        val k = knownHosts().firstOrNull { it.hostPort == hostPort(host, port) } ?: return HostKeyStatus.NEW
        return if (sameKey(k.openssh, openssh)) HostKeyStatus.KNOWN else HostKeyStatus.CHANGED
    }

    /** 记住（或换成）这台主机的公钥 */
    fun trust(host: String, port: Int, algorithm: String, fingerprint: String, openssh: String): Unit = synchronized(lock) {
        val hp = hostPort(host, port)
        val list = read(KNOWN, KnownHost.serializer()).filter { it.hostPort != hp } + KnownHost(hp, algorithm, fingerprint, openssh.trim(), clock())
        save(KNOWN, KnownHost.serializer(), list)
    }

    fun forget(hostPort: String): Unit = synchronized(lock) {
        save(KNOWN, KnownHost.serializer(), read(KNOWN, KnownHost.serializer()).filter { it.hostPort != hostPort })
    }

    fun newId(): String = UUID.randomUUID().toString().take(8)

    companion object {
        private const val HOSTS = "hosts.json"
        private const val KEYS = "keys.json"
        private const val KNOWN = "known_hosts.json"

        /** 和 OpenSSH known_hosts 的写法一致：22 端口只写主机名（小写），其他写 `[host]:port` */
        fun hostPort(host: String, port: Int): String {
            val h = host.trim().lowercase()
            return if (port == 22) h else "[$h]:$port"
        }

        /** 只比算法和公钥本体（忽略注释） */
        fun sameKey(a: String, b: String): Boolean =
            a.trim().split(Regex("\\s+")).take(2) == b.trim().split(Regex("\\s+")).take(2)

        /** 界面上显示的短算法名：ssh-ed25519 → ed25519，ecdsa-sha2-nistp256 → ecdsa-p256，sk-ssh-ed25519@openssh.com → ed25519-sk */
        fun shortAlgorithm(algorithm: String): String {
            val a = algorithm.substringBefore('@')
            return when {
                a.startsWith("ecdsa-sha2-nist") -> "ecdsa-" + a.removePrefix("ecdsa-sha2-nist")
                a.startsWith("sk-ecdsa-sha2-nist") -> "ecdsa-" + a.removePrefix("sk-ecdsa-sha2-nist") + "-sk"
                a.startsWith("sk-ssh-") -> a.removePrefix("sk-ssh-") + "-sk"
                else -> a.removePrefix("ssh-")
            }
        }

        /** 看起来是公钥而不是私钥（OpenSSH 一行公钥、PEM / RFC 4716 公钥） */
        fun looksLikePublicKey(text: String): Boolean {
            val t = text.trim()
            if (t.contains("PRIVATE KEY") || t.startsWith("PuTTY-User-Key-File-")) return false
            if (t.startsWith("-----BEGIN PUBLIC KEY-----") || t.startsWith("---- BEGIN SSH2 PUBLIC KEY ----")) return true
            val parts = t.lineSequence().first().trim().split(Regex("\\s+"))
            return parts.size >= 2 && parts[1].startsWith("AAAA") &&
                (parts[0].startsWith("ssh-") || parts[0].startsWith("ecdsa-") || parts[0].startsWith("sk-"))
        }

        /** 主机名：字母数字、点、横线、下划线、冒号（IPv6），不能空、不能以横线开头 */
        fun validHost(h: String): Boolean = h.isNotEmpty() && h.length <= 253 && !h.startsWith("-") &&
            h.all { it.isLetterOrDigit() && it.code < 128 || it in ".-_:" }

        /** 用户名：不能空，不含空白和 @ */
        fun validUser(u: String): Boolean = u.isNotEmpty() && u.length <= 64 && u.none { it.isWhitespace() || it == '@' }
    }
}
