package me.zhanghai.android.files.provider.archive.archiver

import me.zhanghai.android.files.provider.archive.isFinalArchiveError
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveException
import java.io.InterruptedIOException

/** One probe per logical archive, shared by seeking, streaming and entry lookup. */
internal class ArchiveFormatFallback(val magic: ArchiveMagic) {
    /** A decoder claimed the input but its first header did not validate. */
    class InvalidHeader(val reader: ArchiveMagic) :
        ArchiveException(Archive.ERRNO_FAILED, "Invalid ${reader.name} header")

    var rejected: ArchiveMagic? = null
        private set

    val alternatives: Boolean get() = rejected != null

    fun accepts(format: Int): Boolean = if (alternatives) {
        format != rejected?.format
    } else {
        magic.format == null || format == magic.format
    }

    // A bare compression stream needs RAW for its decoded contents. Never allow it as a
    // substitute for a failed container, or for the untranslated bytes of a DZIP.
    val allowRaw: Boolean
        get() = magic.format == null && magic != ArchiveMagic.MDICT &&
            (!alternatives || rejected?.format != null && magic.filter != null)

    fun <T> read(attempt: () -> T): T {
        try {
            return attempt()
        } catch (first: ArchiveException) {
            if (alternatives || first.isFinalArchiveError || first.cause != null) throw first
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            rejected = when {
                first is InvalidHeader -> first.reader
                magic == ArchiveMagic.DZIP -> throw first // A validated DZIP needs its translated channel.
                magic.format != null || magic.filter != null -> magic
                else -> throw first // All registered readers already bid on the unknown signature.
            }
            try {
                return attempt()
            } catch (last: Exception) {
                if (last !== first) last.addSuppressed(first)
                throw last
            }
        }
    }
}
