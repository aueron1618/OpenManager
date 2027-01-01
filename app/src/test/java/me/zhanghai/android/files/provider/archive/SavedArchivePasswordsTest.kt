package me.zhanghai.android.files.provider.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SavedArchivePasswordsTest {
    @Test
    fun triesPasswordsInSavedOrderUntilExhausted() {
        val saved = listOf("wrong", "correct", "last")
        val attempted = mutableListOf<String>()
        assertEquals("wrong", nextSavedPassword(saved, attempted))
        attempted += "wrong"
        assertEquals("correct", nextSavedPassword(saved, attempted))
        attempted += "correct"
        assertEquals("last", nextSavedPassword(saved, attempted))
        attempted += "last"
        assertNull(nextSavedPassword(saved, attempted))
    }

    @Test
    fun skipsDuplicatesAndPreviouslyEnteredPasswords() {
        assertEquals("next", nextSavedPassword(
            listOf("", "manual", "manual", "next"), listOf("manual")
        ))
        assertNull(nextSavedPassword(listOf("manual", "manual"), listOf("manual")))
    }

    @Test
    fun emptyManagerFallsBackToPrompt() {
        assertNull(nextSavedPassword(emptyList(), emptyList()))
    }

    @Test
    fun separateArchivesStartAtFirstPassword() {
        val saved = listOf("first", "second")
        assertEquals("second", nextSavedPassword(saved, listOf("first")))
        assertEquals("first", nextSavedPassword(saved, emptyList()))
    }
}
