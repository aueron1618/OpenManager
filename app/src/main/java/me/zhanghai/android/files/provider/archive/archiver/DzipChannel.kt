/*
 * Copyright (c) 2027 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.NonWritableChannelException
import java.security.GeneralSecurityException
import java.util.zip.ZipException
import java8.nio.channels.SeekableByteChannel
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Unzip Master's .dzip is a ZIP with UA instead of PK on its records and an optional footer.
 * Present a seekable ZIP to libarchive. Only translate signatures at known record boundaries:
 * the very same bytes can occur in a file, a name, an extra field or a comment.
 * Format and footer layout: https://github.com/V-Conet/undzip#dzip-format
 */
internal class DzipChannel private constructor(
    private val source: SeekableByteChannel,
    private val length: Long,
    private val signatures: LongArray,
    private val passwordSuffix: Byte?
) : SeekableByteChannel by source {
    override fun size(): Long = length

    override fun position(newPosition: Long) = apply { source.position(newPosition) }

    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()

    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    override fun read(dst: ByteBuffer): Int {
        if (!dst.hasRemaining()) return 0
        val position = source.position()
        if (position >= length) return -1
        val start = dst.position()
        val limit = dst.limit()
        dst.limit(start + minOf(dst.remaining().toLong(), length - position).toInt())
        val count = try {
            source.read(dst)
        } finally {
            dst.limit(limit)
        }
        if (count <= 0 || signatures.isEmpty()) return count
        // A short read or a seek may split the two bytes of a signature.
        var index = signatures.binarySearch(position - 1)
        if (index < 0) index = -index - 1
        while (index < signatures.size && signatures[index] < position + count) {
            val offset = (signatures[index++] - position).toInt()
            if (offset >= 0) dst.put(start + offset, 0x50)
            if (offset + 1 < count) dst.put(start + offset + 1, 0x4B)
        }
        return count
    }

    /** The suffix is one binary byte, not another UTF-8 character. */
    fun passphrase(password: String): ByteArray {
        val bytes = password.toByteArray()
        return if (passwordSuffix != null) bytes + passwordSuffix else bytes
    }

    companion object {
        private const val LOCAL = 0x04034155
        private const val DESCRIPTOR = 0x08074155
        private const val CENTRAL = 0x02014155
        private const val END = 0x06054155
        private const val END_SIZE = 22
        private const val FOOTER_SIZE = 64

        fun isName(name: String): Boolean = SplitNames.archiveName(name).endsWith(".dzip", true)

        fun hasSignature(header: ByteArray): Boolean {
            if (header.size < 4 || header[0] != 0x55.toByte()) return false
            val magic = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).int
            return magic == LOCAL || magic == END
        }

        private fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xFFFF
        private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and 0xFFFFFFFFL

        private fun SeekableByteChannel.readAt(offset: Long, size: Int): ByteBuffer {
            val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            position(offset)
            while (buffer.hasRemaining()) {
                if (Thread.interrupted()) throw InterruptedIOException()
                if (read(buffer) <= 0) throw ZipException("DZIP: truncated record")
            }
            return buffer
        }

        /** The caller owns [source], including when a damaged archive is refused. */
        fun open(source: SeekableByteChannel): DzipChannel {
            val size = source.size()
            if (size < END_SIZE) throw ZipException("DZIP: missing end record")
            when (source.readAt(0, 4).getInt(0)) {
                // An ordinary ZIP with this extension needs no translation.
                0x04034B50, 0x06054B50 -> return DzipChannel(source.position(0), size, longArrayOf(), null)
                LOCAL, END -> Unit
                else -> throw ZipException("Not a DZIP archive")
            }
            val tailSize = minOf(size, END_SIZE + 0xFFFFL + FOOTER_SIZE).toInt()
            val tail = source.readAt(size - tailSize, tailSize)
            val end = (tailSize - END_SIZE downTo 0).firstOrNull { at ->
                if (tail.getInt(at) != END) return@firstOrNull false
                val after = tailSize - at - END_SIZE - tail.u16(at + 20)
                (after == 0 || after == FOOTER_SIZE) &&
                    tail.u32(at + 16) + tail.u32(at + 12) == size - tailSize + at
            } ?: throw ZipException("DZIP: invalid end record")
            val endOffset = size - tailSize + end
            val length = endOffset + END_SIZE + tail.u16(end + 20)
            val directory = tail.u32(end + 16)
            val entries = tail.u16(end + 10)
            if (tail.getInt(end + 4) != 0 || tail.u16(end + 8) != entries ||
                entries * 46L > endOffset - directory
            ) throw ZipException("DZIP: invalid central directory")

            // Local header, optional data descriptor and directory header per entry, then the end record.
            val signatures = LongArray(3 * entries + 1)
            var count = 0
            var at = directory
            var aes = false
            repeat(entries) {
                if (at + 46 > endOffset) throw ZipException("DZIP: truncated directory")
                val record = source.readAt(at, 46)
                if (record.getInt(0) != CENTRAL || record.u16(34) != 0) throw ZipException("DZIP: invalid entry")
                signatures[count++] = at
                at += 46 + record.u16(28) + record.u16(30) + record.u16(32)
                val flags = record.u16(8)
                if (flags and 1 != 0 && record.u16(10) == 99) aes = true

                val offset = record.u32(42)
                if (offset + 30 > directory) throw ZipException("DZIP: invalid local offset")
                val local = source.readAt(offset, 30)
                if (local.getInt(0) != LOCAL) throw ZipException("DZIP: invalid local header")
                signatures[count++] = offset
                val dataEnd = offset + 30 + local.u16(26) + local.u16(28) + record.u32(20)
                if (dataEnd > directory) throw ZipException("DZIP: truncated data")
                if (flags and 8 != 0 && dataEnd + 16 <= directory &&
                    source.readAt(dataEnd, 4).getInt(0) == DESCRIPTOR
                ) {
                    signatures[count++] = dataEnd
                }
            }
            if (at != endOffset) throw ZipException("DZIP: incorrect directory size")
            signatures[count++] = endOffset
            val offsets = signatures.copyOf(count).apply { sort() }
            if (offsets.first() != 0L) throw ZipException("DZIP: missing first record")
            val suffix = if (aes && length < size) passwordSuffix(tail.array()) else null
            source.position(0)
            return DzipChannel(source, length, offsets, suffix)
        }

        /** Unzip Master stores the WinZip AES passphrase suffix in the archive's footer metadata. */
        private fun passwordSuffix(tail: ByteArray): Byte {
            val start = tail.size - FOOTER_SIZE
            val key = ByteArray(16) { (((tail[start + it].toInt() and 0xFF) + it) % 255).toByte() }
            val metadata = try {
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(tail, start + 16, 16))
                cipher.doFinal(tail, start + 32, 32)
            } catch (e: GeneralSecurityException) {
                throw IOException("DZIP: cannot read encryption metadata", e)
            }
            if ((metadata[4].toInt() and 0xFF) !in 1..241) throw ZipException("DZIP: invalid encryption metadata")
            return metadata[4]
        }
    }
}
