package jp.co.soramitsu.walletconnect.impl.presentation

import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.submission.ShownSubmissions
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EVM_RECEIPT_RETRY_MILLIS
import jp.co.soramitsu.wallet.impl.data.network.blockchain.awaitTransactionNode
import jp.co.soramitsu.wallet.impl.data.network.blockchain.evmNonceGapIsOver
import jp.co.soramitsu.wallet.impl.data.network.blockchain.hasEvmTransaction
import jp.co.soramitsu.wallet.impl.data.network.blockchain.leavesEvmTransactionUnknown
import jp.co.soramitsu.wallet.impl.data.network.blockchain.provesEvmCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.web3j.crypto.RawTransaction
import org.web3j.protocol.Web3j
import org.web3j.utils.Numeric
import java.math.BigInteger
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** The old payment was cancelled or its replacement reverted. Only a new request may be reviewed. */
internal class ReplacedEvmSubmission(val hash: String) :
    WalletConnectRequestRejectedException("The previous transaction was replaced. Request a new review.")

/** Another send of this account is unresolved. The dApp is told only that the request was not submitted. */
internal class EvmSendRefused :
    WalletConnectRequestRejectedException("Another transaction from this account is unconfirmed. This request was not submitted.")

/** An earlier send of this account went through. The user sees its hash once; the dApp never does. */
internal class EvmSendWentThrough(val hash: String) :
    WalletConnectRequestRejectedException("A previous transaction from this account went through. This request was not submitted.")

/**
 * Nothing tells whether an earlier send of this account, or [ofThisRequest] itself, went through. The user sees [hash];
 * the dApp does not.
 */
internal class EvmSendUnverified(val hash: String, val ofThisRequest: Boolean = false) :
    WalletConnectRequestRejectedException("A previous transaction from this account cannot be verified. This request was not submitted.")

/** The user's cancel of an earlier send of this account was included instead of it, reported once. The dApp learns no hash. */
internal class EvmSendCancelled :
    WalletConnectRequestRejectedException("A previous transaction from this account was cancelled. This request was not submitted.")

/** The original request owns the result. Never forward its hash to another session or request. */
internal class PreviousEvmSubmission(val hash: String) :
    WalletConnectRequestRejectedException("A previous transaction was located. This request was not submitted.")

/**
 * WalletConnectSignedRequests serializes approval through broadcast. Retain a durable hash before
 * the RPC can run. A fee refresh, new nonce, different request ID or reconnect must still find an
 * unresolved payment. After relay delivery, retain just its exact request binding for replays.
 */
@Singleton
class WalletConnectBroadcastJournal @Inject constructor(
    private val preferences: Preferences,
    private val pool: EthereumConnectionPool
) {
    private var unavailable = false

    /** Tests do not wait between the reads of a receipt. */
    internal var receiptRetryMillis = EVM_RECEIPT_RETRY_MILLIS

    /** The phone's clock. */
    internal var phoneMillis: () -> Long = System::currentTimeMillis

    /** Closing the screen cannot turn a submitted transaction into a user rejection. */
    @Synchronized
    internal fun ownsSubmission(topic: String, requestId: Long): Boolean {
        val id = digest(topic, requestId.toString())
        return read(REQUEST + id)?.let { it.owner == id && !it.replaced } == true
    }

    internal suspend fun requireUnusedId(request: WalletConnectRequest) = withContext(Dispatchers.IO) {
        val key = REQUEST + digest(request.topic, request.request.id.toString())
        synchronized(this@WalletConnectBroadcastJournal) {
            requireRequest(read(key) == null) { "The request id was already used" }
        }
    }

    internal fun entry(
        request: WalletConnectRequest,
        chainId: String,
        sender: ByteArray,
        raw: RawTransaction
    ): Entry {
        val id = digest(request.topic, request.request.id.toString())
        val payment = digest(
            chainId.toBigInteger().toString(), Numeric.toHexString(sender),
            Numeric.cleanHexPrefix(raw.to.orEmpty().lowercase()), raw.value.toString(),
            Numeric.cleanHexPrefix(raw.data.orEmpty().lowercase())
        )
        val content = digest(payment, request.request.method, request.request.params)
        return Entry(chainId, id, payment, content, Numeric.toHexString(sender))
    }

    internal data class Recovery(val hash: String, val canReply: Boolean)

    internal inner class Entry(
        private val chainId: String,
        private val id: String,
        private val payment: String,
        private val content: String,
        private val sender: String
    ) {
        private val pendingKey = PENDING + payment
        private val requestKey = REQUEST + id

        private fun current(): Record? {
            val own = read(requestKey)
            if (own != null) {
                requireRequest(own.content == content) { "The request id was already used" }
                if (own.accepted || own.replaced || own.unverified) return own
                check(own.owner == id)
            }
            val pending = read(pendingKey)
            check(own == null || own == pending)
            if (pending != null) check(read(REQUEST + pending.owner) == pending)
            return pending
        }

        /** A previously submitted call can no longer be simulated against the sender's current balance. */
        suspend fun retained(): Recovery? = withContext(Dispatchers.IO) {
            synchronized(this@WalletConnectBroadcastJournal) {
                current()?.let { Recovery(it.hash, it.accepted && it.owner == id) }
            }
        }

        /** A preview of a retained payment is lookup-only, even if another screen resolves it first. */
        // Every branch is one recovery outcome; splitting them would hide the order they are checked in.
        @Suppress("CyclomaticComplexMethod")
        suspend fun recover(expectedHash: String? = null): String? = withContext(Dispatchers.IO) {
            val previous = synchronized(this@WalletConnectBroadcastJournal) {
                val record = current()
                if (expectedHash != null && expectedHash != record?.hash) throw EvmBroadcastUnknown(expectedHash)
                if (record == null) return@withContext null
                if (record.replaced) throw ReplacedEvmSubmission(record.hash)
                if (record.unverified) throw EvmSendUnverified(record.hash, record.owner == id)
                if (record.accepted) {
                    if (record.owner != id) {
                        if (read(requestKey) == null) {
                            persist(mapOf(requestKey to record.copy(content = content).encode()), emptySet())
                        }
                        throw PreviousEvmSubmission(record.hash)
                    }
                    return@withContext record.hash
                }
                record
            }

            val nonce = retainedNonce(previous)
            val gapIsOver = evmNonceGapIsOver(retainedTime(previous), phoneMillis())
            var replaced = false
            var unverified = false
            val found = try {
                val node = pool.awaitTransactionNode(chainId)?.first ?: throw EvmBroadcastUnknown(previous.hash)
                val known = node.hasEvmTransaction(chainId, previous.hash)
                if (!known) {
                    replaced = nonce != null && node.provesCancellation(nonce, previous.hash)
                    unverified = !replaced &&
                        node.leavesEvmTransactionUnknown(chainId, sender, nonce, previous.hash, gapIsOver, receiptRetryMillis)
                }
                known
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            ensureActive()
            if (replaced) {
                close(previous, nonce, previous.copy(replaced = true))
                throw ReplacedEvmSubmission(previous.hash)
            }
            if (unverified) {
                // The payment holds the same call until the user saw that nothing tells whether it landed.
                ShownSubmissions.whenOutcomeShown(previous.hash) { close(previous, nonce, previous.copy(unverified = true)) }
                throw EvmSendUnverified(previous.hash, previous.owner == id)
            }
            if (!found) throw EvmBroadcastUnknown(previous.hash)
            finish(previous, accepted = true)
            if (previous.owner != id) throw PreviousEvmSubmission(previous.hash)
            previous.hash
        }

        // No proof when the network cannot give one, for example because it names no finalized block.
        private suspend fun Web3j.provesCancellation(nonce: BigInteger, hash: String): Boolean = try {
            provesEvmCancellation(chainId, sender, nonce, hash)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }

        // Preserve the v1 record format for older installations. Missing or corrupt nonce metadata permits an exact hash
        // lookup and the message that nothing is known, never a replacement-based release.
        private fun nonceKey(record: Record) = "$pendingKey.nonce.${record.hash}"

        // When the transaction was signed. A missing or corrupt time is that of an earlier version: long ago.
        private fun timeKey(record: Record) = "$pendingKey.time.${record.hash}"

        private fun retainedNonce(record: Record): BigInteger? =
            retainedNumber(nonceKey(record), record)?.takeIf { it < EXHAUSTED_NONCE }

        private fun retainedTime(record: Record): Long? =
            retainedNumber(timeKey(record), record)?.takeIf { it.bitLength() < Long.SIZE_BITS }?.toLong()

        // Bound to its key and its request: a number that belongs to another attempt is none.
        private fun numberValue(
            key: String,
            owner: String,
            number: BigInteger
        ) = "$number " + digest(key, owner, number.toString())

        private fun retainedNumber(key: String, record: Record): BigInteger? {
            val encoded = preferences.getString(key) ?: return null
            val digits = encoded.substringBefore(' ')
            if (digits.length !in 1..MAX_DIGITS) return null
            val number = digits.toBigIntegerOrNull() ?: return null
            return number.takeIf { it.signum() >= 0 && encoded == numberValue(key, record.owner, it) }
        }

        // The same call may be reviewed again as a new request, and only as that.
        private fun close(
            previous: Record,
            nonce: BigInteger?,
            closed: Record
        ) = synchronized(this@WalletConnectBroadcastJournal) {
            // The lookup may have raced with another resolution. Only this exact pending attempt
            // can be released. Both original and lookup-only IDs must survive relay failure.
            val ownerKey = REQUEST + previous.owner
            check(read(pendingKey) == previous && read(ownerKey) == previous && retainedNonce(previous) == nonce)
            val updates = mutableMapOf(ownerKey to closed.encode())
            if (id != previous.owner) {
                check(read(requestKey) == null)
                updates[requestKey] = closed.copy(content = content).encode()
            }
            persist(updates, setOf(pendingKey, nonceKey(previous), timeKey(previous)))
        }

        /** Recheck even for a cached signature whose first connection failed before submission. */
        fun reserve(hash: String, signedNonce: BigInteger? = null) = synchronized(this@WalletConnectBroadcastJournal) {
            read(requestKey)?.let { throw EvmBroadcastUnknown(it.hash) }
            read(pendingKey)?.let { throw EvmBroadcastUnknown(it.hash) }
            require(HASH.matches(hash))
            val record = Record(id, content, hash, false)
            val updates = mutableMapOf(requestKey to record.encode(), pendingKey to record.encode())
            val key = nonceKey(record)
            if (signedNonce != null) {
                require(signedNonce.signum() >= 0 && signedNonce < EXHAUSTED_NONCE)
                updates[key] = numberValue(key, id, signedNonce)
            }
            updates[timeKey(record)] = numberValue(timeKey(record), id, phoneMillis().toBigInteger())
            persist(updates, if (signedNonce == null) setOf(key) else emptySet())
        }

        fun complete(hash: String, accepted: Boolean) = finish(Record(id, content, hash, false), accepted)

        /** Keep the request binding permanently. Release the payment only for its exact relay acknowledgement. */
        fun delivered(hash: String) = synchronized(this@WalletConnectBroadcastJournal) {
            val own = read(requestKey) ?: return@synchronized
            val pending = read(pendingKey) ?: return@synchronized
            val ownAcknowledged = own.accepted && own.content == content && own.hash == hash
            val pendingMatches = pending.accepted && pending.owner == own.owner && pending.hash == hash
            if (ownAcknowledged && pendingMatches) {
                persist(emptyMap(), setOf(pendingKey))
            }
        }

        private fun finish(record: Record, accepted: Boolean) = synchronized(this@WalletConnectBroadcastJournal) {
            val ownerKey = REQUEST + record.owner
            if (accepted && read(ownerKey) == record.copy(accepted = true)) return@synchronized
            check(read(pendingKey) == record && read(ownerKey) == record)
            if (accepted) {
                // The node knows the transaction. A reconnect may still need the relay reply.
                val confirmed = record.copy(accepted = true).encode()
                val saved = mutableMapOf(ownerKey to confirmed, pendingKey to confirmed)
                if (id != record.owner) {
                    // A lost rejection reply must not turn the same replacement request into a fresh send.
                    check(read(requestKey) == null)
                    saved[requestKey] = record.copy(content = content, accepted = true).encode()
                }
                persist(saved, setOf(nonceKey(record), timeKey(record)))
            } else {
                persist(emptyMap(), setOf(pendingKey, ownerKey, nonceKey(record), timeKey(record)))
            }
        }
    }

    private data class Record(
        val owner: String,
        val content: String,
        val hash: String,
        val accepted: Boolean,
        val replaced: Boolean = false,
        /** Nothing tells what became of it, and the user was told so. */
        val unverified: Boolean = false
    ) {
        fun encode(): String {
            val state = when {
                unverified -> "3"
                replaced -> "2"
                accepted -> "1"
                else -> "0"
            }
            return listOf(owner, content, hash, state).joinToString(" ")
        }
    }

    private fun read(key: String): Record? {
        check(!unavailable)
        val value = preferences.getString(key) ?: return null
        val match = checkNotNull(RECORD.matchEntire(value))
        val (owner, content, hash) = match.destructured
        val state = match.groupValues.last()
        return Record(owner, content, hash, state == "1", state == "2", state == "3")
    }

    private fun persist(put: Map<String, String>, remove: Set<String>) {
        val saved = try {
            preferences.replaceStringsDurably(put, remove) &&
                put.all { (key, value) -> preferences.getString(key) == value } &&
                remove.all { preferences.getString(it) == null }
        } catch (_: Exception) {
            false
        }
        // A failed SharedPreferences commit can nevertheless have changed the in-memory view.
        if (!saved) {
            unavailable = true
            error("Transaction status could not be saved")
        }
    }

    private companion object {
        const val PENDING = "wc.evm.pending.v1."
        const val REQUEST = "wc.evm.request.v1."
        val EXHAUSTED_NONCE: BigInteger = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE

        // 2^64 - 1 has 20 decimal digits.
        const val MAX_DIGITS = 20
        val HASH = Regex("0x[0-9a-f]{64}")
        val RECORD = Regex("([0-9a-f]{64}) ([0-9a-f]{64}) (0x[0-9a-f]{64}) ([0123])")

        fun digest(vararg fields: String): String {
            val sha = MessageDigest.getInstance("SHA-256")
            fields.forEach { field ->
                val bytes = field.encodeToByteArray()
                sha.update((bytes.size.toString() + ":").encodeToByteArray())
                sha.update(bytes)
            }
            return Numeric.toHexStringNoPrefix(sha.digest())
        }
    }
}
