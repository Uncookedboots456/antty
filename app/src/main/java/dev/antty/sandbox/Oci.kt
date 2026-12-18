package dev.antty.sandbox

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * 从容器镜像仓库匿名拉一个镜像当根文件系统（architecture.md 1.5「OCI 镜像」）。
 *
 * 按 Registry HTTP API v2：先拿清单（多架构的 index / manifest list 里选 linux/arm64），401 时按 WWW-Authenticate
 * 去 token 端点要匿名令牌（Docker Hub 就是这样）；清单、配置、每一层都按摘要核对（摘要就是内容的 SHA-256），
 * 对不上就失败；各层按顺序解开并处理 whiteout（[TarExtract] 的 layer 模式）。
 *
 * 网络经 [Http] 接口，单元测试里换成假的；只用 java.nio / java.net 和 kotlinx.serialization，可以在 JVM 上测。
 */
class Oci(private val http: Http, private val tmpDir: File, private val checkCancel: () -> Unit = {}) {

    /** 镜像名拆开：`ubuntu:24.04` → registry-1.docker.io / library/ubuntu / 24.04。 */
    data class Reference(val registry: String, val repository: String, val tag: String?, val digest: String?) {
        /** 写进 env.json 的名字（用户能看懂的那种）。 */
        val display: String get() {
            val host = if (registry == DOCKER_HUB) "" else "$registry/"
            val repo = if (registry == DOCKER_HUB) repository.removePrefix("library/") else repository
            return host + repo + (tag?.let { ":$it" } ?: "") + (digest?.let { "@$it" } ?: "")
        }
    }

    /** 失败的原因：[code] 是机器码（界面按它查资源），[detail] 是英文细节（日志、界面上的小字）。 */
    class Failure(val code: String, val detail: String) : IOException("$code: $detail")

    /** 网络：只要 GET。返回的 [Response] 用完要关。 */
    fun interface Http {
        fun get(url: String, headers: Map<String, String>): Response
    }

    /** [headers] 的键都是小写。 */
    class Response(val code: Int, val headers: Map<String, String>, val body: InputStream) : Closeable {
        override fun close() = body.close()
    }

    /** 进度：[stage] 是 resolve（拿清单）/ download（第 [layer] 层，已下 [bytes]，共 [total]）/ extract。 */
    data class Progress(val stage: String, val layer: Int = 0, val layers: Int = 0, val bytes: Long = 0, val total: Long = 0)

    /** 拉完的结果：[digest] 是按名字拿到的第一份清单的摘要（多架构时是 index 的），[manifestDigest] 是 arm64 那份的。 */
    data class Result(val reference: Reference, val digest: String, val manifestDigest: String, val layers: Int)

    private var token: String? = null

    /** 把 [ref] 拉下来解到 [into]（一个空目录）。 */
    fun pull(ref: Reference, into: Path, onProgress: (Progress) -> Unit = {}): Result {
        onProgress(Progress(STAGE_RESOLVE))
        val first = fetchManifest(ref, ref.digest ?: ref.tag ?: "latest")
        ref.digest?.let { if (first.digest != it) throw Failure(DIGEST_MISMATCH, "manifest ${first.digest} != $it") }
        val manifest = if (isIndex(first.mediaType, first.json)) {
            val chosen = selectArm64(first.json)
            fetchManifest(ref, chosen).also { if (it.digest != chosen) throw Failure(DIGEST_MISMATCH, "manifest ${it.digest} != $chosen") }
        } else first
        if (isIndex(manifest.mediaType, manifest.json)) throw Failure(BAD_MANIFEST, "nested index")
        val schema = manifest.json["schemaVersion"]?.jsonPrimitive?.contentOrNull
        if (schema != "2") throw Failure(UNSUPPORTED, "manifest schema $schema")

        // 配置里的架构要是 arm64：单架构的镜像没有 index，只能看这里
        val configDigest = manifest.json["config"]?.jsonObject?.get("digest")?.jsonPrimitive?.contentOrNull
            ?: throw Failure(BAD_MANIFEST, "no config")
        val config = parse(String(fetchSmallBlob(ref, configDigest), Charsets.UTF_8))
        val arch = config["architecture"]?.jsonPrimitive?.contentOrNull
        val os = config["os"]?.jsonPrimitive?.contentOrNull
        if (arch != "arm64" || (os != null && os != "linux")) throw Failure(NO_ARM64, "image is $os/$arch")

        val layers = (manifest.json["layers"] as? JsonArray ?: throw Failure(BAD_MANIFEST, "no layers")).map { it.jsonObject }
        if (layers.isEmpty()) throw Failure(BAD_MANIFEST, "no layers")
        Files.createDirectories(into)
        layers.forEachIndexed { i, layer ->
            val digest = layer["digest"]?.jsonPrimitive?.contentOrNull ?: throw Failure(BAD_MANIFEST, "layer without digest")
            val size = layer["size"]?.jsonPrimitive?.longOrNull ?: 0L
            val mediaType = layer["mediaType"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if ("zstd" in mediaType) throw Failure(UNSUPPORTED, "zstd layer ($mediaType)")
            if ("foreign" in mediaType || "nondistributable" in mediaType) throw Failure(UNSUPPORTED, "foreign layer ($mediaType)")
            val file = File(tmpDir, "oci-layer-${digest.substringAfter(':').take(16)}.part")
            try {
                download(ref, digest, size, file) { n -> onProgress(Progress(STAGE_DOWNLOAD, i + 1, layers.size, n, size)) }
                onProgress(Progress(STAGE_EXTRACT, i + 1, layers.size))
                applyLayer(file.toPath(), into)
            } finally {
                file.delete()
            }
        }
        return Result(ref, first.digest, manifest.digest, layers.size)
    }

    /** 解一层（gzip 或不压缩的 tar），处理 whiteout。 */
    fun applyLayer(file: Path, into: Path) {
        val head = ByteArray(512)
        val n = Files.newInputStream(file).use { s -> var t = 0; while (t < head.size) { val r = s.read(head, t, head.size - t); if (r <= 0) break; t += r }; t }
        // 空层（0 字节）也合法：什么也不做
        if (n == 0) return
        val compression = try {
            RootfsArchive.detect(head, n)
        } catch (e: RootfsArchive.UnsupportedFormat) {
            throw Failure(UNSUPPORTED, "layer format ${e.kind}")
        }
        val raw = BufferedInputStream(Files.newInputStream(file), 1 shl 16)
        TarArchiveInputStream(RootfsArchive.decompress(raw, compression)).use { tar ->
            TarExtract(into, layer = true).all(tar) { c -> if (c % 500 == 0) checkCancel() }
        }
    }

    private class Manifest(val digest: String, val mediaType: String?, val json: JsonObject)

    private fun fetchManifest(ref: Reference, reference: String): Manifest {
        val url = "https://${ref.registry}/v2/${ref.repository}/manifests/$reference"
        request(url, mapOf("Accept" to MANIFEST_TYPES.joinToString(", ")), ref).use { r ->
            val bytes = readLimited(r.body, MAX_MANIFEST)
            val digest = "sha256:" + RootfsArchive.hex(MessageDigest.getInstance("SHA-256").digest(bytes))
            // 按摘要拿的必须对得上；按标签拿的，服务器给的 Docker-Content-Digest 也要对得上（防中途被换）
            if (reference.startsWith("sha256:") && digest != reference) throw Failure(DIGEST_MISMATCH, "manifest $digest != $reference")
            r.headers["docker-content-digest"]?.let { if (it.startsWith("sha256:") && it != digest) throw Failure(DIGEST_MISMATCH, "manifest $digest != $it") }
            val json = parse(String(bytes, Charsets.UTF_8))
            return Manifest(digest, r.headers["content-type"]?.substringBefore(';')?.trim(), json)
        }
    }

    private fun fetchSmallBlob(ref: Reference, digest: String): ByteArray {
        requireSha256(digest)
        request(blobUrl(ref, digest), emptyMap(), ref).use { r ->
            val bytes = readLimited(r.body, MAX_MANIFEST)
            val got = "sha256:" + RootfsArchive.hex(MessageDigest.getInstance("SHA-256").digest(bytes))
            if (got != digest) throw Failure(DIGEST_MISMATCH, "blob $got != $digest")
            return bytes
        }
    }

    /** 下载一层到 [file]，边下边算摘要；对不上就删掉文件并失败。 */
    private fun download(ref: Reference, digest: String, size: Long, file: File, onBytes: (Long) -> Unit) {
        requireSha256(digest)
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        request(blobUrl(ref, digest), emptyMap(), ref).use { r ->
            file.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                var last = 0L
                while (true) {
                    val n = r.body.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                    out.write(buf, 0, n)
                    total += n
                    if (size > 0 && total > size) throw Failure(DIGEST_MISMATCH, "layer $digest is larger than $size bytes")
                    if (total - last >= 256 * 1024) { last = total; onBytes(total); checkCancel() }
                }
            }
        }
        onBytes(total)
        val got = "sha256:" + RootfsArchive.hex(md.digest())
        if (got != digest) {
            file.delete()
            throw Failure(DIGEST_MISMATCH, "layer $got != $digest")
        }
    }

    private fun blobUrl(ref: Reference, digest: String) = "https://${ref.registry}/v2/${ref.repository}/blobs/$digest"

    /** 发请求；401 时按 WWW-Authenticate 拿匿名令牌再试一次。非 2xx 抛 [Failure]。 */
    private fun request(url: String, headers: Map<String, String>, ref: Reference): Response {
        var r = http.get(url, withAuth(headers))
        if (r.code == 401) {
            val challenge = r.headers["www-authenticate"]
            r.close()
            token = challenge?.let { fetchToken(it, ref) } ?: throw Failure(UNAUTHORIZED, "401 without a bearer challenge")
            r = http.get(url, withAuth(headers))
        }
        if (r.code in 200..299) return r
        r.close()
        throw when (r.code) {
            401, 403 -> Failure(UNAUTHORIZED, "HTTP ${r.code} for $url")
            404 -> Failure(NOT_FOUND, "HTTP 404 for $url")
            429 -> Failure(RATE_LIMITED, "HTTP 429 for $url")
            else -> Failure(HTTP, "HTTP ${r.code} for $url")
        }
    }

    private fun withAuth(headers: Map<String, String>): Map<String, String> =
        token?.let { headers + ("Authorization" to "Bearer $it") } ?: headers

    private fun fetchToken(challenge: String, ref: Reference): String {
        val params = parseChallenge(challenge) ?: throw Failure(UNAUTHORIZED, "unsupported challenge: $challenge")
        val realm = params["realm"] ?: throw Failure(UNAUTHORIZED, "no realm in challenge")
        if (!realm.startsWith("https://")) throw Failure(UNAUTHORIZED, "token realm is not https: $realm")
        val query = buildList {
            params["service"]?.let { add("service=" + enc(it)) }
            add("scope=" + enc(params["scope"] ?: "repository:${ref.repository}:pull"))
        }.joinToString("&")
        val url = realm + (if ('?' in realm) "&" else "?") + query
        val r = http.get(url, emptyMap())
        r.use {
            if (r.code !in 200..299) throw Failure(UNAUTHORIZED, "token endpoint returned HTTP ${r.code}")
            val json = parse(String(readLimited(r.body, MAX_MANIFEST), Charsets.UTF_8))
            return (json["token"] ?: json["access_token"])?.jsonPrimitive?.contentOrNull
                ?: throw Failure(UNAUTHORIZED, "no token in response")
        }
    }

    companion object {
        const val DOCKER_HUB = "registry-1.docker.io"

        const val STAGE_RESOLVE = "resolve"
        const val STAGE_DOWNLOAD = "download"
        const val STAGE_EXTRACT = "extract"

        // 失败的机器码
        const val BAD_REFERENCE = "bad_reference"
        const val NOT_FOUND = "not_found"
        const val UNAUTHORIZED = "unauthorized"
        const val RATE_LIMITED = "rate_limited"
        const val NO_ARM64 = "no_arm64"
        const val DIGEST_MISMATCH = "digest_mismatch"
        const val UNSUPPORTED = "unsupported"
        const val BAD_MANIFEST = "bad_manifest"
        const val HTTP = "http"

        private const val MAX_MANIFEST = 4 * 1024 * 1024

        val MANIFEST_TYPES = listOf(
            "application/vnd.oci.image.index.v1+json",
            "application/vnd.docker.distribution.manifest.list.v2+json",
            "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.docker.distribution.manifest.v2+json",
        )

        private val json = Json { ignoreUnknownKeys = true }

        private fun parse(text: String): JsonObject =
            runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse { throw Failure(BAD_MANIFEST, "not a JSON object") }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        private fun requireSha256(digest: String) {
            if (!DIGEST.matches(digest)) throw Failure(UNSUPPORTED, "digest algorithm: $digest")
        }

        private val DIGEST = Regex("sha256:[a-f0-9]{64}")
        private val REPO_PART = Regex("[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*")
        private val TAG = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
        private val HOST = Regex("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?(?::[0-9]+)?")

        /**
         * 拆镜像名（和 docker pull 的写法一样）：`ubuntu`、`ubuntu:24.04`、`user/repo:tag`、`ghcr.io/o/r:tag`、`name@sha256:…`。
         * 第一段带 `.` 或 `:`、或者是 localhost 才算仓库地址，否则是 Docker Hub；Docker Hub 的单段名字前面补 library/。
         * 不合法时抛 [Failure]（[BAD_REFERENCE]）。
         */
        fun parseReference(input: String): Reference {
            val s = input.trim()
            if (s.isEmpty() || s.length > 512 || s.any { it.isWhitespace() }) throw Failure(BAD_REFERENCE, input)
            var rest = s
            var digest: String? = null
            if ('@' in rest) {
                digest = rest.substringAfter('@')
                rest = rest.substringBefore('@')
                if (!DIGEST.matches(digest)) throw Failure(BAD_REFERENCE, input)
            }
            var tag: String? = null
            val lastSlash = rest.lastIndexOf('/')
            val colon = rest.lastIndexOf(':')
            if (colon > lastSlash) {
                tag = rest.substring(colon + 1)
                rest = rest.substring(0, colon)
                if (!TAG.matches(tag)) throw Failure(BAD_REFERENCE, input)
            }
            val parts = rest.split('/')
            val first = parts[0]
            val hasHost = parts.size > 1 && ('.' in first || ':' in first || first == "localhost")
            var registry = if (hasHost) first else DOCKER_HUB
            if (hasHost && !HOST.matches(first)) throw Failure(BAD_REFERENCE, input)
            if (registry == "docker.io" || registry == "index.docker.io") registry = DOCKER_HUB
            val repoParts = if (hasHost) parts.drop(1) else parts
            if (repoParts.isEmpty() || repoParts.any { !REPO_PART.matches(it) }) throw Failure(BAD_REFERENCE, input)
            val repo = if (registry == DOCKER_HUB && repoParts.size == 1) "library/${repoParts[0]}" else repoParts.joinToString("/")
            return Reference(registry, repo, if (tag == null && digest == null) "latest" else tag, digest)
        }

        fun isIndex(mediaType: String?, json: JsonObject): Boolean {
            val type = json["mediaType"]?.jsonPrimitive?.contentOrNull ?: mediaType
            return type == MANIFEST_TYPES[0] || type == MANIFEST_TYPES[1] || (type == null && json["manifests"] is JsonArray)
        }

        /** 多架构清单里选 linux/arm64（variant 是 v8 或没写），返回它的摘要；没有时抛 [NO_ARM64] 并列出有哪些。 */
        fun selectArm64(index: JsonObject): String {
            val list = (index["manifests"] as? JsonArray ?: throw Failure(BAD_MANIFEST, "index without manifests")).map { it.jsonObject }
            fun field(m: JsonObject, k: String) = m["platform"]?.jsonObject?.get(k)?.jsonPrimitive?.contentOrNull
            val arm = list.filter { field(it, "os") == "linux" && field(it, "architecture") == "arm64" }
            val chosen = arm.firstOrNull { field(it, "variant") == "v8" } ?: arm.firstOrNull { field(it, "variant") == null } ?: arm.firstOrNull()
            if (chosen == null) {
                val have = list.mapNotNull { m -> field(m, "architecture")?.let { a -> listOfNotNull(field(m, "os"), a, field(m, "variant")).joinToString("/") } }
                    .filter { "unknown" !in it }.distinct()
                throw Failure(NO_ARM64, "available: ${have.joinToString()}")
            }
            return chosen["digest"]?.jsonPrimitive?.contentOrNull?.also { requireSha256(it) } ?: throw Failure(BAD_MANIFEST, "manifest without digest")
        }

        /** 拆 `Bearer realm="…",service="…",scope="…"`；不是 Bearer 返回 null。 */
        fun parseChallenge(header: String): Map<String, String>? {
            val h = header.trim()
            if (!h.startsWith("Bearer ", ignoreCase = true)) return null
            val out = LinkedHashMap<String, String>()
            Regex("([A-Za-z]+)=\"([^\"]*)\"").findAll(h.substring(7)).forEach { out[it.groupValues[1].lowercase()] = it.groupValues[2] }
            return out
        }

        private fun readLimited(input: InputStream, limit: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > limit) throw Failure(BAD_MANIFEST, "response larger than $limit bytes")
            }
            return out.toByteArray()
        }
    }
}

/**
 * [Oci.Http] 的实现（HttpURLConnection）：只走 https；重定向自己跟（最多 5 次），换了主机就不带 Authorization
 * （Docker Hub 的层会重定向到 CDN 的签名地址，带着令牌去会被拒）。
 */
class UrlHttp(private val userAgent: String = "antty") : Oci.Http {
    override fun get(url: String, headers: Map<String, String>): Oci.Response {
        var current = url
        var hdrs = headers
        repeat(6) {
            val u = URL(current)
            if (u.protocol != "https") throw Oci.Failure(Oci.HTTP, "refusing non-https URL: $current")
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 30_000
            c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", userAgent)
            hdrs.forEach { (k, v) -> c.setRequestProperty(k, v) }
            val code = c.responseCode
            if (code in 300..399 && code != 304) {
                val location = c.getHeaderField("Location") ?: throw Oci.Failure(Oci.HTTP, "redirect without Location")
                c.disconnect()
                val next = URI(current).resolve(location).toString()
                if (URL(next).host != u.host) hdrs = hdrs.filterKeys { !it.equals("Authorization", ignoreCase = true) }
                current = next
                return@repeat
            }
            val h = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.joinToString(", ") }
            val body = if (code >= 400) (c.errorStream ?: java.io.ByteArrayInputStream(ByteArray(0))) else c.inputStream
            return Oci.Response(code, h, object : java.io.FilterInputStream(body) {
                override fun close() { runCatching { super.close() }; c.disconnect() }
            })
        }
        throw Oci.Failure(Oci.HTTP, "too many redirects")
    }
}
