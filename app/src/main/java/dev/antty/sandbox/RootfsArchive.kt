package dev.antty.sandbox

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * 导入的根文件系统包（architecture.md 1.5「导入文件」）：.tar、.tar.gz、.tar.xz。
 *
 * 用户从系统文件选择器选的文件先整个复制进 App 的缓存（[inspect] 边复制边算 SHA-256），之后只读这份副本：
 * 显示给用户核对的 SHA-256 和真正解进环境的是同一份字节。
 *
 * 只用 java.nio 和 commons-compress，可以在 JVM 上做单元测试。
 */
object RootfsArchive {
    enum class Compression { NONE, GZIP, XZ }

    /** 不支持的格式：[kind] 是 zstd、bzip2 或 unknown（不是 tar 包）。 */
    class UnsupportedFormat(val kind: String) : IOException("unsupported archive format: $kind")

    /**
     * 检查结果。[strip] 是解压时要去掉的顶层目录层数（只有一个顶层目录、里面有 bin 和 etc 时为 1），
     * [sha256] 是整个文件（压缩后的字节）的摘要，小写十六进制。
     */
    data class Info(val sha256: String, val size: Long, val compression: Compression, val strip: Int, val entries: Int)

    /** 按文件开头的几个字节认格式。 */
    fun detect(head: ByteArray, n: Int = head.size): Compression {
        fun starts(vararg b: Int) = n >= b.size && b.indices.all { head[it].toInt() and 0xFF == b[it] }
        return when {
            starts(0x1F, 0x8B) -> Compression.GZIP
            starts(0xFD, '7'.code, 'z'.code, 'X'.code, 'Z'.code, 0x00) -> Compression.XZ
            starts(0x28, 0xB5, 0x2F, 0xFD) -> throw UnsupportedFormat("zstd")
            starts('B'.code, 'Z'.code, 'h'.code) -> throw UnsupportedFormat("bzip2")
            TarArchiveInputStream.matches(head, n) -> Compression.NONE
            else -> throw UnsupportedFormat("unknown")
        }
    }

    /** 打开 [file]，按格式解压，返回 tar 流。 */
    fun open(file: Path): TarArchiveInputStream {
        val head = ByteArray(512)
        val n = Files.newInputStream(file, NOFOLLOW_LINKS).use { readFully(it, head) }
        val raw = BufferedInputStream(Files.newInputStream(file, NOFOLLOW_LINKS), 1 shl 16)
        return try {
            TarArchiveInputStream(decompress(raw, detect(head, n)))
        } catch (e: Exception) {
            raw.close()
            throw e
        }
    }

    fun decompress(raw: InputStream, c: Compression): InputStream = when (c) {
        Compression.NONE -> raw
        Compression.GZIP -> GZIPInputStream(raw, 1 shl 16)
        // 不可信的 .xz 可以在头里声明几 GiB 的字典让我们 OOM：限住解压内存（xz -9 只要 65 MiB）
        Compression.XZ -> XZCompressorInputStream(raw, false, XZ_MEMORY_LIMIT_KIB)
    }

    /** XZ 解压的内存上限（KiB）。超过时抛 MemoryLimitException（IOException）。 */
    const val XZ_MEMORY_LIMIT_KIB = 128 * 1024

    /** [copyAndHash] 的结果：副本的 SHA-256（小写十六进制）和大小。 */
    data class Copied(val sha256: String, val size: Long)

    /**
     * 把 [source] 复制到 [copy]（同时算 SHA-256），再把副本过一遍：认格式、数条目、看要不要剥掉顶层目录。
     * [onBytes] 收到已复制的字节数；[checkCancel] 每一块之后调一次（取消时抛出）。
     */
    fun inspect(source: InputStream, copy: Path, onBytes: (Long) -> Unit = {}, checkCancel: () -> Unit = {}): Info =
        scan(copy, copyAndHash(source, copy, onBytes, checkCancel), checkCancel)

    /**
     * 只把 [source] 复制到 [copy] 并算 SHA-256 和大小，不解析内容。
     * 从发行版目录下载时先用它，签名钉住的摘要核对过（[Catalog.verify]）之后才 [scan]：不解析没验证过的字节。
     */
    fun copyAndHash(source: InputStream, copy: Path, onBytes: (Long) -> Unit = {}, checkCancel: () -> Unit = {}): Copied {
        val md = MessageDigest.getInstance("SHA-256")
        var size = 0L
        Files.newOutputStream(copy).use { out ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = source.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                out.write(buf, 0, n)
                size += n
                onBytes(size)
                checkCancel()
            }
        }
        return Copied(hex(md.digest()), size)
    }

    /** 解析已经复制好的 [copy]：认格式、数条目、看要不要剥掉顶层目录。 */
    fun scan(copy: Path, copied: Copied, checkCancel: () -> Unit = {}): Info {
        val head = ByteArray(512)
        val n = Files.newInputStream(copy).use { readFully(it, head) }
        val compression = detect(head, n)
        val probe = StripProbe()
        var entries = 0
        open(copy).use { tar ->
            while (true) {
                val e = tar.nextEntry ?: break
                TarExtract.normalize(e.name)?.let { probe.add(it) }
                if (++entries % 500 == 0) checkCancel()
            }
        }
        if (entries == 0) throw UnsupportedFormat("unknown")
        return Info(copied.sha256, copied.size, compression, probe.strip, entries)
    }

    /** 解 [file] 到 [into]（一个空目录）。 */
    fun extract(file: Path, into: Path, strip: Int, onEntry: (Int) -> Unit = {}) {
        Files.createDirectories(into)
        open(file).use { TarExtract(into, strip).all(it, onEntry) }
    }

    /** 看条目名决定剥几层：所有条目都在同一个顶层目录下、而且里面有 bin 和 etc 时剥一层。 */
    class StripProbe {
        private var top: String? = null
        private var multiple = false
        private var bin = false
        private var etc = false

        /** [name] 是规范化过的条目名（[TarExtract.normalize]）。 */
        fun add(name: String) {
            val parts = name.split('/')
            val first = parts[0]
            if (top == null) top = first else if (top != first) multiple = true
            if (parts.size >= 2) {
                if (parts[1] == "bin") bin = true
                if (parts[1] == "etc") etc = true
            }
        }

        val strip: Int get() = if (!multiple && top != null && bin && etc) 1 else 0
    }

    /** 根据条目名算剥几层（测试用）。 */
    fun stripFor(names: List<String>): Int = StripProbe().apply { names.mapNotNull { TarExtract.normalize(it) }.forEach(::add) }.strip

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

/**
 * 装之前的架构检查（architecture.md 1.5）：在根里解析 `/bin/sh`，读 ELF 头，`e_machine` 必须是 aarch64（183）。
 * 环境里没有 qemu-user，别的架构的程序一个也跑不起来。
 */
object ArchCheck {
    const val EM_AARCH64 = 183

    sealed interface Result {
        data object Ok : Result
        /** 根里找不到 /bin/sh（不是根文件系统，或者顶层目录没剥对）。 */
        data object NoShell : Result
        /** /bin/sh 不是 ELF（脚本之类），认不出架构。 */
        data object NotElf : Result
        /** 架构不对：[machine] 是 ELF 的 e_machine，[name] 是常见的名字（认不出时为 null）。 */
        data class WrongArch(val machine: Int, val name: String?) : Result
    }

    fun check(rootfs: Path): Result {
        val sh = runCatching { RootPath.resolve(rootfs, "/bin/sh", followLast = true) }.getOrNull() ?: return Result.NoShell
        if (sh == rootfs || !Files.isRegularFile(sh, NOFOLLOW_LINKS)) return Result.NoShell
        val head = ByteArray(20)
        val n = runCatching { Files.newInputStream(sh, NOFOLLOW_LINKS).use { s -> var t = 0; while (t < 20) { val r = s.read(head, t, 20 - t); if (r <= 0) break; t += r }; t } }
            .getOrDefault(0)
        return machineOf(head, n)
    }

    fun machineOf(head: ByteArray, n: Int): Result {
        if (n < 20 || head[0] != 0x7F.toByte() || head[1] != 'E'.code.toByte() || head[2] != 'L'.code.toByte() || head[3] != 'F'.code.toByte()) {
            return Result.NotElf
        }
        // EI_DATA：1 小端，2 大端
        val lo = head[18].toInt() and 0xFF
        val hi = head[19].toInt() and 0xFF
        val machine = if (head[5].toInt() == 2) (lo shl 8) or hi else (hi shl 8) or lo
        return if (machine == EM_AARCH64 && head[5].toInt() == 1) Result.Ok else Result.WrongArch(machine, NAMES[machine])
    }

    private val NAMES = mapOf(3 to "x86", 8 to "mips", 20 to "ppc", 21 to "ppc64", 22 to "s390x", 40 to "arm", 62 to "x86_64", 183 to "aarch64", 243 to "riscv64")
}
