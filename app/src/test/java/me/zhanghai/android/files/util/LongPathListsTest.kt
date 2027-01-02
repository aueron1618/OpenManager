/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.util

import java8.nio.file.Paths
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LongPathListsTest {
    @Test
    fun theListInUseIsTheLastToGo() {
        val gallery = List(3) { Paths.get("/a/$it.jpg") }
        val key = LongPathLists.keep(gallery)
        val old = LongPathLists.keep(listOf(Paths.get("/b")))
        repeat(20) {
            LongPathLists.keep(listOf(Paths.get("/c/$it")))
            assertSame(gallery, LongPathLists.get(key))
        }
        assertNull(LongPathLists.get(old))
    }

    @Test
    fun aKeyIsUsedAgain() {
        val gallery = List(3) { Paths.get("/a/$it.jpg") }
        val key = LongPathLists.keep(gallery)
        repeat(20) { LongPathLists.keep(listOf(Paths.get("/c/$it")), "selection") }
        assertSame(gallery, LongPathLists.get(key))
    }
}
