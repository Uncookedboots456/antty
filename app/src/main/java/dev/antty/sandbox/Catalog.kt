package dev.antty.sandbox

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * 签名的发行版目录（architecture.md 1.5「目录」）：一份 distros.json 列出各发行版 aarch64 rootfs 的下载地址、大小、SHA-256、格式、
 * 要剥几层目录、包管理器，旁边的 .minisig 是 minisign 签名，受信公钥钉在 [TRUSTED_KEYS]（私钥在仓库外，见 tools/distros/README.md）。
 *
 * 取目录：先从 [REMOTE_URL] 取（GitHub Releases），签名对不上或取不到就用 APK 里 assets/catalog/ 的签名副本；
 * 两份都验过时取 [Doc.serial] 大的（防止有人把旧目录塞回来；serial 由人手动递增，见 build-catalog.py bump）。
 *
 * 换钥：APK 里钉当前一把 [PUBLIC_KEY] 和可选的下一把 [NEXT_KEY]；内置副本（由受信钥签）还可以用 [Doc.nextKey] 预告下一把，
 * 验网上那份时也认它——这样只带老钥的旧版 App，只要内置副本预告过，也能接受换钥之后的新目录。网上那份自己的 nextKey 不算数
 * （它的可信来源只能是 APK 里的东西）。步骤见 tools/distros/README.md「换钥」。下载 rootfs 后核对大小和 SHA-256，再走和导入一样的安装流程。
 * 目录本身可信，但里面的发行版不是 antty 做的：和 OCI 镜像不同的是下载地址和摘要被签名钉死了。
 *
 * 文件名 distros.json 和 assets/distros.json（适配器数据，[Distros]）不是一回事：这份在 assets/catalog/ 下。
 */
object Catalog {
    /** 当前的 minisign 公钥（RW 开头的 base64）；指纹见 tools/distros/README.md。 */
    const val PUBLIC_KEY = "RWSviCSvn1Mulq2IKjwXfE5w35QKk1oqroAC77pamcrqsIEa9eYqqcj8"
    /** 下一把公钥（换钥期间填，平时 null）。 */
    val NEXT_KEY: String? = null
    /** APK 钉住的受信公钥：用其中任何一把签的目录都接受。 */
    val TRUSTED_KEYS: List<String> = listOfNotNull(PUBLIC_KEY, NEXT_KEY)
    const val REMOTE_URL = "https://github.com/Uncookedboots456/antty/releases/latest/download/distros.json"
    const val REMOTE_SIG_URL = "$REMOTE_URL.minisig"
    const val ASSET_DIR = "catalog"

    private const val MAX_DOC = 256 * 1024
    private const val MAX_SIG = 4 * 1024
    private const val MAX_SIZE = 4L shl 30

    /** [nextKey]：预告的下一把公钥（换钥期间），由签这份目录的受信钥担保。 */
    @Serializable
    data class Doc(val version: Int = 1, val serial: Long = 0, val nextKey: String? = null, val distros: List<Entry> = emptyList())

    /** 一个可装的发行版。[format] 是 tar / tar.gz / tar.xz，[strip] 是解压要去掉的顶层目录层数。 */
    @Serializable
    data class Entry(
        val id: String,
        val name: String,
        val os: String,
        val version: String,
        val url: String,
        val size: Long,
        val sha256: String,
        val format: String,
        val strip: Int = 0,
        val packageManager: String? = null,
    )

    enum class From { REMOTE, BUNDLED }

    data class Loaded(val doc: Doc, val from: From, val trustedComment: String)

    /** 失败：[code] 是机器码（界面按 env_error_catalog_<code> 显示）。 */
    class Failure(val code: String, detail: String) : IOException("$code: $detail")

    const val BAD_SIGNATURE = "bad_signature"
    const val BAD_CATALOG = "bad_catalog"
    const val UNAVAILABLE = "unavailable"
    const val DIGEST_MISMATCH = "digest_mismatch"
    const val BAD_SIZE = "bad_size"

    private val json = Json { ignoreUnknownKeys = true }
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    private val FORMATS = setOf("tar", "tar.gz", "tar.xz")
    /** minisign 公钥：base64("Ed" + key id 8 + 公钥 32) = 56 个字符，开头是 RW。 */
    private val MINISIGN_KEY = Regex("RW[A-Za-z0-9+/]{54}")

    /** 验证并解析。签名不对抛 [BAD_SIGNATURE]；内容不合规（不是 https、摘要不是 64 位十六进制…）抛 [BAD_CATALOG]。 */
    fun parseSigned(data: ByteArray, signature: String, verifier: SignatureVerifier, keys: List<String> = TRUSTED_KEYS): Pair<Doc, String> {
        val trusted = when (val r = verifier.verify(keys, data, signature)) {
            is Minisign.Result.Ok -> r.trustedComment
            is Minisign.Result.Invalid -> throw Failure(BAD_SIGNATURE, r.code)
        }
        val doc = try {
            json.decodeFromString(Doc.serializer(), String(data, Charsets.UTF_8))
        } catch (e: Exception) {
            throw Failure(BAD_CATALOG, e.message ?: "parse")
        }
        if (doc.version != 1) throw Failure(BAD_CATALOG, "version ${doc.version}")
        if (doc.nextKey != null && !MINISIGN_KEY.matches(doc.nextKey)) throw Failure(BAD_CATALOG, "nextKey")
        val seen = HashSet<String>()
        for (e in doc.distros) {
            val ok = ID.matches(e.id) && seen.add(e.id) && e.name.isNotBlank() && e.name.length <= 64 &&
                e.url.startsWith("https://") && SHA256.matches(e.sha256) && e.size in 1..MAX_SIZE &&
                e.format in FORMATS && e.strip in 0..3
            if (!ok) throw Failure(BAD_CATALOG, "entry ${e.id}")
        }
        return doc to trusted
    }

    /**
     * 取目录：网上那份和内置副本里验得过的取 serial 大的（网上那份 serial 比内置的小 = 回滚，不用）。
     * [bundled] 读 assets（返回 数据 to 签名，读不到返回 null）。内置副本只认 [keys]；网上那份另外认内置副本预告的 [Doc.nextKey]。
     * 两份都不行抛 [UNAVAILABLE]（网上那份的失败原因记在细节里）。
     */
    fun load(
        http: Oci.Http, bundled: () -> Pair<ByteArray, String>?, verifier: SignatureVerifier = Minisign,
        keys: List<String> = TRUSTED_KEYS,
    ): Loaded {
        val local = runCatching {
            val (data, sig) = bundled() ?: throw Failure(UNAVAILABLE, "no bundled catalog")
            parseSigned(data, sig, verifier, keys).let { Loaded(it.first, From.BUNDLED, it.second) }
        }
        val l = local.getOrNull()
        val remoteKeys = (keys + listOfNotNull(l?.doc?.nextKey)).distinct()
        val remote = runCatching {
            val data = fetch(http, REMOTE_URL, MAX_DOC)
            val sig = String(fetch(http, REMOTE_SIG_URL, MAX_SIG), Charsets.UTF_8)
            parseSigned(data, sig, verifier, remoteKeys).let { Loaded(it.first, From.REMOTE, it.second) }
        }
        val r = remote.getOrNull()
        return when {
            r != null && (l == null || r.doc.serial >= l.doc.serial) -> r
            l != null -> l
            else -> throw Failure(UNAVAILABLE, "remote: ${remote.exceptionOrNull()?.message}; bundled: ${local.exceptionOrNull()?.message}")
        }
    }

    private fun fetch(http: Oci.Http, url: String, max: Int): ByteArray =
        http.get(url, emptyMap()).use { r ->
            if (r.code != 200) throw Failure(UNAVAILABLE, "HTTP ${r.code}")
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = r.body.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > max) throw Failure(BAD_CATALOG, "too large")
            }
            out.toByteArray()
        }

    /** 下载 [e] 的流：超过目录里写的大小就报错（防止被换成无限长的内容），读完再核对 [RootfsArchive.Info] 里的大小和摘要用 [verify]。 */
    fun bounded(e: Entry, body: InputStream): InputStream = object : InputStream() {
        private var left = e.size
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = body.read(b, off, len)
            if (n > 0) {
                left -= n
                if (left < 0) throw Failure(BAD_SIZE, "more than ${e.size} bytes")
            }
            return n
        }
        override fun close() = body.close()
    }

    /** 装之前核对：[info] 是 [RootfsArchive.inspect] 对下载副本的结果。 */
    fun verify(e: Entry, info: RootfsArchive.Info) = verify(e, RootfsArchive.Copied(info.sha256, info.size))

    /** 下载完、解析之前核对（[RootfsArchive.copyAndHash] 的结果）：先验后解析。 */
    fun verify(e: Entry, copied: RootfsArchive.Copied) {
        if (copied.size != e.size) throw Failure(BAD_SIZE, "${copied.size} != ${e.size}")
        if (!copied.sha256.equals(e.sha256, ignoreCase = true)) throw Failure(DIGEST_MISMATCH, copied.sha256)
    }
}
