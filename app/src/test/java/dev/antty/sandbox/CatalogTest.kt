package dev.antty.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class CatalogTest {
    private val key = Catalog.PUBLIC_KEY
    private val next = "RW" + "B".repeat(54)
    private val evil = "RW" + "C".repeat(54)

    /**
     * 假验证器：签名文本是 "sig:<公钥>:<数据的 hashCode>"；公钥不在受信的一组里算未知钥（真正的 Ed25519 和 key id 在 Rust 那边测）。
     */
    private val verifier = SignatureVerifier { keys, data, sig ->
        val p = sig.split(":", limit = 3)
        when {
            p.size != 3 || p[0] != "sig" || p[2] != String(data).hashCode().toString() -> Minisign.Result.Invalid("invalid_signature")
            p[1] !in keys -> Minisign.Result.Invalid("key_id_mismatch")
            else -> Minisign.Result.Ok("trusted")
        }
    }

    private fun sigFor(data: ByteArray, by: String = key) = "sig:$by:" + String(data).hashCode()

    private fun doc(serial: Long, vararg extra: String, nextKey: String? = null): ByteArray {
        val entries = listOf(entry("alpine")) + extra
        val nk = nextKey?.let { "\"nextKey\":\"$it\"," } ?: ""
        return """{"version":1,"serial":$serial,$nk"distros":[${entries.joinToString(",")}]}""".toByteArray()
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

    // ---- 换钥和回滚 ----

    @Test fun unknownKeyIsRejected() {
        val d = doc(5)
        val e = assertThrows(Catalog.Failure::class.java) { Catalog.parseSigned(d, sigFor(d, by = evil), verifier) }
        assertEquals(Catalog.BAD_SIGNATURE, e.code)
        // 网上那份用未知钥签：退回内置副本
        val remote = doc(99)
        assertEquals(Catalog.From.BUNDLED, Catalog.load(http(remote, sigFor(remote, by = evil)), bundled(1), verifier).from)
    }

    @Test fun nextKeyPinnedInApkIsAccepted() {
        val remote = doc(10)
        val signedByNext = http(remote, sigFor(remote, by = next))
        // 只钉当前钥：不认
        assertEquals(Catalog.From.BUNDLED, Catalog.load(signedByNext, bundled(5), verifier, keys = listOf(key)).from)
        // APK 里钉了下一把：认
        assertEquals(Catalog.From.REMOTE, Catalog.load(signedByNext, bundled(5), verifier, keys = listOf(key, next)).from)
        // 内置副本自己换成下一把签也行
        val b = doc(5)
        assertEquals(5L, Catalog.load(http(null), { b to sigFor(b, by = next) }, verifier, keys = listOf(key, next)).doc.serial)
    }

    @Test fun nextKeyAnnouncedByBundledCopyIsAccepted() {
        // 旧版 App 只钉当前钥，但它的内置副本（当前钥签）预告了下一把：换钥后的网上目录照样接受
        val b = doc(5, nextKey = next)
        val announced = { b to sigFor(b) }
        val remote = doc(10)
        val loaded = Catalog.load(http(remote, sigFor(remote, by = next)), announced, verifier, keys = listOf(key))
        assertEquals(Catalog.From.REMOTE, loaded.from)
        assertEquals(10L, loaded.doc.serial)
        // 预告只对网上那份有用：内置副本本身不能靠自己预告的钥
        val selfSigned = doc(5, nextKey = next)
        assertThrows(Catalog.Failure::class.java) {
            Catalog.load(http(null), { selfSigned to sigFor(selfSigned, by = next) }, verifier, keys = listOf(key))
        }
    }

    @Test fun remoteCannotAnnounceItsOwnKey() {
        // 网上那份声明的 nextKey 不算数：用 evil 签、又自称 nextKey = evil，照样拒绝
        val remote = doc(99, nextKey = evil)
        assertEquals(Catalog.From.BUNDLED, Catalog.load(http(remote, sigFor(remote, by = evil)), bundled(1), verifier).from)
    }

    @Test fun serialRollbackIsRejected() {
        // 网上那份签名没问题，但 serial 比内置副本小（有人把旧目录塞回来）：用内置的
        val old = doc(4)
        val loaded = Catalog.load(http(old), bundled(5), verifier)
        assertEquals(Catalog.From.BUNDLED, loaded.from)
        assertEquals(5L, loaded.doc.serial)
        // 换钥后的旧目录也一样
        val b = doc(5, nextKey = next)
        val oldNext = doc(4)
        assertEquals(Catalog.From.BUNDLED, Catalog.load(http(oldNext, sigFor(oldNext, by = next)), { b to sigFor(b) }, verifier, keys = listOf(key)).from)
    }

    @Test fun malformedNextKeyIsBadCatalog() {
        val d = doc(5, nextKey = "not-a-key")
        assertEquals(Catalog.BAD_CATALOG, assertThrows(Catalog.Failure::class.java) { Catalog.parseSigned(d, sigFor(d), verifier) }.code)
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
        val doc = Catalog.parseSigned(data, "", { _, _, _ -> Minisign.Result.Ok("") }).first
        // serial 手动递增（build-catalog.py bump），可信注释里写的和文件里的一致
        assertTrue(doc.serial >= 1)
        assertEquals("trusted comment: antty distros serial:${doc.serial}", sig.lines()[2])
        assertTrue(doc.nextKey == null || doc.nextKey != Catalog.PUBLIC_KEY)
        assertTrue(doc.distros.any { it.os == "alpine" })
        assertTrue(doc.distros.any { it.os == "ubuntu" })
    }
}
