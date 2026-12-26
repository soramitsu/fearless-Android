package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinCoin
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinPaymentState
import jp.co.soramitsu.common.data.network.send.DroppedBitcoinSend
import jp.co.soramitsu.common.data.network.send.PendingWalletSend
import jp.co.soramitsu.common.data.network.send.WalletSendAccount
import jp.co.soramitsu.common.data.network.send.WalletSendJournal
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.ShownSubmissions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Saves public signed bytes before submission and never replaces a possibly submitted payment. One pending payment
 * holds its account in every wallet with the same key, whichever of them sent it. One that went through stops the
 * account's next payment with [PriorSendWentThrough] until a screen showed the user so ([ShownSubmissions]), because
 * that next one may be the same payment entered again.
 */
class NativeSendExecutor(
    private val journal: WalletSendJournal,
    /**
     * Told before a payment's record is removed because it can never land, to close its history row; the record
     * stays if this fails. `verified` is false when the payment is too old for an expiry to show that nothing left
     * the wallet.
     */
    private val onReleased: suspend (payment: PendingWalletSend, verified: Boolean) -> Unit = { _, _ -> },
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    /**
     * A retry polls and resubmits the retained bytes. Provider ambiguity always remains pending: a payment is
     * released only by chain evidence or by a proof that it can never land ([NativeSendNeverLandedException]).
     * A release always ends the call, so the user learns about it before anything new is signed or sent.
     */
    suspend fun execute(
        binding: NativeSendBinding,
        quoteId: String?,
        kind: PendingWalletSend.Kind,
        requireCurrentWallet: suspend () -> Unit,
        prepare: suspend () -> PendingWalletSend,
        submit: suspend (PendingWalletSend) -> Unit,
        status: suspend (PendingWalletSend) -> PendingWalletSend.State?
    ): String = journal.withAccountLock(binding.scope, binding.account) {
        requireCurrentWallet()
        ShownSubmissions.settleShown()
        var prior = journal.read(binding.scope)
        var expired = false
        prior?.takeIf { it.state == PendingWalletSend.State.Pending }?.let { pending ->
            val observed = observe(binding, quoteId, pending, requireCurrentWallet, status)
            prior = observed.payment
            expired = observed.expired
        }
        val wasPending = prior?.state == PendingWalletSend.State.Pending
        var firstSubmission = false
        val payment = when {
            (prior != null && prior?.quoteId == quoteId) || wasPending -> {
                val retained = requireNotNull(prior)
                if (retained.quoteId != quoteId || retained.kind != kind || retained.fingerprint != binding.fingerprint) {
                    throw NativeSendException(NativeSendException.Code.PAYMENT_PENDING, retained.transactionId)
                }
                retained
            }
            else -> {
                if (quoteId == null) throw NativeSendException(NativeSendException.Code.REVIEW_REQUIRED)
                // The same key can be in another wallet, whose payment this one would repeat.
                val others = journal.elsewhere(binding.scope, binding.account).map { other ->
                    if (other.state == PendingWalletSend.State.Pending) observe(binding, quoteId, other, requireCurrentWallet, status).payment else other
                }
                others.firstOrNull { it.state == PendingWalletSend.State.Pending }?.let {
                    throw NativeSendException(NativeSendException.Code.PAYMENT_PENDING, it.transactionId)
                }
                // Each is reported in its turn. A failed payment moved nothing and stops nothing.
                (listOfNotNull(prior) + others).firstOrNull { it.state == PendingWalletSend.State.Confirmed && !journal.isTold(it) }?.let {
                    ShownSubmissions.whenOutcomeShown(it.transactionId) { journal.markTold(it) }
                    throw PriorSendWentThrough(it.transactionId)
                }
                val prepared = prepare()
                require(prepared.kind == kind && prepared.quoteId == quoteId && prepared.fingerprint == binding.fingerprint)
                currentCoroutineContext().ensureActive()
                requireCurrentWallet()
                journal.retain(binding.scope, prepared).also { firstSubmission = it === prepared }
            }
        }
        if (payment.state == PendingWalletSend.State.Failed) {
            throw NativeSendException(NativeSendException.Code.PAYMENT_FAILED, payment.transactionId)
        }
        if (payment.state == PendingWalletSend.State.Confirmed) markToldByReceipt(payment)
        // Expired bytes can never land, so they are not sent again while the payment waits for a second host's proof.
        if (payment.state == PendingWalletSend.State.Confirmed || expired) return@withAccountLock payment.transactionId
        currentCoroutineContext().ensureActive()
        requireCurrentWallet()
        // How long nobody has had a Bitcoin payment counts from the last offer, so that one is written down first.
        if (!firstSubmission && kind == PendingWalletSend.Kind.Bitcoin && !journal.markOffered(payment, nowMillis())) {
            return@withAccountLock payment.transactionId
        }
        // Once retained, any failure (including cancellation after submission) leaves the same bytes.
        try {
            // The screen that gets this result says that the payment was sent. After any other answer it is not known.
            if (safely { submit(payment) } != null) markToldByReceipt(payment)
        } catch (proof: NativeSendNeverLandedException) {
            // Only the first submission can prove that no node has the payment. A refused retry proves nothing
            // about earlier attempts, which stay pending until the chain decides.
            if (firstSubmission && proof.reason in listOf(NativeSendNeverLandedException.Reason.NOT_SENT, NativeSendNeverLandedException.Reason.REFUSED)) {
                release(payment, requireCurrentWallet)
                throw NativeSendException(
                    if (proof.reason == NativeSendNeverLandedException.Reason.NOT_SENT) NativeSendException.Code.PAYMENT_NOT_SENT
                    else NativeSendException.Code.PAYMENT_REFUSED,
                    payment.transactionId
                )
            }
        }
        when (observe(binding, quoteId, payment, requireCurrentWallet, status).payment.state) {
            PendingWalletSend.State.Failed -> throw NativeSendException(NativeSendException.Code.PAYMENT_FAILED, payment.transactionId)
            PendingWalletSend.State.Confirmed -> markToldByReceipt(payment)
            PendingWalletSend.State.Pending -> Unit
        }
        payment.transactionId
    }

    /** This call returns [payment] as sent. */
    private fun markToldByReceipt(payment: PendingWalletSend) =
        ShownSubmissions.whenSentShown(payment.transactionId) { journal.markTold(payment) }

    /** A pending payment as the network shows it now; [expired] when a host proved that it can never land any more. */
    private class Observed(val payment: PendingWalletSend, val expired: Boolean = false)

    /**
     * Settles a pending payment that the network decided. An expiry follows [decideExpiry], and one whose coins a
     * confirmed transaction spent can never land. A release ends the call, because these bytes can never be sent again
     * and a different payment may proceed only once the user, who now knows, confirms it again. One that could not be
     * verified may have landed, so its record goes only once a screen showed that. A Bitcoin payment that no service has
     * any more ([maySendBesideUnlisted]) ends the call in the same way and then becomes a dropped one ([droppedCoins]).
     */
    private suspend fun observe(
        binding: NativeSendBinding,
        quoteId: String?,
        pending: PendingWalletSend,
        requireCurrentWallet: suspend () -> Unit,
        status: suspend (PendingWalletSend) -> PendingWalletSend.State?
    ): Observed {
        val state = try {
            safely { status(pending) }
        } catch (proof: NativeSendNeverLandedException) {
            val replaced = proof.reason == NativeSendNeverLandedException.Reason.REPLACED
            val decision = if (replaced) ExpiryDecision.RELEASE_EXPIRED else decideExpiry(pending.expiryVerifiable(nowMillis()), proof.corroborated)
            if (decision == ExpiryDecision.KEEP_PENDING) {
                requireCurrentWallet()
                return Observed(pending, expired = true)
            }
            val verified = decision == ExpiryDecision.RELEASE_EXPIRED
            if (verified) release(pending, requireCurrentWallet) else ShownSubmissions.whenOutcomeShown(pending.transactionId) {
                onReleased(pending, false)
                journal.discard(pending)
            }
            throw NativeSendException(
                when {
                    replaced && pending.quoteId == quoteId -> NativeSendException.Code.PAYMENT_REPLACED
                    replaced -> NativeSendException.Code.PRIOR_PAYMENT_REPLACED
                    pending.quoteId == quoteId && verified -> NativeSendException.Code.PAYMENT_EXPIRED
                    pending.quoteId == quoteId -> NativeSendException.Code.PAYMENT_UNVERIFIED
                    verified -> NativeSendException.Code.PRIOR_PAYMENT_EXPIRED
                    else -> NativeSendException.Code.PRIOR_PAYMENT_UNVERIFIED
                },
                pending.transactionId
            )
        } catch (absence: NativeSendUnlistedException) {
            requireCurrentWallet()
            val offeredAt = journal.lastOffered(pending)
            if (!maySendBesideUnlisted(nowMillis(), offeredAt, absence.everyService)) return Observed(pending)
            ShownSubmissions.whenOutcomeShown(pending.transactionId) {
                onReleased(pending, false)
                journal.drop(pending, binding.account, offeredAt)
            }
            throw NativeSendException(
                if (pending.quoteId == quoteId) NativeSendException.Code.PAYMENT_DROPPED else NativeSendException.Code.PRIOR_PAYMENT_DROPPED,
                pending.transactionId
            )
        }
        requireCurrentWallet()
        return Observed(if (state == null || state == PendingWalletSend.State.Pending) pending else journal.settle(pending, state))
    }

    /**
     * The coins of every Bitcoin payment of [account] that was dropped and can still land, by payment. A payment that
     * spends one coin of each can never land besides any of them, and neither can a later one that does the same.
     */
    suspend fun droppedCoins(account: WalletSendAccount, state: suspend (DroppedBitcoinSend) -> BitcoinPaymentState): List<Set<BitcoinCoin>> =
        journal.dropped(account).filterNot { state(it).isFinal() }.map { it.coins }

    /**
     * [droppedCoins] right before the account's next payment is signed. A dropped payment that a block has after all
     * ends the call and leaves the list once a screen showed that it went through. One whose coin another transaction
     * in a block spent leaves it at once.
     */
    suspend fun settleDropped(account: WalletSendAccount, state: suspend (DroppedBitcoinSend) -> BitcoinPaymentState): List<Set<BitcoinCoin>> =
        journal.dropped(account).mapNotNull { payment ->
            when (state(payment)) {
                BitcoinPaymentState.CONFIRMED -> {
                    ShownSubmissions.whenOutcomeShown(payment.transactionId) { journal.forgetDropped(account, payment.transactionId) }
                    throw PriorSendWentThrough(payment.transactionId)
                }
                BitcoinPaymentState.REPLACED -> null.also { journal.forgetDropped(account, payment.transactionId) }
                BitcoinPaymentState.UNDECIDED, BitcoinPaymentState.UNLISTED, BitcoinPaymentState.UNLISTED_IN_PART -> payment.coins
            }
        }

    private fun BitcoinPaymentState.isFinal() = this == BitcoinPaymentState.CONFIRMED || this == BitcoinPaymentState.REPLACED

    /**
     * Removes a payment proven never to land, only while the wallet that found it is still selected. Its history row is closed
     * first and the record is removed only after that worked: if either step stops, the next check finds the
     * record and releases it again.
     */
    private suspend fun release(payment: PendingWalletSend, requireCurrentWallet: suspend () -> Unit) {
        requireCurrentWallet()
        onReleased(payment, true)
        requireCurrentWallet()
        journal.discard(payment)
    }

    /** Provider failures stay ambiguous; cancellation and what a status or submit step found out pass through. */
    private suspend fun <T> safely(block: suspend () -> T): T? = try { block() } catch (error: CancellationException) {
        throw error
    } catch (error: NativeSendNeverLandedException) {
        throw error
    } catch (error: NativeSendUnlistedException) {
        throw error
    } catch (_: Exception) { null }

    companion object {
        /**
         * How long after signing an expiry with no trace still shows that nothing left the wallet. Nodes keep only
         * part of the ledger, so an empty lookup for an older payment may only mean that its history is gone.
         */
        const val VERIFIABLE_FOR_MILLIS: Long = 6 * 60 * 60 * 1000L

        /** How long after the last offer a Bitcoin payment that every service says it does not have still holds its account. */
        const val UNLISTED_HOLD_MILLIS: Long = 24 * 60 * 60 * 1000L

        /**
         * The same when a service gives no answer, which can be for good. A Bitcoin node forgets a transaction that no
         * block took for 14 days (-mempoolexpiry=336), so by then only a new offer could have kept it anywhere.
         */
        const val UNANSWERED_HOLD_MILLIS: Long = 14 * UNLISTED_HOLD_MILLIS
    }
}

/** What an expiry with no trace of the payment allows. */
enum class ExpiryDecision {
    /** Proven, for an expiry by two hosts while they still hold the history: nothing left the wallet. */
    RELEASE_EXPIRED,

    /** One host's empty lookup can come from a backend without that history, and a second one can still check it. */
    KEEP_PENDING,

    /** Too old, or signed at no usable time, for any host to prove it: released, so that sends are never blocked for good. */
    RELEASE_UNVERIFIED
}

/** Decides an expiry of a payment that is [verifiable] ([expiryVerifiable]) and that two distinct hosts proved or not. */
fun decideExpiry(verifiable: Boolean, corroborated: Boolean): ExpiryDecision = when {
    !verifiable -> ExpiryDecision.RELEASE_UNVERIFIED
    corroborated -> ExpiryDecision.RELEASE_EXPIRED
    else -> ExpiryDecision.KEEP_PENDING
}

/** Whether an expiry seen at [nowMillis] still shows that this payment never left the wallet. */
fun PendingWalletSend.expiryVerifiable(nowMillis: Long): Boolean =
    nowMillis - createdAtMillis in 0..NativeSendExecutor.VERIFIABLE_FOR_MILLIS

/**
 * Whether the account of a Bitcoin payment that no service has may go on, seen at [nowMillis] after its signed bytes
 * were last offered at [offeredAtMillis]. A clock that was moved, in either direction, must not make the hold endless.
 * It is never a proof that the payment is gone, so the next payment has to spend one of its coins.
 */
fun maySendBesideUnlisted(nowMillis: Long, offeredAtMillis: Long, everyService: Boolean): Boolean {
    val hold = if (everyService) NativeSendExecutor.UNLISTED_HOLD_MILLIS else NativeSendExecutor.UNANSWERED_HOLD_MILLIS
    return nowMillis - offeredAtMillis !in (1 - hold) until hold
}
