package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import java.util.UUID
import jp.co.soramitsu.common.data.network.send.WalletSendJournal
import jp.co.soramitsu.common.data.storage.Preferences
import kotlinx.coroutines.CancellationException

/** A Torii POST is never retried. Reconcile the retained hash after a timeout, cancellation or restart. */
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
        val key = "wallet.iroha.payment.v1." + WalletSendJournal.scopeHash(scope)
        val prior = read(key)
        val same = prior != null && prior.id == id && prior.fingerprint == fingerprint
        if (prior?.id == id && !same) throw NativeSendException(NativeSendException.Code.REVIEW_REQUIRED)
        if (same && prior?.state == State.Applied) return@withWalletLock prior.hash
        if (same && prior?.state == State.Rejected) throw NativeSendException(NativeSendException.Code.PAYMENT_FAILED, prior.hash)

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
        // Resolving another review must not silently submit or report success for the current one.
        if (signed == null && !same) throw NativeSendException(NativeSendException.Code.REVIEW_REQUIRED)
        current()
        pending.hash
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
