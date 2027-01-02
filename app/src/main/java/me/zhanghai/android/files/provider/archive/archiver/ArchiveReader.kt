/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.system.OsConstants
import android.util.LruCache
import androidx.core.os.ConfigurationCompat
import androidx.preference.PreferenceManager
import java8.nio.channels.SeekableByteChannel
import java8.nio.charset.StandardCharsets
import java8.nio.file.FileSystemException
import java8.nio.file.Path
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.archive.ArchiveSecurityException
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.archive.isFinalArchiveError
import me.zhanghai.android.files.provider.common.DelegateForceableSeekableByteChannel
import me.zhanghai.android.files.provider.common.DelegateInputStream
import me.zhanghai.android.files.provider.common.DelegateNonForceableSeekableByteChannel
import me.zhanghai.android.files.provider.common.ForceableChannel
import me.zhanghai.android.files.provider.common.PosixFileMode
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.common.getLastModifiedTime
import me.zhanghai.android.files.provider.common.isRegularFile
import me.zhanghai.android.files.provider.common.newByteChannel
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.size
import me.zhanghai.android.files.provider.root.isRunningAsRoot
import me.zhanghai.android.files.provider.root.rootContext
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveException
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

object ArchiveReader {
    /** What an archive is read from: its file, or all the volumes of a split one. */
    internal class Source(
        val file: Path, volumes: SplitNames.Volumes?, fallback: ArchiveFormatFallback? = null
    ) {
        val isSplit = volumes != null
        private val isZipDisks = volumes?.kind == SplitNames.Kind.ZIP_DISKS
        val files: List<Path> = volumes?.names?.map { file.resolveSibling(it) } ?: listOf(file)
        val magic by lazy(LazyThreadSafetyMode.NONE) {
            // Probe the logical stream before any extension-based split ZIP offset adjustment.
            val detected = probeStream().use { ArchiveMagic.read(it) }
            if (detected == ArchiveMagic.RAR5) probeStream().use { validateRar5(files.first(), it) }
            for (volume in files.drop(1)) {
                val header = volume.newInputStream().use { ArchiveMagic.readPrefix(it, 8) }
                if (ArchiveSecuritySanitizer.isRar5Header(header)) {
                    volume.newInputStream().use { validateRar5(volume, it) }
                }
            }
            detected
        }
        val probe by lazy(LazyThreadSafetyMode.NONE) {
            fallback?.takeIf { it.magic == magic && it.alternatives } ?: ArchiveFormatFallback(magic)
        }
        val isDzip: Boolean get() = magic == ArchiveMagic.DZIP && !probe.alternatives
        val isRar: Boolean get() = (magic == ArchiveMagic.RAR || magic == ArchiveMagic.RAR5) && !probe.alternatives
        val isSevenZip: Boolean get() = magic == ArchiveMagic.SEVEN_Z && !probe.alternatives

        private fun probeStream(): InputStream {
            if (!isSplit) try {
                return file.newInputStream()
            } catch (_: UnsupportedOperationException) {
                // Some providers only implement channels.
            }
            return SplitVolumes.ChannelInputStream(newByteChannel(zipDisks = false))
        }

        private fun validateRar5(volume: Path, input: InputStream) {
            val validation = ArchiveSecuritySanitizer.validateRar5(input)
            if (validation is ArchiveSecuritySanitizer.Rar5ValidationResult.Corrupt) {
                ArchiveSecurityPreferences.recordCve2026_14164Blocked()
                android.util.Log.w("OMArchive", "RAR5 rejected: ${validation.reason}")
                throw ArchiveSecurityException(volume, damagedRarMessage(), "CVE-2026-14164")
            }
        }

        fun checkRetry(error: Throwable) {
            if (error.isFinalArchiveError) throw error
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            if (isDzip && error is UnsupportedOperationException) throw IOException("DZIP requires seeking", error)
            if (isDzip) throw error
        }

        /** Try both access modes of the selected reader before giving up on its format. */
        fun <T> withStreamFallback(read: (stream: Boolean) -> T): T {
            try {
                return read(false)
            } catch (first: Exception) {
                checkRetry(first)
                // 7z needs seeks. Try its native engine rather than masking the header error.
                if (first is ArchiveFormatFallback.InvalidHeader ||
                    isSevenZip && first is ArchiveException && first.cause == null) throw first
                try {
                    return read(true)
                } catch (second: Exception) {
                    checkRetry(second)
                    if (first is ArchiveException && first.cause == null) {
                        if (first !== second) first.addSuppressed(second)
                        throw first
                    }
                    throw second
                }
            }
        }

        @Throws(IOException::class)
        fun newByteChannel(
            zipDisks: Boolean = isZipDisks && magic == ArchiveMagic.ZIP && !probe.alternatives
        ): SeekableByteChannel {
            if (!isSplit) return file.newByteChannel()
            val channels = mutableListOf<SeekableByteChannel>()
            try {
                files.mapTo(channels) { it.newByteChannel() }
            } catch (e: Throwable) {
                for (channel in channels) runCatching { channel.close() }
                throw e
            }
            return SplitVolumes.join(channels, zipDisks)
        }

        /** To read it with libarchive, which does not decrypt RAR: what it gives is without its password. */
        @Throws(IOException::class)
        fun open(passwords: List<String>, isForData: Boolean): Pair<SeekableByteChannel, RarAccess?> {
            val source = newByteChannel()
            val channel = CacheSizeSeekableByteChannel(source)
            try {
                if (!isRar) return channel to null
                val volumes = if (isSplit) SplitVolumes.placesOf(source) else longArrayOf(0, channel.size())
                return RarAccess.open(channel, volumes, passwords, charsetKey(this), isForData)
            } catch (e: Throwable) {
                runCatching { channel.close() }
                throw e
            }
        }

        /** As [open], for what cannot be read at any place of it. */
        @Throws(IOException::class)
        fun openStream(passwords: List<String>, isForData: Boolean): Pair<InputStream, RarAccess?> {
            if (!isRar) return newInputStream() to null
            val (channel, rar) = try {
                open(passwords, isForData)
            } catch (e: Exception) {
                if (e.isFinalArchiveError) throw e
                return newInputStream() to null
            }
            if (rar != null) return SplitVolumes.ChannelInputStream(channel) to rar
            runCatching { channel.close() }
            return newInputStream() to null
        }

        @Throws(IOException::class)
        private fun newInputStream(): InputStream =
            if (isSplit) SplitVolumes.ChannelInputStream(newByteChannel()) else file.newInputStream()

        /** [error] with what the user can check: how many volumes there are and which is the last. */
        fun describe(error: Exception): Exception {
            if (!isSplit || error.isFinalArchiveError) return error
            val hint = context.resources.getQuantityString(
                R.plurals.om_archive_volumes_hint_format, files.size, files.size, files.last().fileName.toString()
            )
            return FileSystemException(file.toString(), null, listOfNotNull(error.message, hint).joinToString("\n"))
                .apply { initCause(error) }
        }
    }

    /** Without its last volume an archive may open and only fail halfway through a file. */
    private class SplitEntryInputStream(input: InputStream, private val source: Source) : DelegateInputStream(input) {
        override fun read(): Int = described { super.read() }

        override fun read(b: ByteArray): Int = described { super.read(b) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = described { super.read(b, off, len) }

        override fun skip(n: Long): Long = described { super.skip(n) }

        private inline fun <T> described(block: () -> T): T =
            try {
                block()
            } catch (e: ArchiveException) {
                throw source.describe(e)
            }
    }

    private val context: Context
        get() = if (isRunningAsRoot) rootContext else application

    /** Fails when a volume before the last one that exists is missing. */
    @Throws(IOException::class)
    internal fun sourceOf(file: Path, fallback: ArchiveFormatFallback? = null): Source {
        val name = file.fileName?.toString()
        // The unpacked copy of an archive inside another one has no volumes next to it.
        if (name == null || file.isArchivePath) return Source(file, null, fallback)
        val volumes = SplitNames.volumes(name) { file.resolveSibling(it).isRegularFile() }
        volumes?.missing?.let {
            throw FileSystemException(
                file.toString(), null, context.getString(R.string.om_archive_volume_missing_format, it)
            )
        }
        return Source(file, volumes, fallback)
    }

    @Throws(IOException::class)
    fun readEntries(
        file: Path,
        passwords: List<String>,
        rootPath: Path
    ): Pair<Map<Path, ReadArchive.Entry>, Map<Path, List<Path>>> {
        val entries = mutableMapOf<Path, ReadArchive.Entry>()
        val rawEntries = readEntries(file, passwords)
        val singleFileName = singleFileName(file.fileName?.toString(), rawEntries)
        for (entry in rawEntries) {
            // Only the path changes: the entry keeps the name that finds it in the archive.
            var path = rootPath.resolve(singleFileName ?: entry.name)
            // Normalize an absolute path to prevent path traversal attack.
            if (!path.isAbsolute) {
                // TODO: Will this actually happen?
                throw AssertionError("Path must be absolute: $path")
            }
            if (path.nameCount > 0) {
                path = path.normalize()
                if (path.nameCount == 0) {
                    // Don't allow a path to become the root path only after normalization.
                    continue
                }
            } else {
                if (!entry.isDirectory) {
                    // Ignore a root path that's not a directory
                    continue
                }
            }
            val first = entries.getOrPut(path) { entry }
            if (first !== entry) first.hasNamesake = true
        }
        entries.getOrPut(rootPath) { createDirectoryEntry("") }
        val tree = mutableMapOf<Path, MutableList<Path>>()
        tree[rootPath] = mutableListOf()
        val implicit = mutableSetOf<Path>()
        val paths = entries.keys.toList()
        for (path in paths) {
            var path = path
            while (true) {
                val parentPath = path.parent ?: break
                val entry = entries[path]!!
                if (entry.isDirectory) {
                    tree.getOrPut(path) { mutableListOf() }
                }
                tree.getOrPut(parentPath) { mutableListOf() }.add(path)
                if (entries.containsKey(parentPath)) {
                    break
                }
                entries[parentPath] = createDirectoryEntry(parentPath.toString())
                implicit.add(parentPath)
                path = parentPath
            }
        }
        // A folder the archive has no entry for (APKEditor writes none) showed 1970: it takes the
        // time of its newest entry, as 7-Zip and MT Manager show it. filter, not `- rootPath`: a
        // Path is an Iterable, so minus would iterate its names (ArchivePath does not support it).
        val times = newestChildTimes(implicit.filter { it != rootPath }, { it.nameCount }, { tree[it] }) {
            entries[it]?.lastModifiedTime
        }
        for ((path, time) in times) {
            entries[path] = ReadArchive.Entry(
                entries[path]!!.name, false, time, null, null, PosixFileType.DIRECTORY, 0, null,
                null, PosixFileMode.DIRECTORY_DEFAULT, null
            )
        }
        return entries to tree
    }

    /**
     * The newest time among the children of each of [directories], deepest first so a folder
     * inside another counts with the time it just got. Folders with no dated child are left out.
     */
    internal fun <K> newestChildTimes(
        directories: Collection<K>,
        depth: (K) -> Int,
        children: (K) -> List<K>?,
        time: (K) -> FileTime?
    ): Map<K, FileTime> {
        val result = mutableMapOf<K, FileTime>()
        for (directory in directories.sortedByDescending(depth)) {
            // By millis: retrofile's FileTime.compareTo throws UnsupportedOperationException.
            val newest = children(directory).orEmpty().mapNotNull { result[it] ?: time(it) }
                .maxByOrNull { it.toMillis() } ?: continue
            result[directory] = newest
        }
        return result
    }

    private fun createDirectoryEntry(name: String): ReadArchive.Entry {
        require(!name.endsWith("/")) { "name $name should not end with a slash" }
        return ReadArchive.Entry(
            name, false, null, null, null, PosixFileType.DIRECTORY, 0, null, null,
            PosixFileMode.DIRECTORY_DEFAULT, null
        )
    }

    @Throws(IOException::class)
    private fun readEntries(file: Path, passwords: List<String>): List<ReadArchive.Entry> {
        val source = sourceOf(file)
        return withGzipOriginalSize(source, listEntries(source, passwords))
    }

    /**
     * A bare .gz holds one file and libarchive cannot know its size without decompressing it all,
     * so it showed 0 B (user report). Gzip keeps the original size modulo 4 GiB in its last four
     * bytes (ISIZE): that, lifted by 4 GiB steps until it is at least the compressed size.
     */
    private fun withGzipOriginalSize(source: Source, entries: List<ReadArchive.Entry>): List<ReadArchive.Entry> {
        val entry = entries.singleOrNull() ?: return entries
        if (entry.isDirectory || entry.size > 0 || entry.rawFilter != Archive.FILTER_GZIP) return entries
        val size = try {
            source.newByteChannel().use { channel ->
                val compressed = channel.size()
                if (compressed < 18) return entries
                val buffer = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                channel.position(compressed - 4)
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) return entries
                }
                buffer.flip()
                gzipOriginalSize(buffer.int.toLong() and 0xFFFFFFFFL, compressed)
            }
        } catch (e: Exception) {
            if (e.isFinalArchiveError) throw e
            return entries
        }
        return listOf(
            ReadArchive.Entry(
                entry.name, entry.isEncrypted, entry.lastModifiedTime, entry.lastAccessTime,
                entry.creationTime, entry.type, size, entry.owner, entry.group, entry.mode,
                entry.symbolicLinkTarget
            ).also {
                it.nameCharset = entry.nameCharset
                it.rawFilter = entry.rawFilter
                it.formatFallback = entry.formatFallback
            }
        )
    }

    /** [isize] is the size modulo 2^32; the real size is never below the compressed size minus
     *  the gzip header and trailer. */
    internal fun gzipOriginalSize(isize: Long, compressedSize: Long): Long {
        var size = isize
        val floor = compressedSize - 64
        while (size < floor) size += 1L shl 32
        return size
    }

    /** What to call the only file of an "a.txt.xz", which libarchive names "data"; null otherwise. */
    internal fun singleFileName(archiveName: String?, entries: List<ReadArchive.Entry>): String? {
        val entry = entries.singleOrNull() ?: return null
        if (archiveName == null || entry.isDirectory || entry.name != "data" ||
            entry.rawFilter == Archive.FILTER_NONE) return null
        return ArchiveFormat.singleFileName(archiveName)
    }

    /** The entries as the archive has them, in its order. Reuse [source] for one-pass extraction. */
    internal fun listEntries(source: Source, passwords: List<String>): List<ReadArchive.Entry> {
        return try {
            val entries = withDetectedNames(source, readEntriesUnsized(source, passwords))
            // A completed fallback is immutable; all entries can reuse it on a fresh input.
            if (source.probe.alternatives) entries.forEach { it.formatFallback = source.probe }
            entries
        } catch (e: Exception) {
            throw source.describe(e)
        }
    }

    /** What names that aren't UTF-8 turned out to be in, by archive: see [nameCharsetOf]. */
    private val detectedCharsets = LruCache<String, Charset>(16)

    private fun charsetKey(source: Source): String? =
        try {
            source.files.joinToString("|") { "$it:${it.size()}:${it.getLastModifiedTime().toMillis()}" }
        } catch (e: Exception) {
            null
        }

    /**
     * Windows in Chinese, Japanese, Russian... writes the names of a ZIP in its own encoding, and
     * nothing in the archive tells which (#50). It's told from all of its names together, unless
     * the user has set one other than UTF-8.
     */
    private fun withDetectedNames(source: Source, entries: List<ReadArchive.Entry>): List<ReadArchive.Entry> {
        if (archiveFileNameCharset != StandardCharsets.UTF_8) return entries
        val rawNames = entries.mapNotNull { it.rawName }
        if (rawNames.isEmpty()) return entries
        val charset = ArchiveNameCharsets.detect(rawNames, systemLocale) ?: return entries
        charsetKey(source)?.let { detectedCharsets.put(it, charset) }
        return entries.map { it.withNameCharset(charset) }
    }

    /** The charset for reading [source] again with the same names as in its list. */
    private fun nameCharsetOf(source: Source, passwords: List<String>): Charset {
        val charset = archiveFileNameCharset
        if (charset != StandardCharsets.UTF_8) return charset
        charsetKey(source)?.let { detectedCharsets.get(it) }?.let { return it }
        return try {
            withDetectedNames(source, readEntriesUnsized(source, passwords))
                .firstNotNullOfOrNull { it.nameCharset } ?: charset
        } catch (e: Exception) {
            // Reading it again will say what is wrong.
            if (e.isFinalArchiveError) throw e
            charset
        }
    }

    /** Not that of the app, which the user can change: the root service would not know it. */
    private val systemLocale: Locale
        get() = ConfigurationCompat.getLocales(Resources.getSystem().configuration)[0] ?: Locale.getDefault()

    private fun readEntriesUnsized(source: Source, passwords: List<String>): List<ReadArchive.Entry> {
        val file = source.file
        val charset = archiveFileNameCharset
        val probe = source.probe
        return try {
            probe.read {
                try {
                    source.withStreamFallback { stream ->
                        val (archive, closeable) = openArchive(source, passwords, stream, isForData = false)
                        closeable.use {
                            buildList {
                                while (true) add(archive.readEntry(charset) ?: break)
                            }
                        }
                    }
                } catch (e: ArchiveException) {
                    if (!source.isSevenZip || e.code == OsConstants.EINTR || e.cause != null) throw e
                    // An encrypted 7z header needs the native 7z engine, not a different format.
                    readSevenZipEntries(source, passwords, e)
                }
            }
        } catch (e: Exception) {
            source.checkRetry(e)
            if (source.isSplit) throw e
            try {
                tryReadingEntriesViaZip(file, charset, e)
            } catch (zipError: Exception) {
                source.checkRetry(zipError)
                PeArchiveReader.readEntries(file)?.takeIf { it.isNotEmpty() } ?: throw zipError
            }
        }
    }

    /** [error]: what libarchive says, which does not decrypt the list of a 7z. */
    private fun readSevenZipEntries(
        source: Source,
        passwords: List<String>,
        error: Exception
    ): List<ReadArchive.Entry> {
        if (EncryptedSevenZip.canRead(source.file)) return EncryptedSevenZip.readEntries(source.file, passwords)
        throw encryptedSevenZipError(source, error)
    }

    /** One that is not on the phone cannot be decrypted from there. */
    private fun encryptedSevenZipError(source: Source, error: Exception): Exception =
        if (error.message.orEmpty().contains("encrypted", ignoreCase = true)) {
            FileSystemException(source.file.toString(), null, context.getString(R.string.om_archive_7z_encrypted_remote))
                .apply { initCause(error) }
        } else {
            error
        }

    private fun openZipFile(file: File, charset: Charset): ZipFile =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) ZipFile(file, charset) else ZipFile(file)

    private fun openZipStream(file: Path, charset: Charset): ZipInputStream {
        val input = file.newInputStream()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) ZipInputStream(input, charset)
            else ZipInputStream(input)
    }

    private fun tryReadingEntriesViaZip(
        file: Path,
        charset: Charset,
        originalException: Exception
    ): List<ReadArchive.Entry> {
        val javaFile = try { file.toFile() } catch (_: UnsupportedOperationException) { null }
        if (javaFile != null && javaFile.exists() && javaFile.canRead()) {
            try {
                openZipFile(javaFile, charset).use { zipFile ->
                    val entries = zipFile.entries()
                    return buildList {
                        while (entries.hasMoreElements()) {
                            add(entries.nextElement().toArchiveEntry())
                        }
                    }
                }
            } catch (zipError: Exception) {
                if (zipError.isFinalArchiveError) throw zipError
                originalException.addSuppressed(zipError)
            }
        }

        try {
            openZipStream(file, charset).use { zip ->
                val entries = buildList {
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        zip.closeEntry()
                        add(entry.toArchiveEntry())
                    }
                }
                // ZipInputStream also returns null for a non-ZIP. It cannot certify an empty archive.
                if (entries.isNotEmpty()) return entries
            }
        } catch (streamError: Exception) {
            if (streamError.isFinalArchiveError) throw streamError
            originalException.addSuppressed(streamError)
        }

        if (originalException is IOException) throw originalException
        throw IOException(originalException)
    }

    private fun java.util.zip.ZipEntry.toArchiveEntry() = ReadArchive.Entry(
        name, false, time.takeIf { it >= 0 }?.let { FileTime.fromMillis(it) }, null, null,
        if (isDirectory) PosixFileType.DIRECTORY else PosixFileType.REGULAR_FILE,
        size.coerceAtLeast(0L), null, null,
        if (isDirectory) PosixFileMode.DIRECTORY_DEFAULT else PosixFileMode.FILE_DEFAULT, null
    )

    @Throws(IOException::class)
    fun newInputStream(file: Path, passwords: List<String>, entry: ReadArchive.Entry): InputStream? {
        val source = sourceOf(file, entry.formatFallback)
        val charset = entry.nameCharset ?: archiveFileNameCharset
        openIndexedZipEntry(source, entry, charset)?.let { return it }
        if ((entry.isEncrypted || entry.requiresNativeSevenZip) && source.isSevenZip) {
            if (EncryptedSevenZip.canRead(file)) return EncryptedSevenZip.newInputStream(file, passwords, entry)
            throw FileSystemException(file.toString(), null, context.getString(R.string.om_archive_7z_encrypted_remote))
        }
        val stream = try {
            source.probe.read {
                source.withStreamFallback { stream ->
                    openEntryInputStream(source, passwords, entry, charset, stream)
                }
            }
        } catch (e: Exception) {
            source.checkRetry(e)
            if (source.isSplit) throw source.describe(e)
            openEntryInputStreamViaZip(file, entry, charset)
                ?: PeArchiveReader.openEntryInputStream(file, entry.name)
                ?: throw e
        }
        if (stream != null && source.isSplit) return SplitEntryInputStream(stream, source)
        return stream ?: PeArchiveReader.openEntryInputStream(file, entry.name)
    }

    private fun openIndexedZipEntry(
        source: Source,
        entry: ReadArchive.Entry,
        charset: Charset
    ): InputStream? {
        // Android 6 has neither ZIP64 nor other charsets in its ZipFile.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        if (source.magic != ArchiveMagic.ZIP || source.probe.alternatives || source.isSplit ||
            entry.isEncrypted || entry.requiresNativeSevenZip || entry.isSymbolicLink || entry.hasNamesake) return null
        val file = try { source.file.toFile() } catch (_: UnsupportedOperationException) { return null }
        return IndexedZipEntry.open(file, entry.name, entry.size, charset)
    }

    private fun openEntryInputStreamViaZip(
        file: Path,
        entry: ReadArchive.Entry,
        charset: Charset
    ): InputStream? {
        val javaFile = try { file.toFile() } catch (_: UnsupportedOperationException) { null }
        if (javaFile != null && javaFile.exists() && javaFile.canRead()) {
            var zip: ZipFile? = null
            try {
                val opened = openZipFile(javaFile, charset)
                zip = opened
                opened.getEntry(entry.name)?.let {
                    return CloseableInputStream(opened.getInputStream(it), opened).also { zip = null }
                }
            } catch (e: IOException) {
                if (e.isFinalArchiveError) throw e
            } finally {
                zip?.close()
            }
        }
        // The stream-only ZIP fallback used for listing must also be able to open the listed file.
        val zip = openZipStream(file, charset)
        var found = false
        try {
            while (true) {
                val next = zip.nextEntry ?: return null
                if (next.name != entry.name) continue
                found = true
                return zip
            }
        } catch (e: IOException) {
            if (e.isFinalArchiveError) throw e
            return null
        } finally {
            if (!found) zip.close()
        }
    }

    /**
     * Reads the whole archive once, from its first entry to its last. [newInputStream] opens it
     * again for each entry: with formats that have no index (RAR), taking all of them out like
     * that reads the beginning as many times as there are files.
     */
    @Throws(IOException::class)
    internal fun readSequentially(
        source: Source,
        passwords: List<String>,
        visit: (ReadArchive.Entry, InputStream) -> Unit
    ) {
        val charset = nameCharsetOf(source, passwords)
        val (archive, closeable) = openFirstEntry(source, passwords)
        // Once visit() can have written output, only the extraction job may clean it up and retry.
        closeable.use {
            while (true) {
                val entry = archive.readEntry(charset) ?: break
                visit(entry, archive.newDataInputStream())
            }
        }
    }

    /** The archive open at its first entry, for a [ForwardEntryReader]. */
    @Throws(IOException::class)
    internal fun openForward(file: Path, passwords: List<String>): ForwardEntryReader.Source {
        val source = sourceOf(file)
        val charset = nameCharsetOf(source, passwords)
        val (archive, closeable) = openFirstEntry(source, passwords)
        return object : ForwardEntryReader.Source {
            override fun next(): String? = archive.readEntry(charset)?.name

            override fun data(): InputStream = archive.newDataInputStream()

            override fun close() = closeable.close()
        }
    }

    /** [error] with how many volumes there are, when [file] is a split archive. */
    fun describe(file: Path, error: IOException): IOException =
        try { sourceOf(file).describe(error) as? IOException ?: error } catch (e: IOException) { e }

    /** Whether [file] is one of the volumes of a split archive. */
    fun isSplit(file: Path): Boolean = try { sourceOf(file).isSplit } catch (e: IOException) { true }

    private fun openEntryInputStream(
        source: Source,
        passwords: List<String>,
        entry: ReadArchive.Entry,
        charset: Charset,
        forceStreamMode: Boolean
    ): InputStream? {
        val (archive, closeable) = openArchive(source, passwords, forceStreamMode, isForData = true)
        var successful = false
        return try {
            while (true) {
                val currentEntry = archive.readEntry(charset) ?: break
                if (currentEntry.name != entry.name) {
                    continue
                }
                successful = true
                break
            }
            if (successful) {
                CloseableInputStream(archive.newDataInputStream(), closeable)
            } else {
                null
            }
        } finally {
            if (!successful) {
                try { closeable.close() } catch (_: Throwable) {}
            }
        }
    }

    @Throws(IOException::class)
    private fun openFirstEntry(
        source: Source, passwords: List<String>
    ): Pair<ReadArchive, ArchiveCloseable> =
        source.probe.read {
            source.withStreamFallback { stream -> openArchive(source, passwords, stream, isForData = true) }
        }

    private fun openArchive(
        source: Source,
        passwords: List<String>,
        forceStreamMode: Boolean,
        isForData: Boolean
    ): Pair<ReadArchive, ArchiveCloseable> {
        val (input, rar) = if (forceStreamMode) {
            source.openStream(passwords, isForData)
        } else {
            source.open(passwords, isForData)
        }
        var archive: ReadArchive? = null
        try {
            archive = if (input is InputStream) {
                ReadArchive(input, passwords, source.probe, rar)
            } else {
                val channel = input as SeekableByteChannel
                val translated = if (source.isDzip) try {
                    DzipChannel.open(channel)
                } catch (e: ZipException) {
                    // UA alone is only a hint. Structural rejection may be a false signature.
                    throw ArchiveFormatFallback.InvalidHeader(ArchiveMagic.DZIP).apply { addSuppressed(e) }
                } else channel
                ReadArchive(translated, passwords, source.probe, rar)
            }
            archive.readFirstHeader()
            return archive to ArchiveCloseable(archive, input)
        } catch (e: Throwable) {
            runCatching { archive?.close() }
            runCatching { input.close() }
            throw e
        }
    }

    // size() may be called repeatedly for ZIP and 7Z, so make it cached to improve performance.
    private fun CacheSizeSeekableByteChannel(channel: SeekableByteChannel): SeekableByteChannel =
        if (channel is ForceableChannel) {
            CacheSizeForceableSeekableByteChannel(channel)
        } else {
            CacheSizeNonForceableSeekableByteChannel(channel)
        }

    private class CacheSizeNonForceableSeekableByteChannel(
        channel: SeekableByteChannel
    ) : DelegateNonForceableSeekableByteChannel(channel) {
        private val size: Long by lazy { super.size() }

        override fun size(): Long = size
    }

    private class CacheSizeForceableSeekableByteChannel(
        channel: SeekableByteChannel
    ) : DelegateForceableSeekableByteChannel(channel) {
        private val size: Long by lazy { super.size() }

        override fun size(): Long = size
    }

    private val archiveFileNameCharset: Charset
        get() =
            if (isRunningAsRoot) {
                try {
                    val sharedPreferences =
                        PreferenceManager.getDefaultSharedPreferences(rootContext)
                    val key = rootContext.getString(R.string.pref_key_archive_file_name_encoding)
                    val defaultValue = rootContext.getString(
                        R.string.pref_default_value_archive_file_name_encoding
                    )
                    Charset.forName(sharedPreferences.getString(key, defaultValue)!!)
                } catch (e: Exception) {
                    e.printStackTrace()
                    StandardCharsets.UTF_8
                }
            } else {
                Charset.forName(Settings.ARCHIVE_FILE_NAME_ENCODING.valueCompat)
            }

    private class ArchiveCloseable(
        private val archive: ReadArchive,
        private val closeable: Closeable
    ) : Closeable {
        override fun close() {
            @Suppress("ConvertTryFinallyToUseCall")
            try {
                archive.close()
            } finally {
                closeable.close()
            }
        }
    }

    private class CloseableInputStream(
        inputStream: InputStream,
        private val closeable: Closeable
    ) : DelegateInputStream(inputStream) {
        @Throws(IOException::class)
        override fun close() {
            try {
                super.close()
            } finally {
                closeable.close()
            }
        }
    }

    private fun damagedRarMessage(): String =
        try {
            me.zhanghai.android.files.app.application.getString(
                me.zhanghai.android.files.R.string.om_archive_rar_damaged
            )
        } catch (_: Throwable) {
            "This RAR archive is damaged, so it was not opened to keep your phone safe."
        }
}
