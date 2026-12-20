package jp.co.soramitsu.backup.passkey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The reader accepts only a previous/current pair that the owner authority could have committed. */
class PasskeyBackupAuthenticatedHeadTest {

    @Test
    fun `the key epoch may stay or rise by one`() {
        pair(previousEpoch = 7, headEpoch = 7)
        pair(previousEpoch = 7, headEpoch = 8)
        pair(previousEpoch = MAX_SAFE - 1, headEpoch = MAX_SAFE, revision = MAX_SAFE)
    }

    @Test
    fun `an epoch jump or drop is not a real history`() {
        for ((previousEpoch, headEpoch) in listOf(7L to 9L, 1L to MAX_SAFE, 8L to 7L)) {
            assertBrokenHistory { pair(previousEpoch, headEpoch, revision = MAX_SAFE) }
        }
    }

    @Test
    fun `a child with its parent's bundle digest is not a real history`() {
        assertBrokenHistory { pair(previousEpoch = 7, headEpoch = 7, sameDigest = true) }
    }

    @Test
    fun `a pair never reuses its grandparent's digest`() {
        // The authority never records a digest twice: a head cannot carry its grandparent's digest, and
        // the previous head cannot be its own parent.
        assertBrokenHistory { pair(previousEpoch = 7, headEpoch = 7, headBundle = "b".repeat(64)) }
        assertBrokenHistory { pair(previousEpoch = 7, headEpoch = 7, previousParent = "a".repeat(64)) }
        pair(previousEpoch = 7, headEpoch = 7)
    }

    @Test
    fun `a descriptor holds only revisions and epochs the authority can commit`() {
        // The authority stores revisions and key epochs as JavaScript safe integers.
        descriptor(MAX_SAFE, "a".repeat(64), "d".repeat(64), MAX_SAFE, "Q")
        for ((revision, epoch) in listOf(1L to MAX_SAFE + 1, 1L to Long.MAX_VALUE, MAX_SAFE + 1 to 1L, Long.MAX_VALUE to 1L)) {
            val parent = if (revision == 1L) null else "a".repeat(64)
            val error = runCatching { descriptor(revision, parent, "d".repeat(64), epoch, "Q") }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertEquals("Invalid backup head range", error?.message)
        }
    }

    @Test
    fun `a key epoch never exceeds its revision`() {
        // The epoch starts at 1 and rises at most one per commit.
        descriptor(7, "a".repeat(64), "d".repeat(64), 7, "Q")
        for ((revision, epoch) in listOf(1L to 2L, 6L to 7L, MAX_SAFE - 1 to MAX_SAFE)) {
            val parent = if (revision == 1L) null else "a".repeat(64)
            assertBrokenHistory { descriptor(revision, parent, "d".repeat(64), epoch, "Q") }
        }
    }

    @Test
    fun `a first head is accepted only at key epoch 1`() {
        // The authority commits the first generation only at key epoch 1.
        first(epoch = 1)
        for (epoch in listOf(2L, 7L, MAX_SAFE)) {
            assertBrokenHistory { first(epoch) }
        }
    }

    private fun first(epoch: Long): PasskeyBackupAuthenticatedHead {
        val head = PasskeyBackupHeadDescriptor(
            headRevision = 1,
            parentHeadRevision = 0,
            parentHeadSha256 = null,
            generationId = "Q".repeat(43),
            bundleSha256 = "d".repeat(64),
            keyEpoch = epoch,
            driveFileId = "drive-Q",
            storageAccountBinding = BINDING
        )
        return PasskeyBackupAuthenticatedHead(OWNER, NAMESPACE, head, null, OWNER, NAMESPACE, BINDING)
    }

    private fun pair(
        previousEpoch: Long,
        headEpoch: Long,
        revision: Long = 9,
        sameDigest: Boolean = false,
        headBundle: String? = null,
        previousParent: String = "b".repeat(64)
    ): PasskeyBackupAuthenticatedHead {
        val previousDigest = "a".repeat(64)
        val previous = descriptor(revision - 1, previousParent, previousDigest, previousEpoch, "E")
        val head = descriptor(
            revision,
            previousDigest,
            headBundle ?: if (sameDigest) previousDigest else "d".repeat(64),
            headEpoch,
            "Q"
        )
        return PasskeyBackupAuthenticatedHead(OWNER, NAMESPACE, head, previous, OWNER, NAMESPACE, BINDING)
    }

    private fun descriptor(
        revision: Long,
        parent: String?,
        bundle: String,
        epoch: Long,
        label: String
    ) =
        PasskeyBackupHeadDescriptor(
            headRevision = revision,
            parentHeadRevision = revision - 1,
            parentHeadSha256 = parent,
            generationId = label.repeat(43),
            bundleSha256 = bundle,
            keyEpoch = epoch,
            driveFileId = "drive-$label",
            storageAccountBinding = BINDING
        )

    private fun assertBrokenHistory(block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("Backup head history mismatch", error?.message)
    }

    private companion object {
        val OWNER = "owner:" + "A".repeat(43)
        val NAMESPACE = "backup:" + "I".repeat(43)
        val BINDING = "c".repeat(64)
        const val MAX_SAFE = PasskeyBackupHeadDescriptor.MAX_SAFE_INTEGER
    }
}
