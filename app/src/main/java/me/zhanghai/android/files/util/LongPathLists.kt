/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.util

import android.content.Intent
import java8.nio.file.Path
import java.util.UUID

/**
 * Lists of files too long for an intent, which Android limits to about 1 MB: they stay in memory
 * and the intent has their random key. They are gone if the process died meanwhile.
 */
internal object LongPathLists {
    /** How many paths an intent or a saved state takes. */
    const val INTENT_SIZE_MAX = 1000

    private const val COUNT_MAX = 6

    private val lists = linkedMapOf<String, List<Path>>()

    /** Keeps [paths], in the place of what [key] had. */
    @Synchronized
    fun keep(paths: List<Path>, key: String = UUID.randomUUID().toString()): String {
        lists.remove(key)
        lists[key] = paths
        while (lists.size > COUNT_MAX) lists.remove(lists.keys.first())
        return key
    }

    @Synchronized
    fun get(key: String): List<Path>? {
        val paths = lists.remove(key) ?: return null
        // The ones in use are the last to go.
        lists[key] = paths
        return paths
    }
}

private const val EXTRA_LONG_PATH_LIST_KEY = "me.zhanghai.android.files.extra.LONG_PATH_LIST_KEY"

/** The whole list of an intent made with [putLongPathList], or null if it has none any more. */
internal val Intent.longPathList: List<Path>?
    get() = getStringExtra(EXTRA_LONG_PATH_LIST_KEY)?.let { LongPathLists.get(it) }

internal fun Intent.putLongPathList(paths: List<Path>, key: String = UUID.randomUUID().toString()) {
    putExtra(EXTRA_LONG_PATH_LIST_KEY, LongPathLists.keep(paths, key))
}
