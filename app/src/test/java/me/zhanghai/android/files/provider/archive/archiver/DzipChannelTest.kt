/*
 * Copyright (c) 2027 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java8.nio.channels.FileChannels
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DzipChannelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun channel(bytes: ByteArray) =
        FileChannels.from(folder.newFile().apply { writeBytes(bytes) }.inputStream().channel)

    private val markers = "UA\u0003\u0004UA\u0007\u0008UA\u0001\u0002UA\u0005\u0006"
    private val archiveComment = markers + "a comment long enough to contain a false end record"
    private val payload = markers.toByteArray() + ByteArray(80_000) + markers.toByteArray()
    private val name = "dir/\u4e2d\u6587.txt"

    private fun zip(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("dir/"))
            zip.putNextEntry(ZipEntry(name).apply { comment = markers })
            zip.write("deflated".toByteArray())
            zip.putNextEntry(ZipEntry("raw.bin").apply {
                method = ZipEntry.STORED
                size = payload.size.toLong()
                crc = CRC32().apply { update(payload) }.value
            })
            zip.write(payload)
            zip.setComment(archiveComment)
        }
        return out.toByteArray()
    }

    // In this fixture the only PK signatures are the actual ZIP records.
    private fun dzip(zip: ByteArray): ByteArray {
        val b = ByteBuffer.wrap(zip.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0..zip.size - 4) {
            when (b.getInt(i)) {
                0x04034B50, 0x08074B50, 0x02014B50, 0x06054B50 -> b.putShort(i, 0x4155)
            }
        }
        return b.array()
    }

    @Test
    fun onlyRecordSignaturesChangeAndTheFooterIsHidden() {
        val zip = zip()
        val bytes = dzip(zip) + ByteArray(64)
        assertTrue(DzipChannel.hasSignature(bytes))
        channel(bytes).use { source ->
            val view = DzipChannel.open(source)
            assertEquals(zip.size.toLong(), view.size())
            assertArrayEquals(zip, SplitVolumes.ChannelInputStream(view).readBytes())
            val buffer = ByteBuffer.allocateDirect(5)
            for (at in zip.indices.reversed()) {
                if (zip[at] == bytes[at]) continue
                buffer.clear().position(2).limit(3)
                assertEquals(1, view.position(at.toLong()).read(buffer))
                assertEquals(zip[at], buffer.get(2))
            }
            val original = ByteBuffer.allocate(2)
            source.position(0).read(original)
            assertArrayEquals("UA".toByteArray(), original.array())
        }
    }

    @Test
    fun splitAcrossASignatureExtractsStoredAndDeflatedEntries() {
        val bytes = dzip(zip())
        val volumes = listOf(channel(bytes.copyOfRange(0, 1)), channel(bytes.copyOfRange(1, bytes.size)))
        SplitVolumes.join(volumes, false).use { source ->
            ZipInputStream(SplitVolumes.ChannelInputStream(DzipChannel.open(source))).use { zip ->
                assertEquals("dir/", zip.nextEntry.name)
                assertEquals(name, zip.nextEntry.name)
                assertEquals("deflated", String(zip.readBytes()))
                assertEquals("raw.bin", zip.nextEntry.name)
                assertArrayEquals(payload, zip.readBytes())
                assertNull(zip.nextEntry)
            }
        }
    }

    @Test
    fun emptyArchiveAndUnmodifiedZip() {
        val empty = byteArrayOf(0x50, 0x4B, 5, 6) + ByteArray(18)
        channel(dzip(empty)).use { source ->
            assertArrayEquals(empty, SplitVolumes.ChannelInputStream(DzipChannel.open(source)).readBytes())
        }
        assertFalse(DzipChannel.hasSignature(empty))
        val plain = zip()
        channel(plain).use { source ->
            val view = DzipChannel.open(source)
            assertArrayEquals(plain, SplitVolumes.ChannelInputStream(view).readBytes())
            assertArrayEquals("test".toByteArray(), view.passphrase("test"))
        }
    }

    @Test
    fun aesFooterAddsOneBinaryByteToTheSuppliedPassword() {
        // A WinZip AES entry and a DZIP footer with a suffix of 0xEB, not the UTF-8 encoding of U+00EB.
        val bytes = Base64.getDecoder().decode(
            "VUEDBBQACQBjAMKSIV4AAAAAAAAAAAAAAAAKACsAc2FtcGxlLnR4dHV4CwABBAAAAAAEAAAAAAGZBwABAEFFAwgA" +
                "VVQNAAdMfjdrTH43a0x+N2sqpl+S3Hj6xGiB4WvFb4L932pMYTrgw4538URFusQhPqKguqfL0zKsR2fpaiDpWUSO" +
                "00YGD/W0PVVBBwj7jiueOAAAABoAAABVQQECFAMUAAkAYwDCkiFe+44rnjgAAAAaAAAACgAjAAAAAAAAAAAAtoEA" +
                "AAAAc2FtcGxlLnR4dHV4CwABBAAAAAAEAAAAAAGZBwABAEFFAwgAVVQFAAFMfjdrVUEFBgAAAAABAAEAWwAAAJsA" +
                "AAAAAA=="
        )
        val footer = Base64.getDecoder().decode(
            "/////////////////////xAREhMUFRYXGBkaGxwdHh/LBR3g29wP+wR+1wmf2AM3lj/02b2Zgn2cIrIORURb8A=="
        )
        channel(bytes + footer).use { source ->
            val view = DzipChannel.open(source)
            val password = "test\u5bc6\u7801"
            assertArrayEquals(password.toByteArray() + 0xEB.toByte(), view.passphrase(password))
        }
    }

    @Test
    fun rejectsUnknownTruncatedAndOutOfRangeRecords() {
        val bytes = dzip(zip())
        val end = bytes.size - 22 - archiveComment.length
        val directory = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(end + 16)
        val invalid = listOf(
            ByteArray(32), bytes.copyOf(4), bytes.copyOf(bytes.size - 1),
            bytes.copyOf().apply { this[directory] = 0 },
            bytes.copyOf().apply { fill(-1, directory + 42, directory + 46) },
            bytes.copyOf().apply { fill(-1, 26, 30) }
        )
        for (data in invalid) channel(data).use { source ->
            assertThrows(ZipException::class.java) { DzipChannel.open(source) }
        }
    }
}
