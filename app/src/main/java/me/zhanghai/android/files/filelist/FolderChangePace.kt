/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

/**
 * How often a folder that keeps changing is loaded again. Something that downloads into the folder on
 * screen changes it several times per second, for minutes: loading it every second took a whole core
 * with 1,500 files, and the phone got hot. The first changes are shown at once, as always; when they
 * do not stop, the pauses get longer, and more so in a folder that takes long to load.
 */
internal class FolderChangePace {
    @Volatile
    var loadMillis = 0L

    private var lastLoadMillis = Long.MIN_VALUE / 2
    private var loads = 0

    /** How long to wait to load the folder that changed at [nowMillis]; if 0, it is loaded now. */
    fun onChange(nowMillis: Long): Long {
        val sinceLast = nowMillis - lastLoadMillis
        // It had been still for a while.
        if (sinceLast > QUIET_MILLIS + pauseMillis()) loads = 0
        val waitMillis = pauseMillis() - sinceLast
        if (loads > 0 && waitMillis > 0) return waitMillis
        ++loads
        lastLoadMillis = nowMillis
        return 0
    }

    private fun pauseMillis(): Long =
        if (loads < FIRST_LOADS) {
            loadMillis * 2
        } else {
            (loadMillis * 10).coerceIn(3000L, 10_000L)
        }

    private companion object {
        const val FIRST_LOADS = 3
        const val QUIET_MILLIS = 3000L
    }
}
