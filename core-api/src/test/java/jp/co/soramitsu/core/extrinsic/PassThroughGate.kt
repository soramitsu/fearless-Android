package jp.co.soramitsu.core.extrinsic

/** Runs every submission, for tests whose subject is not the account's record. */
internal object PassThroughGate : ExtrinsicSubmissionGate {
    private val untracked = object : ExtrinsicSubmissionTracking {
        override fun guard(signedExtrinsic: String, intent: String, authority: MutationExecutionGuard) = authority
        override fun acknowledged(transactionHash: String) = Unit
        override fun finished() = Unit
    }

    override suspend fun submit(chainId: String, accountId: ByteArray, send: suspend (ExtrinsicSubmissionTracking) -> String) =
        send(untracked)

    override suspend fun settled(chainId: String, accountId: ByteArray, transactionHash: String, executed: Boolean) = Unit
}
