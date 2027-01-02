/*
 * Copyright (c) 2023 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.system.OsConstants
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.Charset
import java.time.Instant
import java8.nio.channels.SeekableByteChannel
import java8.nio.charset.StandardCharsets
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.provider.common.PosixFileMode
import me.zhanghai.android.files.provider.common.PosixFileModeBit
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.common.PosixGroup
import me.zhanghai.android.files.provider.common.PosixUser
import me.zhanghai.android.files.provider.common.toByteString
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException

class ReadArchive : Closeable {
    private val archive = Archive.readNew()
    private val streamSanitizer = ArchiveSecuritySanitizer.StreamSanitizer()
    private val readAhead = ReadAhead()
    private val dataBuffer by lazy { ByteBuffer.allocateDirect(ReadAhead.MAX_SIZE) }
    private var pendingEntry: Long? = null
    private var rawFilter = Archive.FILTER_NONE
    private val rar: RarAccess?
    private var entryIndex = -1
    private var isEntryLocked = false

    @Throws(ArchiveException::class)
    internal constructor(
        inputStream: InputStream,
        passwords: List<String>,
        probe: ArchiveFormatFallback = ArchiveFormatFallback(ArchiveMagic.UNKNOWN),
        rar: RarAccess? = null
    ) {
        this.rar = rar
        var successful = false
        try {
            Archive.setCharset(archive, StandardCharsets.UTF_8.name().toByteArray())
            ArchiveSecurityManager.configureSecureFormats(archive, probe)
            val sanitizeTar = probe.accepts(Archive.FORMAT_TAR)
            Archive.readSetCallbackData(archive, null)
            val buffer = ByteBuffer.allocate(ReadAhead.MAX_SIZE)
            Archive.readSetReadCallback<Any?>(archive) { _, _ ->
                buffer.clear()
                val size = readAhead.next()
                val bytesRead = try {
                    var total = 0
                    while (total < size) {
                        val read = inputStream.read(buffer.array(), total, size - total)
                        if (read == -1) break
                        total += read
                        if (total > 0) break
                    }
                    if (total > 0) total else -1
                } catch (e: IOException) {
                    throw e.toArchiveException("InputStream.read")
                }
                if (bytesRead > 0) {
                    if (sanitizeTar) streamSanitizer.sanitizeChunk(buffer.array(), 0, bytesRead)
                    buffer.limit(bytesRead)
                    buffer
                } else {
                    null
                }
            }
            Archive.readSetSkipCallback<Any?>(archive) { _, _, request ->
                readAhead.onJump()
                try {
                    inputStream.skip(request)
                } catch (e: IOException) {
                    throw e.toArchiveException("InputStream.skip")
                }
            }
            for (password in passwords) {
                Archive.readAddPassphrase(archive, password.toByteArray())
            }
            Archive.readOpen1(archive)
            successful = true
        } finally {
            if (!successful) {
                close()
            }
        }
    }

    @Throws(ArchiveException::class)
    internal constructor(
        channel: SeekableByteChannel,
        passwords: List<String>,
        probe: ArchiveFormatFallback = ArchiveFormatFallback(ArchiveMagic.UNKNOWN),
        rar: RarAccess? = null
    ) {
        this.rar = rar
        val dzip = channel as? DzipChannel
        var successful = false
        try {
            Archive.setCharset(archive, StandardCharsets.UTF_8.name().toByteArray())
            if (dzip != null) {
                // The translated records can only be ZIP. Never accept a raw "data" fallback.
                Archive.readSupportFormatZip(archive)
            } else {
                ArchiveSecurityManager.configureSecureFormats(archive, probe)
            }
            val sanitizeTar = dzip == null && probe.accepts(Archive.FORMAT_TAR)
            Archive.readSetCallbackData(archive, null)
            val buffer = ByteBuffer.allocateDirect(ReadAhead.MAX_SIZE)
            Archive.readSetReadCallback<Any?>(archive) { _, _ ->
                buffer.clear()
                buffer.limit(readAhead.next())
                val bytesRead = try {
                    var total = 0
                    while (buffer.hasRemaining()) {
                        val read = channel.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > 0) break
                    }
                    if (total > 0) total else -1
                } catch (e: Throwable) {
                    throw e.toArchiveException("SeekableByteChannel.read")
                }
                if (bytesRead > 0) {
                    buffer.flip()
                    if (sanitizeTar) streamSanitizer.sanitizeDirectChunk(buffer)
                    buffer
                } else {
                    null
                }
            }
            Archive.readSetSkipCallback<Any?>(archive) { _, _, request ->
                readAhead.onJump()
                try {
                    val target = channel.position() + request
                    if (target < 0) {
                        throw ArchiveException(OsConstants.EINVAL, "Skip to negative offset: $target")
                    }
                    channel.position(target)
                } catch (e: ArchiveException) {
                    throw e
                } catch (e: Throwable) {
                    throw e.toArchiveException("SeekableByteChannel.position")
                }
                request
            }
            Archive.readSetSeekCallback<Any?>(archive) { _, _, offset, whence ->
                streamSanitizer.reset()
                readAhead.onJump()
                val newPosition: Long
                try {
                    newPosition = when (whence) {
                        OsConstants.SEEK_SET -> offset
                        OsConstants.SEEK_CUR -> channel.position() + offset
                        OsConstants.SEEK_END -> channel.size() + offset
                        else -> throw ArchiveException(
                            Archive.ERRNO_FATAL,
                            "Unknown whence $whence"
                        )
                    }
                    if (newPosition < 0) {
                        throw ArchiveException(OsConstants.EINVAL, "Seek to negative offset: $newPosition")
                    }
                    channel.position(newPosition)
                } catch (e: ArchiveException) {
                    throw e
                } catch (e: Throwable) {
                    throw e.toArchiveException("SeekableByteChannel.position")
                }
                newPosition
            }
            for (password in passwords) {
                Archive.readAddPassphrase(archive, dzip?.passphrase(password) ?: password.toByteArray())
            }
            Archive.readOpen1(archive)
            successful = true
        } finally {
            if (!successful) {
                close()
            }
        }
    }

    private fun Throwable.toArchiveException(message: String): ArchiveException =
        when (this) {
            is ArchiveException -> this
            is InterruptedIOException -> ArchiveException(OsConstants.EINTR, message, this)
            is ClosedByInterruptException -> {
                // As Path.newInputStream() does.
                Thread.interrupted()
                ArchiveException(OsConstants.EINTR, message, this)
            }
            else -> ArchiveException(Archive.ERRNO_FATAL, "$message: ${this.message ?: javaClass.simpleName}", this)
        }

    /** Probe before exposing entries or output, retaining the first header for the caller. */
    @Throws(ArchiveException::class)
    internal fun readFirstHeader() {
        check(pendingEntry == null)
        pendingEntry = Archive.readNextHeader(archive)
        val format = Archive.format(archive) and Archive.FORMAT_BASE_MASK
        // libarchive accepts just one zero block as EOF. An empty TAR needs two; otherwise a
        // compressed file starting with 512 zeros would silently produce no files.
        if (pendingEntry == 0L && format == Archive.FORMAT_TAR && Archive.filterBytes(archive, 0) < 1024) {
            throw ArchiveFormatFallback.InvalidHeader(ArchiveMagic.TAR)
        }
        if (format == Archive.FORMAT_RAW || format == Archive.FORMAT_EMPTY) {
            // RAW accepts arbitrary input, including a truncated header or an ordinary text file.
            rawFilter = Archive.filterCode(archive, 0)
            if (rawFilter == Archive.FILTER_NONE) {
                throw ArchiveException(Archive.ERRNO_FAILED, "Unrecognized archive format")
            }
        }
    }

    @Throws(ArchiveException::class)
    fun readEntry(charset: Charset): Entry? {
        val entry = pendingEntry?.also { pendingEntry = null } ?: Archive.readNextHeader(archive)
        if (entry == 0L) {
            return null
        }
        val nameUtf8 = ArchiveEntry.pathnameUtf8(entry)
        val rawName = if (nameUtf8 == null) ArchiveEntry.pathname(entry) else null
        val name =
            getEntryString(nameUtf8, rawName, charset)
                ?: throw ArchiveException(
                    Archive.ERRNO_FATAL, "pathname == null && pathnameUtf8 == null"
                )
        ++entryIndex
        isEntryLocked = ArchiveEntry.isEncrypted(entry)
        val isEncrypted = isEntryLocked || rar?.fileAt(entryIndex) != null
        val stat = ArchiveEntry.stat(entry)
        val lastModifiedTime = if (ArchiveEntry.mtimeIsSet(entry)) {
            FileTime.from(
                Instant.ofEpochSecond(stat.stMtim.tvSec, stat.stMtim.tvNsec)
            )
        } else {
            null
        }
        val lastAccessTime = if (ArchiveEntry.atimeIsSet(entry)) {
            FileTime.from(
                Instant.ofEpochSecond(stat.stAtim.tvSec, stat.stAtim.tvNsec)
            )
        } else {
            null
        }
        val creationTime = if (ArchiveEntry.birthtimeIsSet(entry)) {
            FileTime.from(
                Instant.ofEpochSecond(
                    ArchiveEntry.birthtime(entry), ArchiveEntry.birthtimeNsec(entry)
                )
            )
        } else {
            null
        }
        val type = PosixFileType.fromMode(stat.stMode)
        val size = stat.stSize
        // TODO: There's no way to know if UID/GID is unset or root.
        val owner = PosixUser(
            stat.stUid, getEntryString(
                ArchiveEntry.unameUtf8(entry), ArchiveEntry.uname(entry), charset
            )?.toByteString()
        )
        val group = PosixGroup(
            stat.stGid, getEntryString(
                ArchiveEntry.gnameUtf8(entry), ArchiveEntry.gname(entry), charset
            )?.toByteString()
        )
        val mode = PosixFileMode.fromInt(stat.stMode)
        val linkUtf8 = ArchiveEntry.symlinkUtf8(entry)
        val rawLink = if (linkUtf8 == null) ArchiveEntry.symlink(entry) else null
        val symbolicLinkTarget = getEntryString(linkUtf8, rawLink, charset)
        return Entry(
            name, isEncrypted, lastModifiedTime, lastAccessTime, creationTime, type, size, owner,
            group, mode, symbolicLinkTarget
        ).also {
            it.rawFilter = rawFilter
            it.rawName = rawName
            it.rawSymbolicLinkTarget = rawLink
        }
    }

    private fun getEntryString(stringUtf8: String?, string: ByteArray?, charset: Charset): String? =
        stringUtf8 ?: string?.toString(charset)

    @Throws(ArchiveException::class)
    fun newDataInputStream(): InputStream {
        val data = ArchiveDataInputStream(dataBuffer) { Archive.readData(archive, it) }
        return rar?.open(data, entryIndex, isEntryLocked) ?: data
    }

    @Throws(ArchiveException::class)
    override fun close() {
        Archive.readFree(archive)
    }

    class Entry(
        val name: String,
        val isEncrypted: Boolean,
        val lastModifiedTime: FileTime?,
        val lastAccessTime: FileTime?,
        val creationTime: FileTime?,
        val type: PosixFileType,
        val size: Long,
        val owner: PosixUser?,
        val group: PosixGroup?,
        val mode: Set<PosixFileModeBit>,
        val symbolicLinkTarget: String?
    ) {
        /** Whether the archive has another entry for the same path. */
        internal var hasNamesake = false

        /** Even an empty, unencrypted entry may live behind an encrypted 7z header. */
        internal var requiresNativeSevenZip = false

        /** A single decoded stream, as distinct from an archive containing a file named "data". */
        internal var rawFilter = Archive.FILTER_NONE

        /** Reopen an entry with the same readers that found it when its signature was misleading. */
        internal var formatFallback: ArchiveFormatFallback? = null

        /** The name as the archive has it, when it doesn't say that it's UTF-8 and it isn't. */
        internal var rawName: ByteArray? = null

        internal var rawSymbolicLinkTarget: ByteArray? = null

        /** What the archive's names were read with, when it isn't what the settings say. */
        internal var nameCharset: Charset? = null

        internal fun withNameCharset(charset: Charset): Entry =
            Entry(
                rawName?.toString(charset) ?: name, isEncrypted, lastModifiedTime, lastAccessTime,
                creationTime, type, size, owner, group, mode,
                rawSymbolicLinkTarget?.toString(charset) ?: symbolicLinkTarget
            ).also {
                it.hasNamesake = hasNamesake
                it.requiresNativeSevenZip = requiresNativeSevenZip
                it.rawFilter = rawFilter
                it.formatFallback = formatFallback
                it.rawName = rawName
                it.rawSymbolicLinkTarget = rawSymbolicLinkTarget
                it.nameCharset = charset
            }

        val isDirectory: Boolean
            get() = type == PosixFileType.DIRECTORY

        val isSymbolicLink: Boolean
            get() = type == PosixFileType.SYMBOLIC_LINK
    }
}
