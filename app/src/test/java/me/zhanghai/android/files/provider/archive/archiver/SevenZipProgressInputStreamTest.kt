package me.zhanghai.android.files.provider.archive.archiver

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class SevenZipProgressInputStreamTest {
    @Test
    fun progressUsesIncrementsAndFlushesTheRemainder() {
        val increments = mutableListOf<Long>()
        val input = SevenZipProgressInputStream(ByteArrayInputStream(ByteArray(7)), 0, increments::add)
        assertEquals(1, input.read(ByteArray(1)))
        assertEquals(2, input.read(ByteArray(2)))
        assertEquals(4, input.read(ByteArray(10)))
        assertEquals(-1, input.read())
        input.finishProgress()
        assertEquals(listOf(1L, 2L, 4L, 0L), increments)
    }

    @Test
    fun pendingProgressIsFlushedOnceWithoutDoubleCounting() {
        val increments = mutableListOf<Long>()
        val input = SevenZipProgressInputStream(ByteArrayInputStream(ByteArray(9)), 3_600_000, increments::add)
        assertEquals(9, input.read(ByteArray(20)))
        assertEquals(emptyList<Long>(), increments)
        input.finishProgress()
        input.finishProgress()
        assertEquals(listOf(9L, 0L), increments)
    }

    @Test
    fun shortReadsAndSingleByteReadsPreserveData() {
        val expected = ByteArray(37) { it.toByte() }
        val source = object : ByteArrayInputStream(expected) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, minOf(length, 2))
        }
        val increments = mutableListOf<Long>()
        val input = SevenZipProgressInputStream(source, 0, increments::add)
        val first = input.read().toByte()
        val actual = byteArrayOf(first) + input.readBytes()
        input.finishProgress()
        assertArrayEquals(expected, actual)
        assertEquals(expected.size.toLong(), increments.sum())
    }

    @Test
    fun ioFailureIsNotReplaced() {
        val failure = IOException("source unavailable")
        val source = object : InputStream() {
            override fun read(): Int = throw failure
        }
        val input = SevenZipProgressInputStream(source, 0, null)
        assertSame(failure, assertThrows(IOException::class.java) { input.read(ByteArray(1)) })
    }

    @Test
    fun cancellationBeforeReadNeverTouchesTheSource() {
        var reads = 0
        val source = object : InputStream() {
            override fun read(): Int { ++reads; return 0 }
        }
        val input = SevenZipProgressInputStream(source, 0, null)
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedIOException::class.java) { input.read(ByteArray(1)) }
        } finally {
            Thread.interrupted()
        }
        assertEquals(0, reads)
    }

    @Test
    fun cancellationDuringReadDoesNotReportSuccessfulProgress() {
        val increments = mutableListOf<Long>()
        val source = object : InputStream() {
            override fun read(): Int {
                Thread.currentThread().interrupt()
                return 0
            }
        }
        val input = SevenZipProgressInputStream(source, 0, increments::add)
        try {
            assertThrows(InterruptedIOException::class.java) { input.read(ByteArray(1)) }
        } finally {
            Thread.interrupted()
        }
        assertEquals(emptyList<Long>(), increments)
    }
}
