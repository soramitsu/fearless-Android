package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import java.util.UUID
import jp.co.soramitsu.common.data.network.send.WalletSendJournal
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.ShownSubmissions
import kotlinx.coroutines.CancellationException

/**
 * A Torii POST is never retried. Reconcile the retained hash after a timeout, cancellation or restart. A payment of
 * another review that was applied stops the next one with [PriorSendWentThrough] until a screen showed the user so
 * ([ShownSubmissions]), as [NativeSendExecutor] does.
 */
internal class IrohaPaymentJournal(private val preferences: Preferences) {
    private val locks = WalletSendJournal(preferences)
    private data class Record(val id: String, val fingerprint: String, val hash: String, val state: State)
    private enum class State { Pending, Applied, Rejected }

    suspend fun execute(
        scope: String,
        id: String,
        fingerprint: String,
        current: suspend () -> Unit,
        prepare: suspend () -> IrohaSignedTransfer,
        submit: suspend (IrohaSignedTransfer) -> String,
        reconcile: suspend (String) -> String
    ): String = locks.withWalletLock(scope) {
        require(UUID.fromString(id).toString() == id && DIGEST.matches(fingerprint))
        current()
        ShownSubmissions.settleShown()
        val scopeHash = WalletSendJournal.scopeHash(scope)
        val key = "wallet.iroha.payment.v1.$scopeHash"
        val toldKey = "wallet.iroha.told.v1.$scopeHash"
        val prior = read(key)
        val same = prior != null && prior.id == id && prior.fingerprint == fingerprint
        if (prior?.id == id && !same) throw NativeSendException(NativeSendException.Code.REVIEW_REQUIRED)
        if (same && prior?.state == State.Applied) return@withWalletLock prior.hash.also { hash ->
            ShownSubmissions.whenSentShown(hash) { markTold(toldKey, hash) }
        }
        if (same && prior?.state == State.Rejected) throw NativeSendException(NativeSendException.Code.PAYMENT_FAILED, prior.hash)
        if (prior?.state == State.Applied && !isTold(toldKey, prior.hash)) {
            throw wentThrough(toldKey, prior.hash)
        }

        val pending: Record
        val signed: IrohaSignedTransfer?
        if (prior?.state == State.Pending) {
            pending = prior
            signed = null
        } else {
            signed = prepare()
            val hash = requireNotNull(signed.transactionHashHex)
            require(MARKED_HASH.matches(hash) && signed.signedTransaction.isNotEmpty())
            current()
            pending = Record(id, fingerprint, hash, State.Pending)
            store(key, pending)
        }
        try {
            val hash = if (signed == null) reconcile(pending.hash) else submit(signed)
            check(hash == pending.hash)
            store(key, pending.copy(state = State.Applied))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: IrohaSettlementRejected) {
            if (rejected.hash != pending.hash) throw NativeSendException(NativeSendException.Code.PAYMENT_PENDING, pending.hash)
            store(key, pending.copy(state = State.Rejected))
            throw NativeSendException(NativeSendException.Code.PAYMENT_FAILED, pending.hash)
        } catch (failure: Exception) {
            throw NativeSendException(NativeSendException.Code.PAYMENT_PENDING, pending.hash)
        }
        // The payment of another review went through: that is reported, and the current one is neither sent nor called sent.
        if (signed == null && !same) throw wentThrough(toldKey, pending.hash)
        ShownSubmissions.whenSentShown(pending.hash) { markTold(toldKey, pending.hash) }
        current()
        pending.hash
    }

    private fun wentThrough(toldKey: String, hash: String): PriorSendWentThrough {
        ShownSubmissions.whenOutcomeShown(hash) { markTold(toldKey, hash) }
        return PriorSendWentThrough(hash)
    }

    /** A mark that cannot be stored only means one more report. */
    private fun markTold(toldKey: String, hash: String) {
        preferences.replaceStringsDurably(mapOf(toldKey to hash), emptySet())
    }

    private fun isTold(toldKey: String, hash: String): Boolean = try {
        preferences.getString(toldKey) == hash
    } catch (_: Exception) {
        false
    }

    private fun read(key: String): Record? {
        return try {
            val encoded = preferences.getString(key) ?: return null
            require(encoded.length <= 200)
            val fields = encoded.split('|', limit = 5)
            require(fields.size == 4 && UUID.fromString(fields[0]).toString() == fields[0])
            require(DIGEST.matches(fields[1]) && MARKED_HASH.matches(fields[2]))
            Record(fields[0], fields[1], fields[2], State.valueOf(fields[3]))
        } catch (_: Exception) {
            throw NativeSendException(NativeSendException.Code.STORAGE_UNAVAILABLE)
        }
    }

    private fun store(key: String, record: Record) {
        val encoded = listOf(record.id, record.fingerprint, record.hash, record.state.name).joinToString("|")
        val durable = try {
            preferences.replaceStringsDurably(mapOf(key to encoded), emptySet()) && read(key) == record
        } catch (_: Exception) {
            false
        }
        if (!durable) throw NativeSendException(NativeSendException.Code.STORAGE_UNAVAILABLE)
    }

    private companion object {
        val DIGEST = Regex("[a-f0-9]{64}")
        val MARKED_HASH = Regex("[a-f0-9]{63}[13579bdf]")
    }
}
