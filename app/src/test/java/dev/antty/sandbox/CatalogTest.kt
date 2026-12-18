package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class CatalogTest {
    /** 假验证器：签名文本是 "ok:" + 数据的 hashCode 才算对（真正的 Ed25519 在 Rust 那边测）。 */
    private val verifier = SignatureVerifier { _, data, sig ->
        if (sig == sigFor(data)) Minisign.Result.Ok("trusted") else Minisign.Result.Invalid("invalid_signature")
    }

    private fun sigFor(data: ByteArray) = "ok:" + String(data).hashCode()

    private fun doc(serial: Long, vararg extra: String): ByteArray {
        val entries = listOf(entry("alpine")) + extra
        return """{"version":1,"serial":$serial,"distros":[${entries.joinToString(",")}]}""".toByteArray()
    }

    private fun entry(id: String, url: String = "https://example.org/$id.tar.gz", sha: String = "a".repeat(64), size: Long = 100, strip: Int = 0) =
        """{"id":"$id","name":"N","os":"o","version":"1","url":"$url","size":$size,"sha256":"$sha","format":"tar.gz","strip":$strip,"packageManager":"apk"}"""

    private fun resp(code: Int, body: ByteArray) = Oci.Response(code, emptyMap(), ByteArrayInputStream(body))

    private fun http(remoteDoc: ByteArray?, remoteSig: String? = remoteDoc?.let { sigFor(it) }) = Oci.Http { url, _ ->
        when {
            remoteDoc == null -> resp(404, ByteArray(0))
            url == Catalog.REMOTE_URL -> resp(200, remoteDoc)
            url == Catalog.REMOTE_SIG_URL -> resp(200, remoteSig!!.toByteArray())
            else -> resp(404, ByteArray(0))
        }
    }

    private fun bundled(serial: Long) = { doc(serial).let { it to sigFor(it) } }

    @Test fun parsesSignedCatalog() {
        val d = doc(5)
        val (parsed, trusted) = Catalog.parseSigned(d, sigFor(d), verifier)
        assertEquals("trusted", trusted)
        assertEquals("alpine", parsed.distros.single().id)
        assertEquals(5L, parsed.serial)
    }

    @Test fun rejectsTamperedContent() {
        val d = doc(5)
        val sig = sigFor(d)
        val tampered = String(d).replace("example.org", "evil.example").toByteArray()
        val e = assertThrows(Catalog.Failure::class.java) { Catalog.parseSigned(tampered, sig, verifier) }
        assertEquals(Catalog.BAD_SIGNATURE, e.code)
    }

    @Test fun rejectsBadEntriesEvenWhenSigned() {
        val bad = listOf(
            entry("x", url = "http://example.org/x.tar.gz"),
            entry("x", sha = "zz"),
            entry("x", size = 0),
            entry("x", strip = 9),
            entry("../x"),
            entry("alpine"), // 重复的 id
        )
        for (b in bad) {
            val d = doc(1, b)
            val e = assertThrows(Catalog.Failure::class.java) { Catalog.parseSigned(d, sigFor(d), verifier) }
            assertEquals(b, Catalog.BAD_CATALOG, e.code)
        }
    }

    @Test fun prefersNewerSerial() {
        assertEquals(Catalog.From.REMOTE, Catalog.load(http(doc(10)), bundled(5), verifier).from)
        assertEquals(Catalog.From.BUNDLED, Catalog.load(http(doc(3)), bundled(5), verifier).from)
    }

    @Test fun fallsBackToBundledWhenRemoteMissingOrForged() {
        assertEquals(Catalog.From.BUNDLED, Catalog.load(http(null), bundled(1), verifier).from)
        assertEquals(Catalog.From.BUNDLED, Catalog.load(http(doc(99), "ok:0"), bundled(1), verifier).from)
    }

    @Test fun failsWhenNothingVerifies() {
        val e = assertThrows(Catalog.Failure::class.java) { Catalog.load(http(null), { null }, verifier) }
        assertEquals(Catalog.UNAVAILABLE, e.code)
        val forged = { doc(1) to "ok:0" }
        assertThrows(Catalog.Failure::class.java) { Catalog.load(http(null), forged, verifier) }
    }

    @Test fun verifyChecksSizeAndDigest() {
        val e = Catalog.parseSigned(doc(1).let { it }, sigFor(doc(1)), verifier).first.distros.single()
        val info = RootfsArchive.Info("a".repeat(64), 100, RootfsArchive.Compression.GZIP, 0, 3)
        Catalog.verify(e, info)
        assertEquals(Catalog.DIGEST_MISMATCH, assertThrows(Catalog.Failure::class.java) { Catalog.verify(e, info.copy(sha256 = "b".repeat(64))) }.code)
        assertEquals(Catalog.BAD_SIZE, assertThrows(Catalog.Failure::class.java) { Catalog.verify(e, info.copy(size = 101)) }.code)
    }

    @Test fun verifyRunsOnTheCopyBeforeParsing() {
        val e = Catalog.parseSigned(doc(1), sigFor(doc(1)), verifier).first.distros.single()
        // 内容被换掉（哪怕不是 tar）：报摘要不对，而不是格式错误
        val forged = RootfsArchive.Copied("b".repeat(64), 100)
        assertEquals(Catalog.DIGEST_MISMATCH, assertThrows(Catalog.Failure::class.java) { Catalog.verify(e, forged) }.code)
        Catalog.verify(e, RootfsArchive.Copied("A".repeat(64), 100))
    }

    @Test fun boundedStopsAtDeclaredSize() {
        val e = Catalog.parseSigned(doc(1), sigFor(doc(1)), verifier).first.distros.single()
        Catalog.bounded(e, ByteArrayInputStream(ByteArray(100))).readBytes()
        assertEquals(Catalog.BAD_SIZE, assertThrows(Catalog.Failure::class.java) {
            Catalog.bounded(e, ByteArrayInputStream(ByteArray(101))).readBytes()
        }.code)
    }

    @Test fun minisignResultParsing() {
        assertEquals(Minisign.Result.Ok("a b"), Minisign.parse("ok:a b"))
        assertEquals(Minisign.Result.Invalid("x"), Minisign.parse("err:x"))
        assertTrue(Minisign.parse("???") is Minisign.Result.Invalid)
    }

    @Test fun bundledCopyIsWellFormed() {
        // 内置的签名副本：签名在设备上验，这里只看内容合规（URL、摘要、格式…）
        val dir = File("src/main/assets/catalog")
        val data = File(dir, "distros.json").readBytes()
        val sig = File(dir, "distros.json.minisig").readText()
        assertTrue(sig.lines()[2].startsWith("trusted comment: "))
        val doc = Catalog.parseSigned(data, "", { _, _, _ -> Minisign.Result.Ok("") }).first
        assertTrue(doc.distros.any { it.os == "alpine" })
        assertTrue(doc.distros.any { it.os == "ubuntu" })
    }
}
