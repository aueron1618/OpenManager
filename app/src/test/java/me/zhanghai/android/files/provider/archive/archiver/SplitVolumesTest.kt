/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import java8.nio.channels.SeekableByteChannel
import me.zhanghai.android.files.provider.archive.isAboutPassword
import me.zhanghai.android.libarchive.ArchiveException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitVolumesTest {
    /** Reads at most 700 bytes at once, as a slow storage does. */
    private class MemoryChannel(private val bytes: ByteArray) : SeekableByteChannel {
        private var position = 0
        var closed = false

        override fun read(dst: ByteBuffer): Int {
            if (position >= bytes.size) return -1
            val count = minOf(dst.remaining(), bytes.size - position, 700)
            dst.put(bytes, position, count)
            position += count
            return count
        }

        override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
        override fun position(): Long = position.toLong()
        override fun position(newPosition: Long) = apply { position = newPosition.toInt() }
        override fun size(): Long = bytes.size.toLong()
        override fun truncate(size: Long) = throw UnsupportedOperationException()
        override fun isOpen(): Boolean = !closed
        override fun close() { closed = true }
    }

    private fun cut(bytes: ByteArray, size: Int): List<ByteArray> =
        (bytes.indices step size).map { bytes.copyOfRange(it, minOf(it + size, bytes.size)) }

    private fun readAll(channel: SeekableByteChannel): ByteArray =
        SplitVolumes.ChannelInputStream(channel).use { it.readBytes() }

    private fun sampleZip(): Pair<ByteArray, Map<String, ByteArray>> {
        val random = Random(7)
        val files = linkedMapOf<String, ByteArray>()
        for (i in 0 until 40) files["d${i % 3}/file $i.bin"] = ByteArray(i * 137).also { random.nextBytes(it) }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.setComment("the comment")
            for ((name, data) in files) {
                zip.putNextEntry(ZipEntry(name).apply { comment = "c"; extra = byteArrayOf(0x55, 0x55, 1, 0, 9) })
                zip.write(data)
            }
        }
        return out.toByteArray() to files
    }

    /** The disk numbers and offsets that a .z01, …, .zip set of [size] byte volumes has. */
    private fun toDisks(zip: ByteArray, size: Int): List<ByteArray> {
        val bytes = zip.copyOf()
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val end = (bytes.size - 22 downTo 0).first { b.getInt(it) == 0x06054b50 }
        fun move(diskAt: Int, offsetAt: Int) {
            val p = b.getInt(offsetAt)
            b.putShort(diskAt, (p / size).toShort())
            b.putInt(offsetAt, p % size)
        }
        var at = b.getInt(end + 16)
        repeat(b.getShort(end + 10).toInt()) {
            val next = at + 46 + b.getShort(at + 28) + b.getShort(at + 30) + b.getShort(at + 32)
            move(at + 34, at + 42)
            at = next
        }
        move(end + 6, end + 16)
        b.putShort(end + 4, ((bytes.size - 1) / size).toShort())
        return cut(bytes, size)
    }

    @Test
    fun magicIsReadAcrossVolumeBoundariesBeforeZipDiskAdjustment() {
        val zip = sampleZip().first
        val parts = listOf(zip.copyOfRange(0, 1), ByteArray(0), zip.copyOfRange(1, zip.size))
        val channels = parts.map { MemoryChannel(it) }
        val stream = SplitVolumes.ChannelInputStream(SplitVolumes.join(channels, false))
        assertEquals(ArchiveMagic.ZIP, stream.use { ArchiveMagic.read(it) })
        assertTrue(channels.all { it.closed })
    }

    @Test
    fun encryptedRarHeaderIsRecognizedAcrossShortReads() {
        // RAR5 signature, CRC field, then a header of type 4 (encrypted names).
        val header = "Rar!\u001a\u0007\u0001\u0000".toByteArray() + ByteArray(4) + byteArrayOf(2, 4, 0)
        val channels = cut(header, 1).map { MemoryChannel(it) }
        SplitVolumes.join(channels, false).use { channel ->
            assertEquals(ArchiveMagic.RAR5, ArchiveMagic.read(SplitVolumes.ChannelInputStream(channel)))
            val error = assertThrows(ArchiveException::class.java) {
                RarAccess.open(channel, SplitVolumes.placesOf(channel), emptyList(), null, isForData = false)
            }
            assertTrue(error.isAboutPassword)
        }
    }

    @Test
    fun plainVolumesReadAsOneFile() {
        val bytes = ByteArray(10_000).also { Random(1).nextBytes(it) }
        for (size in listOf(1, 999, 1000, 5000, 20_000)) {
            // An empty volume in the middle changes nothing.
            val parts = cut(bytes, size).toMutableList().apply { add(size.coerceAtMost(this.size) / 2, ByteArray(0)) }
            val channels = parts.map { MemoryChannel(it) }
            val whole = SplitVolumes.join(channels, false)
            assertEquals(10_000L, whole.size())
            assertArrayEquals(bytes, readAll(whole))
            assertTrue(channels.all { it.closed })
        }
        val whole = SplitVolumes.join(cut(bytes, 777).map { MemoryChannel(it) }, false)
        val stream = SplitVolumes.ChannelInputStream(whole)
        assertEquals(9_990L, stream.skip(9_990))
        assertArrayEquals(bytes.copyOfRange(9_990, 10_000), stream.readBytes())
        assertEquals(0L, stream.skip(5))
        assertEquals(-1, stream.read())
    }

    @Test
    fun zipDisksBecomeAZipThatWasNeverSplit() {
        val (zip, files) = sampleZip()
        for (size in listOf(500, 4096, zip.size / 2 + 1)) {
            val file = File.createTempFile("joined", ".zip")
            try {
                file.writeBytes(readAll(SplitVolumes.join(toDisks(zip, size).map { MemoryChannel(it) }, true)))
                ZipFile(file).use { joined ->
                    assertEquals(files.keys.toList(), joined.entries().toList().map { it.name })
                    for ((name, data) in files) {
                        val entry = joined.getEntry(name)
                        assertEquals("c", entry.comment)
                        assertArrayEquals(name, data, joined.getInputStream(entry).use { it.readBytes() })
                    }
                }
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun anIncompleteSetIsRefusedAndClosed() {
        val disks = toDisks(sampleZip().first, 4096)
        for (wrong in listOf(disks.dropLast(1), disks.drop(1), disks - setOf(disks[1]))) {
            val channels = wrong.map { MemoryChannel(it) }
            assertThrows(IOException::class.java) { SplitVolumes.join(channels, true) }
            assertTrue(channels.all { it.closed })
        }
    }

    @Test
    fun damagedDirectoriesAreRefusedNotRead() {
        val disks = toDisks(sampleZip().first, 4096)
        val random = Random(3)
        repeat(3000) {
            val last = disks.last().copyOf()
            repeat(1 + random.nextInt(4)) { last[last.size - 1 - random.nextInt(400)] = random.nextInt(256).toByte() }
            val channels = (disks.dropLast(1) + last).map { MemoryChannel(it) }
            try {
                SplitVolumes.join(channels, true).close()
            } catch (e: IOException) {
                // Refused: any other exception, or running out of memory, fails the test.
            }
        }
    }
}
