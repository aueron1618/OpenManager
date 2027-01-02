/*
 * Copyright (c) 2027 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import java8.nio.channels.FileChannels
import java8.nio.channels.SeekableByteChannel
import me.zhanghai.android.files.provider.archive.isAboutPassword
import me.zhanghai.android.files.provider.archive.isFinalArchiveError
import me.zhanghai.android.libarchive.ArchiveException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RarAccessTest {
    @get:Rule
    val folder = TemporaryFolder()

    // b.txt from libarchive's test_read_format_rar5_encrypted, with a long name, a locator
    // and a Quick Open record. The file extras are encryption (including USEMAC) and time.
    private val archive = Base64.getDecoder().decode(
        "UmFyIRoHAQDuhxEkDQEFCQAIAQHggYCAgADMjkIymAECAzywgICAgAAEkoCAgIAAIBhFowKAQwBDYWFhYWFhYWFh" +
            "YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYTABAAMPx0Re" +
            "4YD4tZ/WK0M3CLxXzfo03warXQXUkwd3Dx2OgFPqNWcdcPEtS2ucGpwKAwJyZZimgnzaAWO6VLLQEKVJX7S608Bp" +
            "qDsbvLs4J9eHk3hzL3yT4tIoxADe/qbAO35sZ9QFUADc+Mx9nSARAwKpAQSpAQD9IkI2AAACUU/qKLQ+owEAzgGe" +
            "AcyOQjKYAQIDPLCAgICAAASSgICAgAAgGEWjAoBDAENhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFh" +
            "YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhMAEAAw/HRF7hgPi1n9YrQzcIvFfN+jTfBqtdBdSTB3cP" +
            "HY6AU+o1Zx1w8S1La5wanAoDAnJlmKaCfNoBHXdWUQMFBAA="
    )

    private fun withArchive(
        passwords: List<String> = listOf("password"), isForData: Boolean = true,
        read: (SeekableByteChannel, RarAccess) -> Unit
    ) {
        val file = folder.newFile().apply { writeBytes(archive) }
        FileChannels.from(file.inputStream().channel).use { source ->
            val (channel, rar) = RarAccess.open(source, longArrayOf(0, source.size()), passwords, null, isForData)
            read(channel, checkNotNull(rar))
        }
    }

    @Test
    fun firstReadIncludesTheMainAndFileHeadersButNotThePayload() {
        for (isForData in listOf(false, true)) withArchive(isForData = isForData) { channel, _ ->
            val bytes = ByteArray(ReadAhead.MIN_SIZE)
            val headers = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val count = channel.read(headers)
            // libarchive 3.8.8 reads ahead across the end of the eight-byte main header.
            assertEquals(8 + 8 + 101, count)
            assertArrayEquals(archive.copyOf(8), bytes.copyOf(8))
            for (start in listOf(8, 16)) {
                val crc = CRC32().apply { update(bytes, start + 4, 1 + bytes[start + 4]) }
                assertEquals(headers.getInt(start), crc.value.toInt())
            }
            val slice = ByteArray(19)
            assertEquals(17, channel.position(6).read(ByteBuffer.wrap(slice, 1, 17)))
            assertArrayEquals(bytes.copyOfRange(6, 23), slice.copyOfRange(1, 18))

            // The last padding block also needs lookahead into the following end header.
            channel.position(count + if (isForData) 33L else 48L)
            headers.clear()
            assertEquals(channel.size() - channel.position(), channel.read(headers).toLong())
            assertEquals(-1, channel.read(headers))
        }
    }

    @Test
    fun keyedChecksumStillVerifiesTheUnpackedContents() = withArchive { _, rar ->
        assertFalse(checkNotNull(rar.fileAt(0)).isPasswordUnsure)
        val contents = "This is from b.txt".toByteArray()
        assertArrayEquals(contents, rar.open(contents.inputStream(), 0, false).readBytes())
        contents[0]++
        assertThrows(RarDecryptor.ChecksumException::class.java) {
            rar.open(contents.inputStream(), 0, false).readBytes()
        }
    }

    @Test
    fun missingAndIncorrectPasswordsKeepTheEntryLocked() {
        for (passwords in listOf(emptyList(), listOf("wrong"))) withArchive(passwords) { _, rar ->
            assertNull(rar.fileAt(0))
            val error = assertThrows(ArchiveException::class.java) {
                rar.open(archive.inputStream(), 0, true).read()
            }
            assertTrue(error.isAboutPassword)
            assertEquals(passwords.isNotEmpty(), error.message == "Incorrect passphrase")
        }
    }

    @Test
    fun damagedHeaderIsNotMistakenForAnUnencryptedArchiveOrABadPassword() {
        archive[26]++ // File header CRC.
        val probe = ArchiveFormatFallback(ArchiveMagic.RAR5)
        val error = assertThrows(ArchiveException::class.java) {
            probe.read { withArchive { _, _ -> error("Must not return the encrypted source") } }
        }
        assertFalse(probe.alternatives)
        assertTrue(error.isFinalArchiveError)
        assertFalse(error.isAboutPassword)
        assertTrue(error.cause is IOException)
        assertEquals("RAR: damaged header", error.message)
    }
}
