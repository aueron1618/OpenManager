/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.util

import java8.nio.file.Path
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.lang.reflect.Proxy

class LongPathListsTest {
    /** A path with only what is used here: the file systems of Android are not in these tests. */
    private fun path(name: String): Path = Proxy.newProxyInstance(
        Path::class.java.classLoader, arrayOf(Path::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "toString" -> name
            "hashCode" -> name.hashCode()
            "equals" -> proxy === args[0] || args[0]?.toString() == name
            "startsWith" -> name == args[0].toString() || name.startsWith("${args[0]}/")
            else -> throw UnsupportedOperationException(method.name)
        }
    } as Path

    @Test
    fun theListInUseIsTheLastToGo() {
        val gallery = List(3) { path("/a/$it.jpg") }
        val key = LongPathLists.keep(gallery)
        val old = LongPathLists.keep(listOf(path("/b")))
        repeat(20) {
            LongPathLists.keep(listOf(path("/c/$it")))
            assertSame(gallery, LongPathLists.get(key))
        }
        assertNull(LongPathLists.get(old))
    }

    @Test
    fun aKeyIsUsedAgain() {
        val gallery = List(3) { path("/a/$it.jpg") }
        val key = LongPathLists.keep(gallery)
        repeat(20) { LongPathLists.keep(listOf(path("/c/$it")), "selection") }
        assertSame(gallery, LongPathLists.get(key))
    }
}
