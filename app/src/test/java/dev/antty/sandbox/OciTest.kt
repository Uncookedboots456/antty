package dev.antty.sandbox

import dev.antty.sandbox.TestTars.D
import dev.antty.sandbox.TestTars.F
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class OciTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun parsesReferences() {
        fun p(s: String) = Oci.parseReference(s)
        assertEquals(Oci.Reference(Oci.DOCKER_HUB, "library/ubuntu", "24.04", null), p("ubuntu:24.04"))
        assertEquals(Oci.Reference(Oci.DOCKER_HUB, "library/alpine", "latest", null), p("alpine"))
        assertEquals(Oci.Reference(Oci.DOCKER_HUB, "user/repo", "v1", null), p("user/repo:v1"))
        assertEquals(Oci.Reference(Oci.DOCKER_HUB, "library/debian", "13", null), p("docker.io/debian:13"))
        assertEquals(Oci.Reference("ghcr.io", "owner/img", "edge", null), p("ghcr.io/owner/img:edge"))
        assertEquals(Oci.Reference("localhost:5000", "x", "latest", null), p("localhost:5000/x"))
        val d = "sha256:" + "a".repeat(64)
        assertEquals(Oci.Reference(Oci.DOCKER_HUB, "library/ubuntu", null, d), p("ubuntu@$d"))
        assertEquals("ubuntu:24.04", p("ubuntu:24.04").display)
        assertEquals("ghcr.io/owner/img:edge", p("ghcr.io/owner/img:edge").display)
        for (bad in listOf("", "Ubuntu", "ubuntu:", "a b", "ubuntu@sha256:xyz", "../x", "ubuntu:-bad")) {
            try { p(bad); fail("$bad should be rejected") } catch (e: Oci.Failure) { assertEquals(Oci.BAD_REFERENCE, e.code) }
        }
    }

    @Test fun challenge() {
        val c = Oci.parseChallenge("Bearer realm=\"https://auth.docker.io/token\",service=\"registry.docker.io\",scope=\"repository:library/ubuntu:pull\"")!!
        assertEquals("https://auth.docker.io/token", c["realm"])
        assertEquals("registry.docker.io", c["service"])
        assertEquals("repository:library/ubuntu:pull", c["scope"])
        assertNull(Oci.parseChallenge("Basic realm=\"x\""))
    }

    // ---------- 假的仓库 ----------

    private class Registry {
        val blobs = HashMap<String, ByteArray>()
        val manifests = HashMap<String, Pair<String, ByteArray>>()
        val requests = ArrayList<Pair<String, Map<String, String>>>()
        var requireToken = true

        fun digest(b: ByteArray) = "sha256:" + TestTars.sha256(b)
        fun blob(b: ByteArray): String = digest(b).also { blobs[it] = b }

        val http = Oci.Http { url, headers ->
            requests += url to headers
            val auth = headers["Authorization"]
            when {
                url.startsWith("https://auth.example/token") -> resp(200, """{"token":"T0K"}""".toByteArray())
                requireToken && auth != "Bearer T0K" ->
                    Oci.Response(401, mapOf("www-authenticate" to "Bearer realm=\"https://auth.example/token\",service=\"reg\",scope=\"repository:library/ubuntu:pull\""), ByteArray(0).inputStream())
                "/manifests/" in url -> manifests[url.substringAfter("/manifests/")]?.let { (type, b) ->
                    Oci.Response(200, mapOf("content-type" to type), b.inputStream())
                } ?: resp(404, ByteArray(0))
                "/blobs/" in url -> blobs[url.substringAfter("/blobs/")]?.let { resp(200, it) } ?: resp(404, ByteArray(0))
                else -> resp(404, ByteArray(0))
            }
        }

        private fun resp(code: Int, b: ByteArray) = Oci.Response(code, emptyMap(), b.inputStream())

        /** 两层的 arm64 镜像（第二层删掉第一层的一个文件），外加一个 amd64 的，用 index 包起来，挂在标签 [tag] 上。 */
        fun image(tag: String, arch: String = "arm64", layers: List<ByteArray> = defaultLayers()): String {
            val config = """{"architecture":"$arch","os":"linux","rootfs":{"type":"layers"}}""".toByteArray()
            val cfg = blob(config)
            val layerJson = layers.joinToString(",") { l -> """{"mediaType":"application/vnd.oci.image.layer.v1.tar+gzip","digest":"${blob(l)}","size":${l.size}}""" }
            val manifest = """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"digest":"$cfg","size":${config.size}},"layers":[$layerJson]}""".toByteArray()
            val md = digest(manifest)
            manifests[md] = "application/vnd.oci.image.manifest.v1+json" to manifest
            val other = """{"schemaVersion":2,"config":{"digest":"$cfg"},"layers":[]}""".toByteArray()
            val od = digest(other)
            manifests[od] = "application/vnd.oci.image.manifest.v1+json" to other
            val index = """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[
                {"digest":"$od","platform":{"architecture":"amd64","os":"linux"}},
                {"digest":"$md","platform":{"architecture":"$arch","os":"linux","variant":"v8"}},
                {"digest":"$od","platform":{"architecture":"unknown","os":"unknown"}}]}""".toByteArray()
            manifests[tag] = "application/vnd.oci.image.index.v1+json" to index
            manifests[digest(index)] = "application/vnd.oci.image.index.v1+json" to index
            return digest(index)
        }

        fun defaultLayers() = listOf(
            TestTars.gzip(TestTars.miniRootfs(osRelease = "ID=ubuntu\nNAME=\"Ubuntu\"\nVERSION_ID=\"24.04\"\n").let { it }),
            TestTars.gzip(TestTars.tar(F("lib/apk/db/.wh.installed"), D("root"), F("root/hello", "hi".toByteArray()))),
        )
    }

    @Test fun pullsArm64WithTokenAndWhiteouts() {
        val reg = Registry()
        val indexDigest = reg.image("24.04")
        val into = tmp.root.toPath().resolve("rootfs")
        val oci = Oci(reg.http, tmp.newFolder("cache"))
        val stages = ArrayList<String>()
        val r = oci.pull(Oci.parseReference("ubuntu:24.04"), into) { stages += it.stage }
        assertEquals(indexDigest, r.digest)
        assertEquals(2, r.layers)
        assertEquals("hi", String(Files.readAllBytes(into.resolve("root/hello"))))
        assertFalse(Files.exists(into.resolve("lib/apk/db/installed")))
        assertEquals(ArchCheck.Result.Ok, ArchCheck.check(into))
        assertTrue(Oci.STAGE_DOWNLOAD in stages && Oci.STAGE_EXTRACT in stages)
        // 拿令牌时带上了 service 和 scope；之后的请求都带令牌
        val tokenReq = reg.requests.first { it.first.startsWith("https://auth.example/token") }.first
        assertTrue(tokenReq, "service=reg" in tokenReq && "scope=repository%3Alibrary%2Fubuntu%3Apull" in tokenReq)
        assertTrue(reg.requests.filter { "/blobs/" in it.first }.all { it.second["Authorization"] == "Bearer T0K" })
        // 临时文件删掉了
        assertEquals(0, tmp.root.resolve("cache").list()!!.size)
    }

    @Test fun pullByDigest() {
        val reg = Registry().apply { requireToken = false }
        val d = reg.image("x")
        val r = Oci(reg.http, tmp.newFolder("c")).pull(Oci.parseReference("ubuntu@$d"), tmp.root.toPath().resolve("r"))
        assertEquals(d, r.digest)
    }

    @Test fun rejectsTamperedLayer() {
        val reg = Registry().apply { requireToken = false }
        reg.image("t")
        // 把一层的内容换掉，摘要不变
        val key = reg.blobs.entries.first { it.value.size > 200 }.key
        reg.blobs[key] = TestTars.gzip(TestTars.tar(F("evil")))
        try {
            Oci(reg.http, tmp.newFolder("c")).pull(Oci.parseReference("ubuntu:t"), tmp.root.toPath().resolve("r"))
            fail("should fail")
        } catch (e: Oci.Failure) {
            assertEquals(Oci.DIGEST_MISMATCH, e.code)
        }
    }

    @Test fun rejectsImagesWithoutArm64() {
        val reg = Registry().apply { requireToken = false }
        reg.image("amd", arch = "amd64")
        try {
            Oci(reg.http, tmp.newFolder("c")).pull(Oci.parseReference("ubuntu:amd"), tmp.root.toPath().resolve("r"))
            fail("should fail")
        } catch (e: Oci.Failure) {
            assertEquals(Oci.NO_ARM64, e.code)
            assertTrue(e.detail, "linux/amd64" in e.detail)
        }
    }

    @Test fun notFound() {
        val reg = Registry().apply { requireToken = false }
        try {
            Oci(reg.http, tmp.newFolder("c")).pull(Oci.parseReference("nope:1"), tmp.root.toPath().resolve("r"))
            fail("should fail")
        } catch (e: Oci.Failure) {
            assertEquals(Oci.NOT_FOUND, e.code)
        }
    }
}
