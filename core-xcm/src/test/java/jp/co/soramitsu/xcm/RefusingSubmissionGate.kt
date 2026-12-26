package jp.co.soramitsu.xcm

import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionGate
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionTracking

/** For tests in which no extrinsic may reach the account's gate. */
internal object RefusingSubmissionGate : ExtrinsicSubmissionGate {
    override suspend fun submit(
        chainId: String,
        accountId: ByteArray,
        send: suspend (ExtrinsicSubmissionTracking) -> String
    ): String = error("must not submit")

    override suspend fun settled(
        chainId: String,
        accountId: ByteArray,
        transactionHash: String,
        executed: Boolean
    ) = error("must not settle")
}
