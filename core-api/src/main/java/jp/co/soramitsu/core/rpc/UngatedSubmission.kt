package jp.co.soramitsu.core.rpc

/**
 * Sends an extrinsic to a node without the account's record. App code sends with
 * [jp.co.soramitsu.core.extrinsic.ExtrinsicService], which records the extrinsic first and refuses it while an earlier
 * one of the account is unresolved. Opt in only there and in tests.
 */
@RequiresOptIn(message = "Send extrinsics with ExtrinsicService: it records them before they are broadcast", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
annotation class UngatedSubmission
