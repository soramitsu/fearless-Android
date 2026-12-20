package jp.co.soramitsu.backup.passkey

/** Authenticated owner-session metadata, never authority supplied by Drive or the local journal. */
class PasskeyBackupHeadDescriptor(
    val headRevision: Long,
    val parentHeadRevision: Long,
    val parentHeadSha256: String?,
    val generationId: String,
    val bundleSha256: String,
    val keyEpoch: Long,
    val driveFileId: String,
    val storageAccountBinding: String
) {
    init {
        require(headRevision > 0 && headRevision - 1 == parentHeadRevision) { "Invalid backup head revision" }
        // The owner authority stores revisions and key epochs as JavaScript safe integers, so it never commits a
        // head above 2^53 - 1.
        require(headRevision <= MAX_SAFE_INTEGER && keyEpoch <= MAX_SAFE_INTEGER) { "Invalid backup head range" }
        // The authority commits the first head at key epoch 1 and raises the epoch by at most one per commit, so no
        // head's key epoch exceeds its revision.
        require(keyEpoch <= headRevision) { "Backup head history mismatch" }
        PasskeyBackupGenerationFormat.requireSha256(bundleSha256)
        GoogleDriveGenerationResponse.requireFileId(driveFileId)
        // The FPBKGEN1 context validator owns generation, parent, epoch and account rules.
        expectedContext(PLACEHOLDER_OWNER, PLACEHOLDER_NAMESPACE)
    }

    fun expectedContext(ownerSubject: String, backupNamespace: String) = PasskeyBackupGeneration.Context(
        ownerSubject, backupNamespace, generationId, parentHeadRevision, parentHeadSha256,
        keyEpoch, storageAccountBinding
    )

    override fun toString(): String = "PasskeyBackupHeadDescriptor(redacted)"

    companion object {
        const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
        private const val PLACEHOLDER_OWNER = "owner:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        private const val PLACEHOLDER_NAMESPACE = "backup:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    }
}

/** Construct only from a fresh authenticated owner-session response and independently expected scope. */
class PasskeyBackupAuthenticatedHead(
    val ownerSubject: String,
    val backupNamespace: String,
    val head: PasskeyBackupHeadDescriptor?,
    val previous: PasskeyBackupHeadDescriptor?,
    expectedOwnerSubject: String,
    expectedBackupNamespace: String,
    expectedStorageAccountBinding: String
) {
    val storageAccountBinding: String = expectedStorageAccountBinding
    init {
        require(ownerSubject == expectedOwnerSubject && backupNamespace == expectedBackupNamespace) {
            "Backup head owner mismatch"
        }
        PasskeyBackupGeneration.Context(
            ownerSubject, backupNamespace, PLACEHOLDER_GENERATION, 0, null, 1,
            storageAccountBinding
        )
        require(head == null || head.storageAccountBinding == storageAccountBinding) {
            "Backup head storage account mismatch"
        }
        require(previous == null || previous.storageAccountBinding == storageAccountBinding) {
            "Previous backup head storage account mismatch"
        }
        when {
            head == null -> require(previous == null) { "Previous backup without current head" }
            // The authority commits the first generation only at key epoch 1.
            previous == null -> {
                require(head.headRevision == 1L) { "Missing previous backup head" }
                require(head.keyEpoch == 1L) { "Backup head history mismatch" }
            }
            // The authority commits a child only at the same key epoch or one above it, and never
            // with a bundle digest it has already recorded: not the parent's, not the grandparent's
            // (the previous head's parent), and no head is its own parent. A pair it could not have
            // committed is not a real history. Both epochs are at least 1, so the subtraction
            // cannot overflow.
            else -> require(
                head.headRevision > 1 && previous.headRevision == head.parentHeadRevision &&
                    head.parentHeadSha256 == previous.bundleSha256 &&
                    head.keyEpoch - previous.keyEpoch in 0L..1L &&
                    previous.bundleSha256 != head.bundleSha256 &&
                    previous.parentHeadSha256 != head.bundleSha256 &&
                    previous.parentHeadSha256 != previous.bundleSha256 &&
                    previous.generationId != head.generationId && previous.driveFileId != head.driveFileId
            ) { "Backup head history mismatch" }
        }
    }

    fun currentReadParameters(): ReadParameters {
        val current = requireNotNull(head) { "No committed backup head" }
        return ReadParameters(
            current.driveFileId, current.expectedContext(ownerSubject, backupNamespace), current.bundleSha256
        )
    }

    override fun toString(): String = "PasskeyBackupAuthenticatedHead(redacted)"

    class ReadParameters(
        val fileId: String,
        val context: PasskeyBackupGeneration.Context,
        val sha256: String
    ) {
        override fun toString(): String = "PasskeyBackupAuthenticatedHead.ReadParameters(redacted)"
    }

    private companion object {
        const val PLACEHOLDER_GENERATION = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    }
}
