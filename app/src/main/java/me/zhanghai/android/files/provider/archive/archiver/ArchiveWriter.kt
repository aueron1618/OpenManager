/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import java8.nio.channels.SeekableByteChannel
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.common.PosixFileAttributes
import me.zhanghai.android.files.provider.common.PosixFileMode
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.common.copyTo
import me.zhanghai.android.files.provider.common.getLastModifiedTime
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.newOutputStream
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.common.readSymbolicLinkByteString
import me.zhanghai.android.files.provider.common.size
import me.zhanghai.android.files.provider.common.toInt
import me.zhanghai.android.libarchive.Archive
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException

class ArchiveWriter @Throws(IOException::class) constructor(
    private val channel: SeekableByteChannel,
    format: Int,
    filter: Int,
    password: String?,
    level: Int = CompressionLevels.LIBARCHIVE_DEFAULT
) : Closeable {
    private val archive: WriteArchive?
    private val encryptedArchive: EncryptedSevenZipWriter?
    private val temporaryFile: File?

    init {
        if (format == Archive.FORMAT_7ZIP && password != null) {
            require(filter == Archive.FILTER_NONE)
            val temporary = File.createTempFile("encrypted-7z-", ".7z", application.cacheDir)
            try {
                encryptedArchive = EncryptedSevenZipWriter(temporary, password, true, level)
            } catch (e: Throwable) {
                temporary.delete()
                throw e
            }
            temporaryFile = temporary
            archive = null
        } else {
            archive = WriteArchive(channel, format, filter, password, level)
            encryptedArchive = null
            temporaryFile = null
        }
    }

    @Throws(IOException::class)
    fun write(file: Path, entryName: Path, intervalMillis: Long, listener: ((Long) -> Unit)?) {
        val name = entryName.toString()
        val lastModifiedTime = file.getLastModifiedTime(LinkOption.NOFOLLOW_LINKS)
        val lastAccessTime = null
        val creationTime = null
        val attributes = file.readAttributes(
            BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
        val type = when {
            attributes is PosixFileAttributes -> attributes.type()
            attributes.isDirectory -> PosixFileType.DIRECTORY
            attributes.isSymbolicLink -> PosixFileType.SYMBOLIC_LINK
            else -> PosixFileType.REGULAR_FILE
        }
        val size = file.size(LinkOption.NOFOLLOW_LINKS)
        val posixAttributes = attributes as? PosixFileAttributes
        val owner = posixAttributes?.owner()
        val group = posixAttributes?.group()
        val mode = posixAttributes?.mode() ?: when {
            attributes.isDirectory -> PosixFileMode.DIRECTORY_DEFAULT
            attributes.isSymbolicLink -> PosixFileMode.SYMBOLIC_LINK_DEFAULT
            else -> PosixFileMode.FILE_DEFAULT
        }
        val symbolicLinkTarget = if (attributes.isSymbolicLink) {
            file.readSymbolicLinkByteString()
        } else {
            null
        }
        encryptedArchive?.let { encrypted ->
            when (type) {
                PosixFileType.REGULAR_FILE -> file.newInputStream(LinkOption.NOFOLLOW_LINKS).use {
                    encrypted.add(name, size, lastModifiedTime.toMillis(), mode.toInt(), 0, it,
                        intervalMillis, listener)
                }
                PosixFileType.DIRECTORY -> {
                    encrypted.add(name, 0, lastModifiedTime.toMillis(), mode.toInt(), 1, null,
                        intervalMillis, null)
                    listener?.invoke(attributes.size())
                }
                PosixFileType.SYMBOLIC_LINK -> {
                    val target = checkNotNull(symbolicLinkTarget).toBytes()
                    ByteArrayInputStream(target).use {
                        encrypted.add(name, target.size.toLong(), lastModifiedTime.toMillis(),
                            mode.toInt(), 2, it, intervalMillis, null)
                    }
                    listener?.invoke(attributes.size())
                }
                else -> throw IOException("Unsupported 7z entry type: $type")
            }
            return
        }
        val archive = checkNotNull(archive)
        archive.Entry(
            name, lastModifiedTime, lastAccessTime, creationTime, type, size, owner, group, mode,
            symbolicLinkTarget?.toString()
        ).use { archive.writeEntry(it) }
        if (type == PosixFileType.REGULAR_FILE) {
            file.newInputStream(LinkOption.NOFOLLOW_LINKS).use { inputStream ->
                inputStream.copyTo(archive.newDataOutputStream(), intervalMillis, listener)
            }
        } else {
            listener?.invoke(attributes.size())
        }
    }

    /** Called only after all entries succeed. SplitWriteChannel cuts this finalized file. */
    @Throws(IOException::class)
    fun finish() {
        val encrypted = encryptedArchive ?: return
        encrypted.finish()
        checkNotNull(temporaryFile).inputStream().use {
            // Publishing is a second phase, not additional source-file progress.
            it.copyTo(channel.newOutputStream(), 100, null)
        }
    }

    @Throws(IOException::class)
    override fun close() {
        try {
            archive?.close()
            encryptedArchive?.close()
        } finally {
            temporaryFile?.delete()
        }
    }
}
