package me.zhanghai.android.files.provider.archive.archiver

import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import me.zhanghai.android.libarchive.Archive

/** A compression filter says nothing about the format inside it (e.g. .gz vs .tar.gz). */
internal enum class ArchiveMagic(val format: Int? = null, val filter: Int? = null) {
    ZIP(Archive.FORMAT_ZIP),
    DZIP(Archive.FORMAT_ZIP),
    SEVEN_Z(Archive.FORMAT_7ZIP),
    RAR(Archive.FORMAT_RAR),
    RAR5(Archive.FORMAT_RAR_V5),
    TAR(Archive.FORMAT_TAR),
    CPIO(Archive.FORMAT_CPIO),
    RPM(Archive.FORMAT_CPIO),
    AR(Archive.FORMAT_AR),
    CAB(Archive.FORMAT_CAB),
    LHA(Archive.FORMAT_LHA),
    ISO9660(Archive.FORMAT_ISO9660),
    WARC(Archive.FORMAT_WARC),
    GZIP(filter = Archive.FILTER_GZIP),
    BZIP2(filter = Archive.FILTER_BZIP2),
    XZ(filter = Archive.FILTER_XZ),
    LZMA(filter = Archive.FILTER_LZMA),
    ZSTD(filter = Archive.FILTER_ZSTD),
    LZ4(filter = Archive.FILTER_LZ4),
    LZIP(filter = Archive.FILTER_LZIP),
    COMPRESS(filter = Archive.FILTER_COMPRESS),
    MDICT,
    UNKNOWN;

    /** Formats understood by om-extract. For compressed streams it checks for an inner TAR. */
    val nativeCandidate: Boolean
        get() = when (this) {
            ZIP, SEVEN_Z, MDICT, TAR, GZIP, BZIP2, XZ, ZSTD -> true
            else -> false
        }

    companion object {
        private const val ISO_ID_OFFSET = 0x8001

        /** Read from the logical start, including when a signature straddles two volumes. */
        fun read(input: InputStream): ArchiveMagic {
            val head = readPrefix(input, 512)
            val magic = detect(head)
            if (magic != UNKNOWN || head.size < 512) return magic
            // ISO's volume descriptor follows the system area. No large buffer or full-file scan.
            var remaining = ISO_ID_OFFSET - head.size.toLong()
            while (remaining > 0) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                val skipped = input.skip(remaining)
                if (skipped <= 0) return UNKNOWN
                remaining -= skipped
            }
            return if (readPrefix(input, 5).matches("CD001")) ISO9660 else UNKNOWN
        }

        fun readPrefix(input: InputStream, length: Int): ByteArray {
            val bytes = ByteArray(length)
            var count = 0
            while (count < length) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                val n = input.read(bytes, count, length - count)
                if (n <= 0) break
                count += n
            }
            return if (count == length) bytes else bytes.copyOf(count)
        }

        private fun ByteArray.matches(signature: String, offset: Int = 0): Boolean =
            size >= offset + signature.length &&
                signature.indices.all { this[offset + it] == signature[it].code.toByte() }

        private fun ByteArray.startsWith(vararg bytes: Int): Boolean =
            size >= bytes.size && bytes.indices.all { this[it] == bytes[it].toByte() }

        internal fun detect(head: ByteArray): ArchiveMagic = with(head) {
            when {
                DzipChannel.hasSignature(this) -> DZIP
                startsWith(0x50, 0x4B, 3, 4) || startsWith(0x50, 0x4B, 5, 6) ||
                    startsWith(0x50, 0x4B, 7, 8) || startsWith(0x50, 0x4B, 6, 6) -> ZIP
                startsWith(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) -> SEVEN_Z
                ArchiveSecuritySanitizer.isRar5Header(this) -> RAR5
                startsWith(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0) -> RAR
                startsWith(0x1F, 0x8B) -> GZIP
                matches("BZh") -> BZIP2
                startsWith(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0) -> XZ
                hasLzmaHeader() -> LZMA
                startsWith(0x28, 0xB5, 0x2F, 0xFD) -> ZSTD
                startsWith(0x04, 0x22, 0x4D, 0x18) || startsWith(0x02, 0x21, 0x4C, 0x18) -> LZ4
                matches("LZIP") -> LZIP
                startsWith(0x1F, 0x9D) -> COMPRESS
                startsWith(0xED, 0xAB, 0xEE, 0xDB) -> RPM
                matches("!<arch>\n") -> AR
                matches("MSCF") -> CAB
                matches("WARC/") -> WARC
                matches("070701") || matches("070702") || matches("070707") ||
                    startsWith(0x71, 0xC7) || startsWith(0xC7, 0x71) -> CPIO
                (matches("-lh", 2) || matches("-lz", 2)) && matches("-", 6) -> LHA
                size >= 30 && ByteBuffer.wrap(this).int in 20..(512 shl 20) &&
                    String(this, 4, 26, Charsets.UTF_16LE).let {
                        it.startsWith("<Dictionary") || it == "<Library_Data"
                    } -> MDICT
                matches("ustar", 257) || hasTarChecksum() -> TAR
                else -> UNKNOWN
            }
        }

        // LZMA-alone has no fixed magic. Only prefer the common properties byte with a typical
        // dictionary and range-coder start; leave other combinations to libarchive's own bidder.
        private fun ByteArray.hasLzmaHeader(): Boolean {
            if (size < 14 || this[0] != 0x5D.toByte() || this[13] != 0.toByte()) return false
            val dictionary = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).getInt(1)
            if (dictionary < 4096) return false
            val power = Integer.highestOneBit(dictionary)
            return dictionary == power || dictionary == power + power / 2
        }

        // Pre-ustar files have no marker; the checksum field itself counts as eight spaces.
        private fun ByteArray.hasTarChecksum(): Boolean {
            if (size < 512) return false
            val expected = String(this, 148, 8, Charsets.US_ASCII).trim(' ', '\u0000').toIntOrNull(8) ?: return false
            return (0 until 512).sumOf { if (it in 148..155) 32 else this[it].toInt() and 0xFF } == expected
        }
    }
}
