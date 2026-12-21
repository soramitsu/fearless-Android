package jp.co.soramitsu.common.submission

import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader

/** One unresolved extrinsic of an account, and how to drop its record once it is settled. */
class HeldSubmission(
    val pending: SubstratePendingSend,
    /** Set when neither a nonce nor an era can settle it, so that only its bytes in a finalized block can. */
    val search: InclusionSearch? = null,
    val settle: () -> Unit
)

/** The exact bytes to look for in the finalized blocks after [after], which was finalized before they were signed. */
class InclusionSearch(val signedExtrinsic: String, val after: FinalizedExtrinsicReader.Anchor)

/**
 * Unresolved extrinsics recorded outside [AccountHoldJournal]: those an earlier version of the app kept per wallet.
 * They are read where they are, never moved or merged, so an update cannot lose one, and they hold the account in
 * every wallet that has it until they settle.
 */
fun interface EarlierSubmissions {
    /** Fails when a record of the account cannot be read: nothing is sent past an unknown record. */
    fun unresolved(scope: AccountHoldJournal.Scope): List<HeldSubmission>
}
