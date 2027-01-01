package me.zhanghai.android.files.provider.archive.archiver

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveFormatFallbackTest {
    @Test
    fun identifiesContainerAndFilterSignaturesEvenWithOneByteReads() {
        val cases = listOf(
            "504b0304" to ArchiveMagic.ZIP, "504b0506" to ArchiveMagic.ZIP,
            "504b0708" to ArchiveMagic.ZIP, "504b0606" to ArchiveMagic.ZIP,
            "55410304" to ArchiveMagic.DZIP, "55410506" to ArchiveMagic.DZIP,
            "377abcaf271c" to ArchiveMagic.SEVEN_Z, "526172211a0700" to ArchiveMagic.RAR,
            "526172211a070100" to ArchiveMagic.RAR5, "303730373031" to ArchiveMagic.CPIO,
            "edabeedb" to ArchiveMagic.RPM,
            "213c617263683e0a" to ArchiveMagic.AR, "4d534346" to ArchiveMagic.CAB,
            "77662d6c68352d" to ArchiveMagic.LHA, "574152432f" to ArchiveMagic.WARC,
            "1f8b" to ArchiveMagic.GZIP, "425a68" to ArchiveMagic.BZIP2,
            "fd377a585a00" to ArchiveMagic.XZ, "28b52ffd" to ArchiveMagic.ZSTD,
            "5d00008000ffffffffffffffff00" to ArchiveMagic.LZMA,
            "5d00000000ffffffffffffffff00" to ArchiveMagic.UNKNOWN,
            "04224d18" to ArchiveMagic.LZ4, "4c5a4950" to ArchiveMagic.LZIP,
            "1f9d" to ArchiveMagic.COMPRESS, "526172211a0701" to ArchiveMagic.UNKNOWN,
            "377abcaf27" to ArchiveMagic.UNKNOWN, "" to ArchiveMagic.UNKNOWN
        )
        for ((signature, expected) in cases) {
            val bytes = signature.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val input = object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(1, len))
            }
            assertEquals(signature, expected, ArchiveMagic.read(input))
        }
    }

    @Test
    fun recognizesTarByOffsetOrLegacyChecksumAndIsoByItsDescriptor() {
        val tar = ByteArray(512)
        "file.txt".toByteArray().copyInto(tar)
        tar.fill(32, 148, 156)
        tar.sumOf { it.toInt() }.toString(8).padStart(6, '0').toByteArray().copyInto(tar, 148)
        assertEquals(ArchiveMagic.TAR, ArchiveMagic.detect(tar))
        tar[0]++
        assertEquals(ArchiveMagic.UNKNOWN, ArchiveMagic.detect(tar))
        "ustar".toByteArray().copyInto(tar, 257)
        assertEquals(ArchiveMagic.TAR, ArchiveMagic.detect(tar))
        val iso = ByteArray(0x8001) + "CD001".toByteArray()
        assertEquals(ArchiveMagic.ISO9660, ArchiveMagic.read(iso.inputStream()))
    }

    @Test
    fun nativeRoutingUsesDictionaryHeaderNotFileName() {
        for (tag in listOf("<Dictionary  ", "<Library_Data")) {
            val header = ByteBuffer.allocate(30).putInt(50).put(tag.toByteArray(Charsets.UTF_16LE))
            assertEquals(ArchiveMagic.MDICT, ArchiveMagic.detect(header.array()))
            header.putInt(0, -1)
            assertEquals(ArchiveMagic.UNKNOWN, ArchiveMagic.detect(header.array()))
        }
        assertTrue(ArchiveMagic.MDICT.nativeCandidate)
        assertTrue(ArchiveMagic.SEVEN_Z.nativeCandidate)
        assertFalse(ArchiveMagic.DZIP.nativeCandidate)
        assertFalse(ArchiveMagic.RAR5.nativeCandidate)
    }

    @Test
    fun everyContainerIsPreferredThenExcludedFromTheOtherBidders() {
        val formats = ArchiveMagic.entries.mapNotNull { it.format }.distinct()
        for (magic in ArchiveMagic.entries.filter { it.format != null && it != ArchiveMagic.DZIP }) {
            val probe = ArchiveFormatFallback(magic)
            val attempts = mutableListOf<List<Int>>()
            val actual = probe.read {
                attempts.add(formats.filter(probe::accepts))
                assertFalse(probe.allowRaw)
                if (!probe.alternatives) throw ArchiveException(-1, "Damaged header")
                "decoded"
            }
            assertEquals("decoded", actual)
            assertEquals(listOf(listOf(magic.format), formats.filterNot { it == magic.format }), attempts)
            assertSame(magic, probe.rejected)
        }
    }

    @Test
    fun decodedSingleFileIsAllowedButFailedCompressionCannotExposeTheInput() {
        val probe = ArchiveFormatFallback(ArchiveMagic.GZIP)
        assertTrue(probe.accepts(Archive.FORMAT_TAR))
        assertTrue(probe.allowRaw)
        probe.read {
            if (!probe.alternatives) throw ArchiveException(-1, "Invalid gzip header")
            assertTrue(probe.accepts(Archive.FORMAT_ZIP))
            assertFalse(probe.allowRaw)
        }
    }

    @Test
    fun falseTarInsideGzipRetainsTheOuterDecoder() {
        val probe = ArchiveFormatFallback(ArchiveMagic.GZIP)
        probe.read {
            if (!probe.alternatives) throw ArchiveFormatFallback.InvalidHeader(ArchiveMagic.TAR)
            assertSame(ArchiveMagic.TAR, probe.rejected)
            assertFalse(probe.accepts(Archive.FORMAT_TAR))
            assertTrue(probe.allowRaw)
        }
    }

    @Test
    fun validatedDzipCannotFallThroughToTheUntranslatedBytes() {
        val probe = ArchiveFormatFallback(ArchiveMagic.DZIP)
        assertThrows(ArchiveException::class.java) {
            probe.read { throw ArchiveException(-1, "ZIP data error") }
        }
        assertFalse(probe.alternatives)
        probe.read {
            if (!probe.alternatives) throw ArchiveFormatFallback.InvalidHeader(ArchiveMagic.DZIP)
            assertFalse(probe.allowRaw)
            assertFalse(probe.accepts(Archive.FORMAT_ZIP))
            assertTrue(probe.accepts(Archive.FORMAT_TAR))
        }
    }

    @Test
    fun unknownSignatureAlreadyTriesAllFormats() {
        val probe = ArchiveFormatFallback(ArchiveMagic.UNKNOWN)
        assertTrue(ArchiveMagic.entries.mapNotNull { it.format }.all(probe::accepts))
        var attempts = 0
        assertThrows(ArchiveException::class.java) {
            probe.read { ++attempts; throw ArchiveException(-1, "Not an archive") }
        }
        assertEquals(1, attempts)
    }

    @Test
    fun onlyOneRetryEvenForNestedReadsAndBothErrorsAreKept() {
        val probe = ArchiveFormatFallback(ArchiveMagic.CAB)
        val first = ArchiveException(-1, "Not CAB")
        val last = ArchiveException(-1, "Unrecognized archive format")
        val events = mutableListOf<String>()
        val error = assertThrows(ArchiveException::class.java) {
            probe.read {
                probe.read {
                    val mode = if (probe.alternatives) "other" else "cab"
                    events += "open:$mode"
                    Closeable { events += "close:$mode" }.use { throw if (probe.alternatives) last else first }
                }
            }
        }
        assertSame(last, error)
        assertEquals(listOf(first), error.suppressed.toList())
        assertEquals(listOf("open:cab", "close:cab", "open:other", "close:other"), events)
    }

    @Test
    fun nullAndSuccessDoNotConsumeRetry() {
        val probe = ArchiveFormatFallback(ArchiveMagic.RAR)
        assertEquals("opened", probe.read { "opened" })
        assertNull(probe.read<String?> { null })
        assertFalse(probe.alternatives)
    }

    @Test
    fun passwordCancellationAndProviderErrorsDoNotChangeFormats() {
        for (error in listOf(
            ArchiveException(-1, "Incorrect passphrase"), ArchiveException(-1, "Password required"),
            ArchiveException(-1, "Passphrase required for this entry"), InterruptedIOException(),
            IOException("provider"), SecurityException(), ArchiveException(-30, "read", IOException())
        )) {
            val probe = ArchiveFormatFallback(ArchiveMagic.SEVEN_Z)
            var attempts = 0
            assertSame(error, assertThrows(Exception::class.java) {
                probe.read { ++attempts; throw error }
            })
            assertEquals(1, attempts)
            assertFalse(probe.alternatives)
        }
    }
}
