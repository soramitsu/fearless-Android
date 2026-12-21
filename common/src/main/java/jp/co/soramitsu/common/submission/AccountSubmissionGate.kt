package jp.co.soramitsu.common.submission

import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionGate
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionTracking
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * One unresolved extrinsic per network and account, for every operation the app submits. Before a new one is signed an
 * earlier one is resolved from the finalized head and then the account's nonce in that block: a used nonce means it
 * went through (or was replaced), reported with [PriorSendWentThrough]; an unused nonce past its mortal era means
 * it never can, so the new one goes on; anything else, a failed lookup or another submission of the account that is
 * still running refuses with [PriorSendUnresolved]. An earlier version could keep one without its nonce or without an
 * era: when nothing can settle it any more it is reported with [PriorSendUnverified]. An extrinsic that may have
 * left the wallet without an acknowledgement stays recorded and fails with [SendOutcomeUnknown] and its hash.
 *
 * The record of one that was sent, went through or cannot be verified is dropped only once a screen showed the user so
 * ([ShownSubmissions]). Until then, also after a restart, the account's next extrinsic reports it once more and stops.
 *
 * The failures carry the text for the user, so every screen that shows a failure's message tells them the truth.
 */
class AccountSubmissionGate(
    private val holds: AccountHoldJournal,
    private val finality: FinalizedExtrinsicReader,
    private val earlier: EarlierSubmissions,
    private val resources: ResourceManager
) : ExtrinsicSubmissionGate {

    override suspend fun submit(
        chainId: String,
        accountId: ByteArray,
        send: suspend (ExtrinsicSubmissionTracking) -> String
    ): String = withContext(Dispatchers.IO) {
        val scope = AccountHoldJournal.Scope(chainId, accountId)
        val running = submissions.getOrPut(scope.key) { Mutex() }
        // Not queued: once the running one is answered, a second confirmation of it would be sent as well.
        if (!running.tryLock()) throw unresolved()
        try {
            ShownSubmissions.settleShown()
            resolveEarlier(scope)
            val tracking = HoldTracking(holds, scope)
            try {
                send(tracking)
            } catch (cancelled: CancellationException) {
                // A record that stays is resolved before the account's next extrinsic.
                throw cancelled
            } catch (failure: Exception) {
                throw tracking.unknownHash?.let { unknown(it, failure) } ?: failure
            }
        } finally {
            running.unlock()
        }
    }

    override suspend fun settled(chainId: String, accountId: ByteArray, transactionHash: String, executed: Boolean) {
        val scope = AccountHoldJournal.Scope(chainId, accountId)
        if (executed) {
            ShownSubmissions.whenOutcomeShown(transactionHash) { holds.release(scope, transactionHash) }
        } else {
            // A record that cannot be dropped only holds the account until its nonce or era settles it.
            runCatching { holds.release(scope, transactionHash) }
        }
    }

    private suspend fun resolveEarlier(scope: AccountHoldJournal.Scope) {
        val records = keepingUnresolved {
            listOfNotNull(holds.read(scope)?.let { hold -> HeldSubmission(hold.pending) { holds.release(hold) } }) +
                earlier.unresolved(scope)
        }
        if (records.isEmpty()) return
        val pending = records.map { record -> record.pending.copy(included = record.search?.let { wasIncluded(scope, it) } == true) }
        val decision = decideAccountSubmission(pending, if (pending.all { it.acknowledged }) null else finalizedNonce(scope))
        keepingUnresolved { decision.settled.forEach { records[it].settle() } }
        // The one that is reported stays until its message was on screen.
        decision.reported?.let { reported ->
            ShownSubmissions.whenOutcomeShown(requireNotNull(decision.hash)) { records[reported].settle() }
        }
        when (decision.action) {
            SendGateDecision.Action.SEND -> Unit
            SendGateDecision.Action.ALREADY_SENT -> throw wentThrough(requireNotNull(decision.hash))
            SendGateDecision.Action.OUTCOME_UNKNOWN -> throw unverified(requireNotNull(decision.hash))
            // The others are EVM and TON decisions; an extrinsic is never signed again nor cancelled.
            SendGateDecision.Action.REFUSE, SendGateDecision.Action.RESEND_SAME, SendGateDecision.Action.CANCELLED -> throw unresolved()
        }
    }

    /** The finalized head first, then the nonce in its state: a nonce that has not moved there is final too. */
    private suspend fun finalizedNonce(scope: AccountHoldJournal.Scope): SubstrateGateLookup = try {
        val read = finality.finalizedNonce(scope.chainId, scope.accountId.fromHex())
        SubstrateGateLookup.Read(read.head, read.nonce)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        SubstrateGateLookup.Failed
    }

    /** Looks where it would be: in the first blocks after it was signed. A miss, or a failure, proves nothing. */
    private suspend fun wasIncluded(scope: AccountHoldJournal.Scope, search: InclusionSearch): Boolean = try {
        val before = search.after.number + SEARCHED_BLOCKS.toBigInteger()
        finality.search(scope.chainId, search.signedExtrinsic, before, SEARCHED_BLOCKS, search.after).inclusion != null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /** A record that cannot be read or dropped may still be unresolved. */
    private inline fun <T> keepingUnresolved(storage: () -> T): T = try {
        storage()
    } catch (failure: Exception) {
        throw unresolved(failure)
    }

    private fun unresolved(cause: Throwable? = null) =
        PriorSendUnresolved(resources.getString(R.string.send_prior_unresolved), cause)

    private fun wentThrough(hash: String) =
        PriorSendWentThrough(hash, resources.priorWentThroughMessage(hash))

    private fun unverified(hash: String) = PriorSendUnverified(hash, resources.priorUnverifiedMessage(hash))

    private fun unknown(hash: String, cause: Throwable) =
        SendOutcomeUnknown(hash, resources.getString(R.string.signing_transaction_unconfirmed, hash), cause)

    /**
     * Records one attempt before any byte reaches the network and admits a single output. The record is dropped when the
     * closed attempt proves that nothing was handed to the network, and, once a node acknowledged exactly these bytes,
     * when a screen showed the user that it was sent.
     */
    private class HoldTracking(
        private val holds: AccountHoldJournal,
        private val scope: AccountHoldJournal.Scope
    ) : ExtrinsicSubmissionTracking {
        private val lock = Any()
        private var validity: ExtrinsicValidity? = null
        private var nonce: BigInteger? = null
        private var hold: AccountHoldJournal.Hold? = null
        private var admitted = false
        private var acknowledged = false
        private var closed = false

        /** The extrinsic that may have been sent although no node acknowledged it. */
        val unknownHash: String?
            get() = synchronized(lock) { hold?.transactionHash?.takeIf { admitted && !acknowledged } }

        override fun validity(window: ExtrinsicValidity) = synchronized(lock) { validity = window }

        override fun nonce(value: BigInteger) = synchronized(lock) { nonce = value }

        override fun guard(signedExtrinsic: String, intent: String, authority: MutationExecutionGuard): MutationExecutionGuard {
            authority.check(intent)
            val (window, signedNonce) = synchronized(lock) { validity to nonce }
            // Without them the record could never settle.
            check(window != null && signedNonce != null) { "The transaction's nonce or validity window is unknown" }
            val hash = signedExtrinsic.fromHex().blake2b256().toHexString(withPrefix = true)
            val retained = holds.retain(scope, hash, signedNonce, window)
            synchronized(lock) { hold = retained }
            authority.check(intent)
            return object : MutationExecutionGuard {
                override fun <T> runIfAuthorized(intentSha256: String, operation: () -> T): T =
                    authority.runIfAuthorized(intentSha256, operation)

                override fun <T> runSubmissionIfAuthorized(intentSha256: String, operation: () -> T): T =
                    authority.runSubmissionIfAuthorized(intentSha256) {
                        synchronized(lock) {
                            check(!closed && !admitted) { "The submission attempt is closed" }
                            admitted = true
                        }
                        operation()
                    }
            }
        }

        override fun acknowledged(transactionHash: String) {
            synchronized(lock) {
                require(transactionHash == checkNotNull(hold).transactionHash)
                acknowledged = true
            }
            ShownSubmissions.whenSentShown(transactionHash) { holds.release(scope, transactionHash) }
        }

        override fun finished() {
            val unsent = synchronized(lock) {
                closed = true
                hold.takeIf { !admitted && !acknowledged }
            }
            // A record that cannot be dropped only holds the account until its nonce or era settles it.
            unsent?.let { runCatching { holds.release(it) } }
        }
    }

    private companion object {
        const val SEARCHED_BLOCKS = 64
        val submissions = ConcurrentHashMap<String, Mutex>()
    }
}
