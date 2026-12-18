package dev.antty.sandbox

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import java.io.ByteArrayOutputStream

/** 测试里造 tar 包。 */
internal object TestTars {
    sealed interface E { val name: String }
    data class F(override val name: String, val data: ByteArray = ByteArray(0), val mode: Int = 0x1A4) : E
    data class D(override val name: String, val mode: Int = 0x1ED) : E
    data class L(override val name: String, val target: String) : E
    data class H(override val name: String, val target: String) : E

    fun tar(vararg entries: E): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(bytes).use { t ->
            t.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for (e in entries) {
                val entry = when (e) {
                    is F -> TarArchiveEntry(e.name).apply { size = e.data.size.toLong(); mode = 0x8000 or e.mode }
                    is D -> TarArchiveEntry(if (e.name.endsWith("/")) e.name else e.name + "/").apply { mode = 0x4000 or e.mode }
                    is L -> TarArchiveEntry(e.name, TarConstants.LF_SYMLINK).apply { linkName = e.target }
                    is H -> TarArchiveEntry(e.name, TarConstants.LF_LINK).apply { linkName = e.target }
                }
                t.putArchiveEntry(entry)
                if (e is F) t.write(e.data)
                t.closeArchiveEntry()
            }
        }
        return bytes.toByteArray()
    }

    fun gzip(b: ByteArray): ByteArray = ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

    fun xz(b: ByteArray): ByteArray = ByteArrayOutputStream().also { o ->
        org.apache.commons.compress.compressors.xz.XZCompressorOutputStream(o).use { it.write(b) }
    }.toByteArray()

    /** 一个 ELF 头（[machine] 是 e_machine，小端）。 */
    fun elf(machine: Int): ByteArray = ByteArray(64).also {
        it[0] = 0x7F; it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte()
        it[4] = 2; it[5] = 1; it[6] = 1
        it[16] = 2
        it[18] = (machine and 0xFF).toByte(); it[19] = (machine shr 8).toByte()
    }

    fun sha256(b: ByteArray): String = RootfsArchive.hex(java.security.MessageDigest.getInstance("SHA-256").digest(b))

    /** 一个最小的 aarch64 根文件系统（[prefix] 是顶层目录，比如 "rootfs/"）。 */
    fun miniRootfs(prefix: String = "", osRelease: String? = "ID=alpine\nNAME=\"Alpine Linux\"\nPRETTY_NAME=\"Alpine Linux v3.22\"\nVERSION_ID=3.22.2\n", machine: Int = 183): ByteArray =
        tar(*buildList {
            if (prefix.isNotEmpty()) add(D(prefix))
            add(D("${prefix}bin")); add(D("${prefix}etc")); add(D("${prefix}root", 0x1C0)); add(D("${prefix}lib/apk/db"))
            add(F("${prefix}bin/busybox", elf(machine), 0x1ED))
            add(L("${prefix}bin/sh", "/bin/busybox"))
            add(F("${prefix}etc/passwd", "root:x:0:0:root:/root:/bin/sh\n".toByteArray()))
            add(F("${prefix}lib/apk/db/installed", "P:busybox\n".toByteArray()))
            if (osRelease != null) add(F("${prefix}etc/os-release", osRelease.toByteArray()))
        }.toTypedArray())
}
