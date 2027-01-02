/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderChangePaceTest {
    /** When the folder is loaded if it changes every second from [from] to [to]. */
    private fun loads(pace: FolderChangePace, from: Long, to: Long): List<Long> {
        val loads = mutableListOf<Long>()
        var now = from
        while (now <= to) {
            val wait = pace.onChange(now)
            if (wait == 0L) loads += now
            now += if (wait == 0L) 1000L else wait
        }
        return loads
    }

    @Test
    fun theFirstChangesAreShownAtOnceAndThenTheyAreSpaced() {
        val pace = FolderChangePace().apply { loadMillis = 50 }
        assertEquals(listOf(0L, 1000L, 2000L, 5000L, 8000L, 11_000L), loads(pace, 0, 12_000))
        // After being still, at once again.
        assertEquals(listOf(30_000L, 31_000L, 32_000L, 35_000L), loads(pace, 30_000, 36_000))
    }

    @Test
    fun aFolderThatTakesLongToLoadWaitsMoreButNotForever() {
        val pace = FolderChangePace().apply { loadMillis = 5000 }
        val loads = loads(pace, 0, 120_000)
        assertTrue(loads.zipWithNext { a, b -> b - a }.drop(2).all { it == 10_000L })
    }

    @Test
    fun aSingleChangeNeverWaits() {
        val pace = FolderChangePace().apply { loadMillis = 800 }
        assertEquals(0L, pace.onChange(0))
        assertEquals(0L, pace.onChange(20_000))
        assertEquals(0L, pace.onChange(40_000))
    }
}
