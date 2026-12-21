package jp.co.soramitsu.core.extrinsic

/**
 * Admits the extrinsics the app sends for an account on a network, whatever screen, feature or wallet they come from:
 * while the outcome of one is unknown, no other is signed. [ExtrinsicService] sends nothing outside it.
 */
interface ExtrinsicSubmissionGate {
    /**
     * Runs [send] once an earlier extrinsic of [accountId] on [chainId] is settled, or fails without running it.
     * [send] reads the nonce, signs, and reports to the tracking it is given, which records the signed extrinsic
     * before a byte of it leaves the wallet. Fails when the extrinsic may have been sent without an acknowledgement.
     */
    suspend fun submit(
        chainId: String,
        accountId: ByteArray,
        send: suspend (ExtrinsicSubmissionTracking) -> String
    ): String

    /**
     * The final outcome of [transactionHash] was proven and shown to the user by the feature that sent it, so the
     * account no longer waits for it. Does nothing when another extrinsic, or none, is recorded.
     */
    suspend fun settled(chainId: String, accountId: ByteArray, transactionHash: String)
}
