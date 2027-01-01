package me.zhanghai.android.files.provider.archive.archiver

import androidx.annotation.Keep
import me.zhanghai.android.files.filejob.NativeExtractor
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

/** Native 7z writes a seekable temporary file; only finish() makes it publishable. */
@Keep
internal class EncryptedSevenZipWriter(
    file: File,
    password: String,
    encryptHeaders: Boolean = true,
    level: Int = CompressionLevels.LIBARCHIVE_DEFAULT
) : Closeable {
    private var handle: Long
    private var failed = false
    private var adding = false

    init {
        require(password.isNotEmpty())
        require(level in -1..9)
        if (!NativeExtractor.isAvailable) throw IOException("Native 7z encryption is unavailable")
        checkInterrupted()
        handle = nativeCall {
            nativeOpen(file.absolutePath, password, encryptHeaders, level)
        }
        if (handle == 0L) throw IOException("Cannot open native 7z writer")
    }

    fun add(
        name: String,
        size: Long,
        mtimeMillis: Long,
        mode: Int,
        type: Int,
        input: InputStream?,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ) {
        ensureWritable()
        checkInterrupted()
        val progress = input?.let { SevenZipProgressInputStream(it, intervalMillis, listener) }
        failed = true
        adding = true
        try {
            nativeCall { nativeAdd(handle, name, size, mtimeMillis, mode, type, progress) }
            checkInterrupted()
            progress?.finishProgress()
            failed = false
        } finally {
            adding = false
        }
    }

    fun finish() {
        ensureWritable()
        checkInterrupted()
        // nativeClose consumes the session even if finalizing it throws.
        val current = handle
        handle = 0
        nativeCall { nativeClose(current, true) }
        checkInterrupted()
    }

    override fun close() {
        if (adding) throw IOException("7z writer is busy")
        val current = handle
        handle = 0
        if (current != 0L) nativeCall { nativeClose(current, false) }
    }

    private fun ensureWritable() {
        if (handle == 0L || failed) throw IOException("7z writer is closed or failed")
    }

    private fun <T> nativeCall(block: () -> T): T = try {
        block()
    } catch (e: LinkageError) {
        throw IOException("Native 7z encryption is unavailable", e)
    }

    private external fun nativeOpen(path: String, password: String, encryptHeaders: Boolean, level: Int): Long
    private external fun nativeAdd(
        handle: Long, name: String, size: Long, mtimeMillis: Long, mode: Int, type: Int, input: InputStream?
    )
    private external fun nativeClose(handle: Long, finish: Boolean)
}

/** Native pulls the stream; report increments, not cumulative bytes, like copyTo(). */
internal class SevenZipProgressInputStream(
    input: InputStream,
    private val intervalMillis: Long,
    private val listener: ((Long) -> Unit)?
) : FilterInputStream(input) {
    private var pending = 0L
    private var lastProgressMillis = System.currentTimeMillis()

    override fun read(): Int {
        checkInterrupted()
        val value = `in`.read()
        checkInterrupted()
        if (value != -1) report(1)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        checkInterrupted()
        val count = `in`.read(buffer, offset, length)
        checkInterrupted()
        if (count > 0) report(count.toLong())
        return count
    }

    private fun report(count: Long) {
        pending += count
        val now = System.currentTimeMillis()
        if (listener != null && now >= lastProgressMillis + intervalMillis) {
            finishProgress()
            lastProgressMillis = now
        }
    }

    fun finishProgress() {
        listener?.invoke(pending)
        pending = 0
    }
}

private fun checkInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
}
