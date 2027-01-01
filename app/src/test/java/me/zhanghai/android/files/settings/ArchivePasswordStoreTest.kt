package me.zhanghai.android.files.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class ArchivePasswordStoreTest {
    @Test
    fun preservesOrderAndRemovesEmptyLinesAndDuplicates() {
        assertEquals(listOf("second", "first", "third"),
            ArchivePasswordStore.parse("second\n\nfirst\nsecond\nthird\n"))
    }

    @Test
    fun preservesWhitespaceAndUnicodePasswords() {
        assertEquals(listOf(" password ", " ", "\u5bc6\u7801"),
            ArchivePasswordStore.parse(" password \r\n \r\n\u5bc6\u7801\r\n"))
    }

    @Test
    fun emptyListClearsPasswords() {
        assertEquals(emptyList<String>(), ArchivePasswordStore.parse("\n\r\n"))
    }

    @Test
    fun passwordsAreExcludedFromSettingsBackup() {
        val result = SettingsBackupHelper.exportToJson(
            mapOf("key_archive_password_manager" to "sensitive"), "test"
        )
        assertEquals(0, result.count)
        assertEquals(1, result.skipped)
    }
}
