package jp.co.soramitsu.wallet.impl.presentation.send

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendPlannerException
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinUtxoSelectionException
import jp.co.soramitsu.common.data.network.send.WalletSendJournalException
import jp.co.soramitsu.common.data.network.solana.SolanaAccountPreflightException
import jp.co.soramitsu.common.data.network.solana.SolanaPaymentQuoteException
import jp.co.soramitsu.common.submission.ShownSubmissions
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.NativeSendException

/** Maps typed protocol failures to actionable localized copy without displaying provider payloads. */
object NativeSendError {
    /**
     * Preserves the trusted remote-veto title while redacting all provider errors. A payment that could not be verified
     * is named, for the explorer; its record goes once a screen showed that ([ShownSubmissions]).
     */
    fun display(error: Throwable, resources: jp.co.soramitsu.common.resources.ResourceManager): Throwable =
        if (error is jp.co.soramitsu.wallet.impl.domain.SendPausedException) error
        else Exception(resources.getString(message(error)).let { text ->
            unverifiedHash(error)?.let { ShownSubmissions.message(it, "$text\n\n$it") } ?: text
        })

    private fun unverifiedHash(error: Throwable): String? = (error as? NativeSendException)?.takeIf {
        it.code in setOf(NativeSendException.Code.PAYMENT_UNVERIFIED, NativeSendException.Code.PRIOR_PAYMENT_UNVERIFIED,
            NativeSendException.Code.PAYMENT_DROPPED, NativeSendException.Code.PRIOR_PAYMENT_DROPPED)
    }?.transactionId

    fun message(error: Throwable): Int = when (error) {
        is NativeSendException -> when (error.code) {
            NativeSendException.Code.PAYMENT_PENDING -> R.string.send_existing_pending
            NativeSendException.Code.PAYMENT_FAILED -> R.string.send_failed_message
            NativeSendException.Code.REVIEW_REQUIRED, NativeSendException.Code.WALLET_CHANGED, NativeSendException.Code.QUOTE_EXPIRED -> R.string.send_review_changed
            NativeSendException.Code.UNSUPPORTED_ACCOUNT -> R.string.send_unsupported_account
            NativeSendException.Code.STORAGE_UNAVAILABLE -> R.string.send_storage_unavailable
            NativeSendException.Code.PAYMENT_NOT_SENT -> R.string.send_solana_not_sent
            NativeSendException.Code.PAYMENT_REFUSED -> R.string.send_solana_refused
            NativeSendException.Code.PAYMENT_EXPIRED -> R.string.send_solana_expired_not_sent
            NativeSendException.Code.PAYMENT_UNVERIFIED -> R.string.send_solana_payment_unverified
            NativeSendException.Code.PAYMENT_REPLACED -> R.string.send_bitcoin_replaced
            NativeSendException.Code.PRIOR_PAYMENT_REPLACED -> R.string.send_bitcoin_prior_replaced
            NativeSendException.Code.PRIOR_PAYMENT_EXPIRED -> R.string.send_solana_prior_expired
            NativeSendException.Code.PRIOR_PAYMENT_UNVERIFIED -> R.string.send_solana_prior_unverified
            NativeSendException.Code.PAYMENT_DROPPED -> R.string.send_bitcoin_dropped
            NativeSendException.Code.PRIOR_PAYMENT_DROPPED -> R.string.send_bitcoin_prior_dropped
            else -> R.string.fee_calculation_error
        }
        is jp.co.soramitsu.common.data.storage.pin.WalletPinRecoveryRequiredException -> R.string.pin_recovery_view_only_intro
        is WalletSendJournalException -> R.string.send_storage_unavailable
        is BitcoinSendPlannerException -> when (error.code) {
            BitcoinSendPlannerException.Code.INVALID_RECIPIENT_ADDRESS -> R.string.send_bitcoin_address_help
            BitcoinSendPlannerException.Code.NO_SPENDABLE_UTXOS -> R.string.send_insufficient_spendable
            BitcoinSendPlannerException.Code.REVIEWED_INPUT_CHANGED -> R.string.send_review_changed
            else -> R.string.fee_calculation_error
        }
        is BitcoinUtxoSelectionException -> when (error.code) {
            BitcoinUtxoSelectionException.Code.AMOUNT_BELOW_DUST -> R.string.send_bitcoin_dust
            BitcoinUtxoSelectionException.Code.REQUIRED_COIN_UNAVAILABLE -> R.string.send_bitcoin_coin_unavailable
            BitcoinUtxoSelectionException.Code.INSUFFICIENT_FUNDS, BitcoinUtxoSelectionException.Code.UTXOS_REQUIRED -> R.string.send_insufficient_spendable
            else -> R.string.fee_calculation_error
        }
        is SolanaPaymentQuoteException -> when (error.code) {
            SolanaPaymentQuoteException.Code.BLOCKHASH_EXPIRED, SolanaPaymentQuoteException.Code.REVIEW_CHANGED -> R.string.send_review_changed
            SolanaPaymentQuoteException.Code.INSUFFICIENT_TOKEN_BALANCE -> R.string.send_insufficient_spendable
            SolanaPaymentQuoteException.Code.UNSUPPORTED_TOKEN -> R.string.send_solana_token2022_unsupported
            SolanaPaymentQuoteException.Code.TOKEN_CHARGES_FEE -> R.string.send_solana_token_fee
            SolanaPaymentQuoteException.Code.TOKEN_HAS_TRANSFER_HOOK -> R.string.send_solana_token_hook
            SolanaPaymentQuoteException.Code.TOKEN_PAUSED -> R.string.send_solana_token_paused
            SolanaPaymentQuoteException.Code.TOKEN_NOT_TRANSFERABLE -> R.string.send_solana_token_not_transferable
            SolanaPaymentQuoteException.Code.TOKEN_AMOUNT_SCALED -> R.string.send_solana_token_scaled
            SolanaPaymentQuoteException.Code.TOKEN_NEEDS_RECIPIENT_ACCOUNT -> R.string.send_solana_token_recipient_account
            SolanaPaymentQuoteException.Code.TOKEN_ACCOUNT_REQUIRES_MEMO -> R.string.send_solana_token_memo
            SolanaPaymentQuoteException.Code.TOKEN_ACCOUNT_CONFIDENTIAL_ONLY -> R.string.send_solana_token_confidential_only
            else -> R.string.fee_calculation_error
        }
        is SolanaAccountPreflightException -> when (error.code) {
            SolanaAccountPreflightException.Code.INSUFFICIENT_BALANCE -> R.string.send_insufficient_spendable
            SolanaAccountPreflightException.Code.RECIPIENT_BELOW_RENT, SolanaAccountPreflightException.Code.SENDER_BELOW_RENT -> R.string.send_solana_rent
            else -> R.string.send_solana_account_invalid
        }
        else -> R.string.fee_calculation_error
    }
}
