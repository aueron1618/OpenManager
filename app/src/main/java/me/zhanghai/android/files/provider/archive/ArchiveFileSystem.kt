/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive

import android.content.Context
import android.os.Parcel
import android.os.Parcelable
import java8.nio.file.ClosedFileSystemException
import java8.nio.file.FileStore
import java8.nio.file.FileSystem
import java8.nio.file.NoSuchFileException
import java8.nio.file.NotDirectoryException
import java8.nio.file.NotLinkException
import java8.nio.file.Path
import java8.nio.file.PathMatcher
import java8.nio.file.WatchService
import java8.nio.file.attribute.UserPrincipalLookupService
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.coil.ArchiveThumbnailPolicy
import me.zhanghai.android.files.settings.ArchivePasswordStore
import me.zhanghai.android.files.provider.archive.archiver.ArchiveReader
import me.zhanghai.android.files.provider.archive.archiver.ForwardEntryReader
import me.zhanghai.android.files.provider.archive.archiver.ReadArchive
import me.zhanghai.android.files.provider.common.ByteString
import me.zhanghai.android.files.provider.common.ByteStringBuilder
import me.zhanghai.android.files.provider.common.ByteStringListPathCreator
import me.zhanghai.android.files.provider.common.IsDirectoryException
import me.zhanghai.android.files.provider.common.toByteString
import me.zhanghai.android.libarchive.ArchiveException
import java.io.IOException
import java.io.InputStream

internal class ArchiveFileSystem(
    private val provider: ArchiveFileSystemProvider,
    val archiveFile: Path
) : FileSystem(), ByteStringListPathCreator, Parcelable {
    val rootDirectory = ArchivePath(this, SEPARATOR_BYTE_STRING)

    init {
        if (!rootDirectory.isAbsolute) {
            throw AssertionError("Root directory $rootDirectory must be absolute")
        }
        if (rootDirectory.nameCount != 0) {
            throw AssertionError("Root directory $rootDirectory must contain no names")
        }
    }

    val defaultDirectory: ArchivePath
        get() = rootDirectory

    private class Contents(
        val entries: Map<Path, ReadArchive.Entry>,
        val tree: Map<Path, List<Path>>
    )

    private val contents = RefreshableValue<Contents>()

    /** Held for an instant only, never while the archive is read: the main thread takes it. */
    private val stateLock = Any()

    private var isOpen = true

    private var passwords = listOf<String>()

    private val readableFileLock = Any()

    /** Where the archive is read from: itself, or its copy when it is inside another archive. */
    private var readableFile: Path = archiveFile

    @Throws(IOException::class)
    fun getEntry(path: Path): ReadArchive.Entry = getContents(path).getEntry(path)

    @Throws(IOException::class)
    private fun Contents.getEntry(path: Path): ReadArchive.Entry =
        entries[path] ?: throw NoSuchFileException(path.toString())

    @Throws(IOException::class)
    fun newInputStream(file: Path): InputStream {
        val entry = getEntry(file)
        if (entry.isDirectory) {
            throw IsDirectoryException(file.toString())
        }
        // Without a lock: getting to an entry may mean unpacking all that comes before it.
        val inputStream = try {
            ArchiveReader.newInputStream(getReadableFile(), passwordsSnapshot(), entry)
        } catch (e: ArchiveException) {
            throw e.toFileSystemOrInterruptedIOException(file)
        } ?: throw NoSuchFileException(file.toString())
        return ArchiveExceptionInputStream(inputStream, file)
    }

    /** For an archive that is unpacked in order; null when its entries are reached directly. */
    @Throws(IOException::class)
    fun newForwardReader(): ForwardEntryReader? =
        if (ArchiveThumbnailPolicy.canSkipEntries(getReadableFile())) {
            null
        } else {
            ForwardEntryReader { ArchiveReader.openForward(getReadableFile(), passwordsSnapshot()) }
        }

    @Throws(IOException::class)
    fun getDirectoryChildren(directory: Path): List<Path> {
        val contents = getContents(directory)
        if (!contents.getEntry(directory).isDirectory) {
            throw NotDirectoryException(directory.toString())
        }
        return contents.tree[directory]!!
    }

    @Throws(IOException::class)
    fun readSymbolicLink(link: Path): String {
        val entry = getEntry(link)
        if (!entry.isSymbolicLink) {
            throw NotLinkException(link.toString())
        }
        return entry.symbolicLinkTarget.orEmpty()
    }

    fun passwordsSnapshot(): List<String> = synchronized(stateLock) { passwords }

    fun addPassword(password: String) {
        synchronized(stateLock) {
            ensureOpen()
            passwords += password
        }
    }

    /** Called only after a password failure; keep the chosen password for the whole archive. */
    fun trySavedPassword(context: Context): Boolean {
        val saved = ArchivePasswordStore.list(context)
        return synchronized(stateLock) {
            ensureOpen()
            val next = nextSavedPassword(saved, passwords) ?: return false
            passwords += next
            true
        }
    }

    fun refresh() {
        ensureOpen()
        contents.refresh()
        // The outer archive may have changed too.
        (archiveFile as? ArchivePath)?.fileSystem?.refresh()
    }

    private fun ensureOpen() {
        if (!isOpen()) {
            throw ClosedFileSystemException()
        }
    }

    @Throws(IOException::class)
    private fun getReadableFile(isRefresh: Boolean = false): Path {
        val archiveFile = archiveFile as? ArchivePath ?: return archiveFile
        return synchronized(readableFileLock) {
            if (isRefresh || readableFile == archiveFile || !readableFile.toFile().exists()) {
                readableFile = NestedArchiveCache.readablePath(archiveFile)
            }
            readableFile
        }
    }

    @Throws(IOException::class)
    private fun getContents(file: Path): Contents {
        ensureOpen()
        return contents.get {
            val (entries, tree) = try {
                ArchiveReader.readEntries(
                    getReadableFile(isRefresh = true), passwordsSnapshot(), rootDirectory
                )
            } catch (e: ArchiveException) {
                throw e.toFileSystemOrInterruptedIOException(file)
            }
            Contents(entries, tree)
        }
    }

    override fun provider(): FileSystemProvider = provider

    override fun close() {
        synchronized(stateLock) {
            if (!isOpen) {
                return
            }
            isOpen = false
        }
        provider.removeFileSystem(this)
        contents.clear()
    }

    override fun isOpen(): Boolean = synchronized(stateLock) { isOpen }

    override fun isReadOnly(): Boolean = true

    override fun getSeparator(): String = SEPARATOR_STRING

    override fun getRootDirectories(): Iterable<Path> = listOf(rootDirectory)

    override fun getFileStores(): Iterable<FileStore> {
        // TODO
        throw UnsupportedOperationException()
    }

    override fun supportedFileAttributeViews(): Set<String> =
        ArchiveFileAttributeView.SUPPORTED_NAMES

    override fun getPath(first: String, vararg more: String): ArchivePath {
        val path = ByteStringBuilder(first.toByteString())
            .apply { more.forEach { append(SEPARATOR).append(it.toByteString()) } }
            .toByteString()
        return ArchivePath(this, path)
    }

    override fun getPath(first: ByteString, vararg more: ByteString): ArchivePath {
        val path = ByteStringBuilder(first)
            .apply { more.forEach { append(SEPARATOR).append(it) } }
            .toByteString()
        return ArchivePath(this, path)
    }

    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher {
        throw UnsupportedOperationException()
    }

    override fun getUserPrincipalLookupService(): UserPrincipalLookupService {
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    override fun newWatchService(): WatchService {
        // TODO
        throw UnsupportedOperationException()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) {
            return true
        }
        if (javaClass != other?.javaClass) {
            return false
        }
        other as ArchiveFileSystem
        return archiveFile == other.archiveFile
    }

    override fun hashCode(): Int = archiveFile.hashCode()

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeParcelable(archiveFile as Parcelable, flags)
    }

    companion object {
        const val SEPARATOR = '/'.code.toByte()
        private val SEPARATOR_BYTE_STRING = SEPARATOR.toByteString()
        private const val SEPARATOR_STRING = SEPARATOR.toInt().toChar().toString()

        @JvmField
        val CREATOR = object : Parcelable.Creator<ArchiveFileSystem> {
            override fun createFromParcel(source: Parcel): ArchiveFileSystem {
                val archiveFile = source.readParcelable<Parcelable>(Path::class.java.classLoader)
                    as Path
                return ArchiveFileSystemProvider.getOrNewFileSystem(archiveFile)
            }

            override fun newArray(size: Int): Array<ArchiveFileSystem?> = arrayOfNulls(size)
        }
    }
}
