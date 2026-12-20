package jp.co.soramitsu.backup.passkey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The backup account name is written as UTF-8, so only names with a UTF-8 form are accepted. */
class GoogleDrivePasskeyBackupAccountNameTest {

    @Test
    fun `a name with a lone surrogate is refused`() {
        for (fragment in listOf("\uD800", "\uDC00", "\uDFFF\uDBFF", "\uDBFFx\uDC00")) {
            val error = runCatching { GoogleDrivePasskeyBackup.requireAccountName("a${fragment}b@example.com") }
                .exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
        }
    }

    @Test
    fun `a lone surrogate cannot pass as the question-mark name`() {
        val accepted = listOf("a?b@example.com", "a\uD800b@example.com")
            .mapNotNull { runCatching { GoogleDrivePasskeyBackup.requireAccountName(it) }.getOrNull() }

        // Both would be written as the same bytes, so at most one of them may be accepted.
        assertEquals(listOf("a?b@example.com"), accepted)
    }

    @Test
    fun `well-formed names are kept and stay distinct`() {
        val names = listOf("a?b@example.com", "a\uFFFDb@example.com", "a\uD83D\uDE00b@example.com", "é@example.com")
        val parsed = names.map { GoogleDrivePasskeyBackup.requireAccountName(it) }

        assertEquals(names, parsed)
        assertEquals(names.size, parsed.map { it.toByteArray(Charsets.UTF_8).toList() }.distinct().size)
    }
}
