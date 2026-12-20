package jp.co.soramitsu.wallet.impl.domain

import java.math.BigInteger
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionTracking
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.data.network.blockchain.PriorSendUnresolved
import jp.co.soramitsu.wallet.impl.data.network.blockchain.PriorSendWentThrough
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SendGateDecision
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SendOutcomeUnknown
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SubstrateGateLookup
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SubstratePendingSend
import jp.co.soramitsu.wallet.impl.data.network.blockchain.decideSubstrateSend
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionJournal
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionReconciler
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionTracking
import jp.co.soramitsu.xcm.XcmTrackedSubmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Cross-chain and bridge transfers share one unsettled-transfer record per wallet, origin network and sender
 * account: a new transfer is signed only when no earlier one of that scope is unsettled.
 */
class CrossChainSubmissions(
    private val journal: CrossChainSubmissionJournal,
    private val finality: FinalizedExtrinsicReader,
    private val reconciler: CrossChainSubmissionReconciler = CrossChainSubmissionReconciler(journal, finality)
) {
    fun scope(walletId: Long, originChain: Chain, senderAccountId: ByteArray) = CrossChainSubmissionJournal.Scope(
        walletId = walletId,
        chainId = originChain.id.removePrefix("0x").lowercase(),
        accountId = senderAccountId.toHexString(withPrefix = false)
    )

    suspend fun pending(scope: CrossChainSubmissionJournal.Scope): CrossChainSubmissionJournal.Submission? =
        withContext(Dispatchers.IO) { journal.read(scope) }

    /**
     * Runs [block] with a tracked submission that retains the signed bytes before they are sent. Fails with
     * [jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionPendingException] while an earlier transfer of
     * [scope] is unsettled.
     */
    suspend fun <T> send(
        scope: CrossChainSubmissionJournal.Scope,
        details: CrossChainSubmissionJournal.Details,
        signingProvider: KeypairProvider,
        block: suspend (XcmTrackedSubmission) -> T
    ): T = withContext(Dispatchers.IO) {
        journal.withScope(scope) {
            journal.requireAvailable(scope)
            // Captured before signing: only blocks after it can hold this attempt.
            val anchor = finality.anchor(scope.chainId)
            val tracking = CrossChainSubmissionTracking(journal, scope, details, anchor)
            block(XcmTrackedSubmission(scope.walletId, signingProvider, tracking))
        }
    }

    /**
     * Sends a plain transfer of [scope] (to an account on its own network) with a tracked submission. The scope's one
     * record is shared with cross-chain transfers. An earlier plain transfer is first resolved from the finalized head
     * and then the sender's nonce in that block: a used nonce means it went through (or was replaced), reported once
     * with [PriorSendWentThrough]; an unused nonce past its validity window means it never can, so this one goes on;
     * anything else, a lookup failure or an earlier cross-chain transfer refuses with [PriorSendUnresolved]. When this
     * transfer may have left the wallet without an acknowledgement, it fails with [SendOutcomeUnknown] and its hash.
     */
    suspend fun sendTransfer(
        scope: CrossChainSubmissionJournal.Scope,
        details: CrossChainSubmissionJournal.Details,
        submit: suspend (ExtrinsicSubmissionTracking) -> String
    ): String = withContext(Dispatchers.IO) {
        journal.withScope(scope) {
            journal.read(scope)?.let { resolveBeforeTransfer(it) }
            // Captured before signing: only blocks after it can hold this attempt.
            val tracking = CrossChainSubmissionTracking(journal, scope, details, finality.anchor(scope.chainId))
            val hash = try {
                submit(PlainTransferTracking(tracking))
            } catch (cancelled: CancellationException) {
                // A record that stays is resolved before the next transfer.
                throw cancelled
            } catch (failure: Exception) {
                throw outcomeOf(failure, scope, tracking)
            }
            // A node acknowledged exactly these bytes and the user is told they were sent; a failed cleanup leaves an
            // acknowledged record, which the next transfer drops.
            runCatching { journal.read(scope)?.takeIf { it.attemptId == tracking.submission?.attemptId }?.let(journal::release) }
            hash
        }
    }

    private suspend fun resolveBeforeTransfer(record: CrossChainSubmissionJournal.Submission) {
        if (!record.isPlainTransfer) throw PriorSendUnresolved()
        val lookup = if (record.acknowledged) null else readNonce(record.scope)
        val decision = decideSubstrateSend(
            SubstratePendingSend(
                transactionHash = record.transactionHash,
                nonce = record.nonce,
                lastValidBlock = record.validity?.deathBlock?.minus(BigInteger.ONE),
                acknowledged = record.acknowledged
            ),
            lookup
        )
        if (decision.clear) journal.release(record)
        when (decision.action) {
            SendGateDecision.Action.ALREADY_SENT -> throw PriorSendWentThrough(record.transactionHash)
            // CANCELLED is an EVM decision; a Substrate record is never cancelled.
            SendGateDecision.Action.REFUSE, SendGateDecision.Action.RESEND_SAME, SendGateDecision.Action.CANCELLED ->
                throw PriorSendUnresolved()
            SendGateDecision.Action.SEND -> Unit
        }
    }

    /** The finalized head first, then the nonce in its state: a nonce that has not moved there is final too. */
    private suspend fun readNonce(scope: CrossChainSubmissionJournal.Scope): SubstrateGateLookup = try {
        val head = finality.anchor(scope.chainId)
        SubstrateGateLookup.Read(head.number, finality.accountNonceAt(head, scope.accountId.fromHex()))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        SubstrateGateLookup.Failed
    }

    /** Only a record the sealed gate dropped proves that nothing left the wallet; otherwise the outcome is unknown. */
    private fun outcomeOf(
        failure: Exception,
        scope: CrossChainSubmissionJournal.Scope,
        tracking: CrossChainSubmissionTracking
    ): Exception {
        val retained = tracking.submission ?: return failure
        val current = runCatching { journal.read(scope) }.getOrElse { return SendOutcomeUnknown(retained.transactionHash) }
        return if (current?.attemptId == retained.attemptId) SendOutcomeUnknown(retained.transactionHash) else failure
    }

    /** A plain transfer is signed only with a known nonce and validity window, so its record can always settle. */
    private class PlainTransferTracking(private val delegate: CrossChainSubmissionTracking) : ExtrinsicSubmissionTracking {
        @Volatile private var windowKnown = false
        @Volatile private var nonceKnown = false

        override fun validity(window: ExtrinsicValidity) {
            windowKnown = true
            delegate.validity(window)
        }

        override fun nonce(value: BigInteger) {
            nonceKnown = true
            delegate.nonce(value)
        }

        override fun guard(signedExtrinsic: String, intent: String, authority: MutationExecutionGuard): MutationExecutionGuard {
            check(windowKnown && nonceKnown) { "The transfer's nonce or validity window is unknown" }
            return delegate.guard(signedExtrinsic, intent, authority)
        }

        override fun acknowledged(transactionHash: String) = delegate.acknowledged(transactionHash)

        override fun finished() = delegate.finished()
    }

    suspend fun check(scope: CrossChainSubmissionJournal.Scope, attemptId: String): CrossChainSubmissionReconciler.Outcome =
        withContext(Dispatchers.IO) { reconciler.check(scope, attemptId) }

    /** The last transfer of [scope] proven included, kept until the user dismisses it. */
    suspend fun included(scope: CrossChainSubmissionJournal.Scope): CrossChainSubmissionJournal.Submission? =
        withContext(Dispatchers.IO) { journal.readIncluded(scope) }

    suspend fun dismissIncluded(submission: CrossChainSubmissionJournal.Submission) = withContext(Dispatchers.IO) {
        journal.withScope(submission.scope) { journal.dismissIncluded(submission) }
    }
}
