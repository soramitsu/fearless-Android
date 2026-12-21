package jp.co.soramitsu.common.submission

/** One unresolved extrinsic of an account, and how to drop its record once it is settled. */
class HeldSubmission(val pending: SubstratePendingSend, val settle: () -> Unit)

/**
 * Unresolved extrinsics recorded outside [AccountHoldJournal]: those an earlier version of the app kept per wallet.
 * They are read where they are, never moved or merged, so an update cannot lose one, and they hold the account in
 * every wallet that has it until they settle.
 */
fun interface EarlierSubmissions {
    /** Fails when a record of the account cannot be read: nothing is sent past an unknown record. */
    fun unresolved(scope: AccountHoldJournal.Scope): List<HeldSubmission>
}
