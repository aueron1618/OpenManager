/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.diskanalysis

import me.zhanghai.android.files.filelist.FolderVisitor
import java.util.Locale
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** The kinds of files the analysis tells apart, in the order they are always shown and colored. */
enum class FileCategory(private val extensions: String) {
    IMAGES("jpg jpeg jpe png gif webp bmp heic heif avif svg ico tif tiff psd raw dng cr2 cr3 nef arw orf rw2"),
    VIDEO("mp4 m4v mkv webm mov avi 3gp 3g2 flv wmv ts m2ts mts mpg mpeg vob ogv rmvb rm f4v"),
    AUDIO("mp3 m4a aac flac wav ogg oga opus wma amr mid midi ape aiff alac m4b mka ac3 dts"),
    DOCUMENTS("pdf doc docx xls xlsx ppt pptx odt ods odp txt md rtf csv epub mobi azw3 fb2 djvu html htm xml json log chm wps"),
    APK("apk apks apkm xapk aab"),
    ARCHIVES("zip dzip rar 7z tar gz tgz bz2 tbz2 xz txz zst lz4 lzma br cab iso img jar obb"),
    OTHER("");

    companion object {
        private val BY_EXTENSION: Map<String, FileCategory> = HashMap<String, FileCategory>().apply {
            for (category in FileCategory.entries) {
                for (extension in category.extensions.split(' ')) if (extension.isNotEmpty()) put(extension, category)
            }
        }

        fun of(fileName: String): FileCategory {
            val dot = fileName.lastIndexOf('.')
            // ".nomedia" is a hidden file without extension.
            if (dot <= 0 || dot == fileName.length - 1 || fileName.length - dot > 6) return OTHER
            val extension = fileName.substring(dot + 1)
            return BY_EXTENSION[extension] ?: BY_EXTENSION[extension.lowercase(Locale.ROOT)] ?: OTHER
        }
    }
}

/** The [limit] largest of all that is offered, whatever their number. Safe from several threads. */
class LargestItems<T : Any>(private val limit: Int) {
    private class Item<T>(val value: T, val size: Long)

    private val heap = PriorityQueue<Item<T>>(limit + 1) { a, b -> a.size.compareTo(b.size) }

    /** Smaller ones would not stay: most files are turned down by this alone. */
    @Volatile
    private var threshold = -1L

    fun offer(size: Long, value: () -> T) {
        if (limit <= 0 || size <= threshold) return
        synchronized(heap) {
            if (size <= threshold) return
            heap.add(Item(value(), size))
            if (heap.size > limit) heap.poll()
            if (heap.size == limit) threshold = heap.peek()!!.size
        }
    }

    fun sorted(): List<T> = synchronized(heap) { heap.sortedByDescending { it.size }.map { it.value } }
}

class LargeFile(val path: String, val bytes: Long) {
    val name: String get() = path.substringAfterLast('/')
}

/** A folder with everything inside it. */
class FolderUsage(
    val path: String,
    val bytes: Long,
    val files: Long,
    /** Of the files directly in it. */
    val ownBytes: Long,
    /**
     * The largest folders in it, largest first; null when they were not kept because all this is
     * small next to the rest: analyze the folder itself to see them.
     */
    val folders: List<FolderUsage>?,
    /** The folders left out of [folders]. */
    val otherFolders: Int,
    val otherFoldersBytes: Long
) {
    val name: String get() = path.substringAfterLast('/')

    /** This, or the folder at [path] inside; null when it is not among the ones kept. */
    fun find(path: String): FolderUsage? {
        var folder = this
        while (folder.path != path) {
            folder = folder.folders?.firstOrNull { path == it.path || path.startsWith(it.path + "/") } ?: return null
        }
        return folder
    }

    internal fun without(file: LargeFile): FolderUsage {
        if (!file.path.startsWith(path.trimEnd('/') + "/")) return this
        val isDirect = file.path.lastIndexOf('/') == path.trimEnd('/').length
        return FolderUsage(
            path, bytes - file.bytes, files - 1, if (isDirect) ownBytes - file.bytes else ownBytes,
            folders?.map { it.without(file) }?.sortedByDescending { it.bytes }, otherFolders, otherFoldersBytes
        )
    }
}

class DiskUsage(
    val root: FolderUsage,
    /** By [FileCategory.ordinal]. */
    val categoryBytes: LongArray,
    val categoryFiles: LongArray,
    val largestFiles: List<LargeFile>,
    val folderCount: Long,
    val unreadableCount: Int,
    /** Some of the folders that could not be read. */
    val unreadable: List<String>
) {
    /** After deleting [file], without going through everything again. */
    fun without(file: LargeFile): DiskUsage {
        if (largestFiles.none { it.path == file.path }) return this
        val category = FileCategory.of(file.name).ordinal
        return DiskUsage(
            root.without(file),
            categoryBytes.copyOf().also { it[category] -= file.bytes },
            categoryFiles.copyOf().also { it[category]-- },
            largestFiles.filter { it.path != file.path }, folderCount, unreadableCount, unreadable
        )
    }
}

/**
 * Where the space of a folder goes (#46): by category, by folder and the largest files. Several
 * folders are read at once, since each call to the shared storage waits for its FUSE daemon. The
 * memory does not grow with the number of files: only totals, the [largestFiles] largest and, for
 * each folder, its [foldersKept] largest folders, forgetting what the smallest ones hold past
 * [maxNodes] in all.
 */
class DiskAnalyzer(
    private val reader: Reader,
    private val threads: Int = 4,
    largestFiles: Int = 100,
    private val foldersKept: Int = 40,
    private val maxNodes: Int = 20_000,
    private val unreadableListed: Int = 50
) {
    fun interface Reader {
        /** Whether all of [folder] could be read. Links are not followed. */
        fun read(folder: String, visitor: FolderVisitor): Boolean
    }

    class Progress(val files: Long, val folders: Long, val bytes: Long)

    private class CancelledException : RuntimeException()

    private class Node(val name: String, val parent: Node?) {
        /** Itself and its folders not finished yet. */
        val pending = AtomicInteger(1)
        val bytes = AtomicLong()
        val files = AtomicLong()
        var ownBytes = 0L

        // From here on, guarded by [nodeLock].
        /** The finished ones. */
        val folders = ArrayList<Node>(0)
        var otherFolders = 0
        var otherFoldersBytes = 0L
        var isForgotten = false

        val path: String get() = if (parent == null) name else childPath(parent.path, name)
    }

    private val categoryBytes = AtomicLongArray(FileCategory.entries.size)
    private val categoryFiles = AtomicLongArray(FileCategory.entries.size)
    private val largest = LargestItems<LargeFile>(largestFiles)
    private val totalFiles = AtomicLong()
    private val totalFolders = AtomicLong()
    private val totalBytes = AtomicLong()
    private val unreadableCount = AtomicInteger()
    private val unreadable = ArrayList<String>()

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    /** To read, last in first out: that way few wait, whatever the size of the tree. */
    private val queue = ArrayDeque<Node>()
    private var isDone = false
    private var failure: Throwable? = null

    private val nodeLock = Any()
    /** Folders kept in the lists of others. */
    private var nodeCount = 0
    /** The finished folders with a list, each one after those inside it. */
    private val listed = ArrayList<Node>()

    val progress: Progress get() = Progress(totalFiles.get(), totalFolders.get(), totalBytes.get())

    /** Blocks until done. Null when [isCancelled] said so. An analyzer is used once. */
    fun analyze(rootPath: String, isCancelled: () -> Boolean): DiskUsage? {
        val root = Node(rootPath, null)
        queue.addLast(root)
        val workers = List(threads.coerceAtLeast(1)) {
            thread(name = "OMDiskAnalysis-$it") {
                try {
                    work(isCancelled)
                } catch (_: CancelledException) {
                    finish(null)
                } catch (e: Throwable) {
                    finish(e)
                }
            }
        }
        for (worker in workers) worker.join()
        if (isCancelled()) return null
        failure?.let { throw it }
        return DiskUsage(
            usageOf(root, rootPath),
            LongArray(categoryBytes.length()) { categoryBytes[it] },
            LongArray(categoryFiles.length()) { categoryFiles[it] },
            largest.sorted(), totalFolders.get(), unreadableCount.get(), unreadable.sorted()
        )
    }

    private fun work(isCancelled: () -> Boolean) {
        while (true) {
            val node = lock.withLock {
                while (queue.isEmpty() && !isDone) changed.await()
                if (isDone) null else queue.removeLast()
            } ?: return
            read(node, isCancelled)
            complete(node)
        }
    }

    private fun finish(error: Throwable?) = lock.withLock {
        if (error != null && failure == null) failure = error
        isDone = true
        queue.clear()
        changed.signalAll()
    }

    private fun read(node: Node, isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancelledException()
        val path = node.path
        var ownBytes = 0L
        var ownFiles = 0L
        val folders = ArrayList<Node>()
        val isReadable = reader.read(path, object : FolderVisitor {
            override fun onFolder(name: String) {
                folders.add(Node(name, node))
            }

            override fun onFile(name: String, bytes: Long) {
                ownFiles++
                // A folder with many thousands of files takes its time.
                if (ownFiles % 1024 == 0L && isCancelled()) throw CancelledException()
                ownBytes += bytes
                val category = FileCategory.of(name).ordinal
                categoryBytes.addAndGet(category, bytes)
                categoryFiles.incrementAndGet(category)
                largest.offer(bytes) { LargeFile(childPath(path, name), bytes) }
            }
        })
        if (!isReadable) {
            unreadableCount.incrementAndGet()
            synchronized(unreadable) { if (unreadable.size < unreadableListed) unreadable.add(path) }
        }
        node.ownBytes = ownBytes
        node.bytes.addAndGet(ownBytes)
        node.files.addAndGet(ownFiles)
        totalFiles.addAndGet(ownFiles)
        totalBytes.addAndGet(ownBytes)
        totalFolders.incrementAndGet()
        if (folders.isEmpty()) return
        node.pending.addAndGet(folders.size)
        lock.withLock {
            if (isDone) return
            queue.addAll(folders)
            changed.signalAll()
        }
    }

    /** [node] was read: it is finished when its folders are, and then adds to the one it is in. */
    private fun complete(node: Node) {
        var current = node
        while (current.pending.decrementAndGet() == 0) {
            val parent = current.parent
            if (parent == null) {
                synchronized(nodeLock) { trim(current) }
                finish(null)
                return
            }
            synchronized(nodeLock) {
                trim(current)
                if (current.folders.isNotEmpty()) listed.add(current)
                parent.folders.add(current)
                nodeCount++
                // Not at each one past the limit: letting twice as many in sorts far less often.
                if (parent.folders.size >= foldersKept * 2) trim(parent)
                if (listed.size > maxNodes) listed.removeAll { it.folders.isEmpty() }
                if (nodeCount > maxNodes) forgetSmallest()
            }
            parent.files.addAndGet(current.files.get())
            parent.bytes.addAndGet(current.bytes.get())
            current = parent
        }
    }

    private fun trim(node: Node) {
        if (node.folders.size <= foldersKept) return
        node.folders.sortByDescending { it.bytes.get() }
        val dropped = node.folders.subList(foldersKept, node.folders.size)
        for (folder in dropped) {
            node.otherFolders++
            node.otherFoldersBytes += folder.bytes.get()
            release(folder)
        }
        dropped.clear()
    }

    private fun release(node: Node) {
        nodeCount--
        for (folder in node.folders) release(folder)
        node.folders.clear()
    }

    /** What the smallest folders hold goes until half the room is free. */
    private fun forgetSmallest() {
        // Stable: of the same size, what is inside goes before the folder it is in.
        listed.sortBy { it.bytes.get() }
        var forgotten = 0
        while (nodeCount > maxNodes / 2 && forgotten < listed.size) {
            val node = listed[forgotten++]
            if (node.folders.isEmpty()) continue
            for (folder in node.folders) release(folder)
            node.folders.clear()
            node.isForgotten = true
        }
        listed.subList(0, forgotten).clear()
    }

    private fun usageOf(node: Node, path: String): FolderUsage = FolderUsage(
        path, node.bytes.get(), node.files.get(), node.ownBytes,
        if (node.isForgotten) null
        else node.folders.sortedByDescending { it.bytes.get() }.map { usageOf(it, childPath(path, it.name)) },
        node.otherFolders, node.otherFoldersBytes
    )

    private companion object {
        fun childPath(folder: String, name: String): String = if (folder.endsWith("/")) folder + name else "$folder/$name"
    }
}
