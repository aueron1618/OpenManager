/*
 * Copyright (c) 2026 OpenManager
 * All Rights Reserved.
 */

package me.zhanghai.android.files.terminal.tracer

import org.junit.Assert.assertEquals
import org.junit.Test

class SyscallReaderMonitorTest {
    @Test
    fun anIdleShellIsLookedAtLessAndLess() {
        val waits = generateSequence(500L) { SyscallReaderMonitor.nextWait(it, true) }.take(6).toList()
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, 4000L, 4000L), waits)
        assertEquals(500L, SyscallReaderMonitor.nextWait(4000L, false))
    }
}
