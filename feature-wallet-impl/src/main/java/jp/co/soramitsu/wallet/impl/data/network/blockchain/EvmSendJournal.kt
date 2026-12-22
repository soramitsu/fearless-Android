package jp.co.soramitsu.wallet.impl.data.network.blockchain

import androidx.annotation.VisibleForTesting
import java.math.BigInteger
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import jp.co.soramitsu.common.data.network.send.WalletSendJournal.Companion.scopeHash
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.SendGateDecision
import jp.co.soramitsu.common.submission.ShownSubmissions
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.coredb.model.OperationLocal
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.utils.Numeric

/**
 * What [EvmSendJournal.record] wrote for one broadcast of [hash], for [EvmSendJournal.refused] to take back. [added]: the
 * copy is new, so no node had it before. [signedAt] is the time the record has since, and [earlier] the one it had.
 */
class EvmRecordedCopy internal constructor(val hash: String, val added: Boolean, internal val signedAt: Long, internal val earlier: Long?)

/**
 * Keeps public transaction hashes, nonces and digests of payment details, never signed bytes.
 * A new fee, nonce, draft ID or address casing must not bypass a previous uncertain submission.
 *
 * Every EVM send of a sender on a network also goes through one gate record ([EvmPendingSend]) from before it is
 * handed to a node until it settles: meanwhile only the same payment may be signed again, with the recorded nonce,
 * and any other send of that sender is refused ([decideEvmSend]). The user can cancel it ([openCancel],
 * [recordCancel], [EvmSendCanceller]): a cancel joins the record and the payment is not signed again.
 *
 * The records of a send that a node accepted, or that was included, stay until a screen showed the user so
 * ([ShownSubmissions]). Until then the sender's next send is decided from the network and reports it.
 */
@Singleton
class EvmSendJournal @Inject constructor(
    private val preferences: Preferences,
    private val pool: EthereumConnectionPool,
    private val operations: OperationDao
) {
    enum class Status(val resolved: Boolean) {
        Unknown(false), Pending(false), Confirmed(true), Failed(true), Replaced(true),

        /** Nothing tells what became of the payment: the user is told once, and it holds nothing after. */
        Unverified(true)
    }

    private val failedWrites = mutableSetOf<String>()

    @VisibleForTesting
    var receiptRetryMillis = EVM_RECEIPT_RETRY_MILLIS

    /** The phone's clock. */
    @VisibleForTesting
    var phoneMillis: () -> Long = System::currentTimeMillis

    private fun key(chainId: String, sender: String, assetId: String): String =
        "evm.pending.v1." + scopeHash(listOf(chainId, sender.lowercase(), assetId.lowercase()).joinToString("\n"))

    private fun gateKey(chainId: String, sender: String): String =
        "evm.gate.v1." + scopeHash(chainId + "\n" + sender.lowercase())

    private fun Transfer.scope() = key(chainAsset.chainId, sender, chainAsset.id)
    private fun Transfer.intent() = scopeHash(recipient.lowercase() + "\n" + amountInPlanks)

    private fun read(key: String): Map<String, String> {
        check(key !in failedWrites)
        val encoded = preferences.getString(key) ?: return emptyMap()
        val lines = encoded.lines()
        val records = lines.associate { line ->
            check(RECORD.matches(line))
            line.substringBefore(' ') to line.substringAfter(' ')
        }
        check(records.size == lines.size)
        return records
    }

    /**
     * A gate record is stored in one of two strict layouts: v1, "intent nonce asset copies", for a record without a
     * cancel (as written before cancels existed), or v2, "v2 intent nonce asset copies cancel", for one with its cancel.
     * The time the payment was last signed is beside it ([timeValue]), so an earlier version still reads the record.
     */
    private fun readGate(key: String): EvmPendingSend? {
        check(key !in failedWrites)
        val encoded = preferences.getString(key) ?: return null
        val fields = (GATE_RECORD_V2.matchEntire(encoded) ?: checkNotNull(GATE_RECORD.matchEntire(encoded))).groupValues.drop(1)
        val (intent, nonce, asset, hashes) = fields
        val cancel = fields.getOrNull(CANCEL_FIELD)
        val copies = hashes.split(',')
        check(copies.size == copies.toSet().size && cancel !in copies)
        return EvmPendingSend(
            intent = intent,
            nonce = nonce.toBigInteger().also { check(it < EXHAUSTED_NONCE) },
            hashes = copies + listOfNotNull(cancel),
            assetId = asset.takeIf { it != NO_ASSET }?.let {
                Numeric.hexStringToByteArray(it).decodeToString(throwOnInvalidSequence = true)
            },
            cancel = cancel,
            signedAt = preferences.getString(timeKey(key))?.let { stored ->
                stored.substringBefore(' ').toLongOrNull()?.takeIf { it > 0 && stored == timeValue(key, encoded, it) }
            }
        )
    }

    private fun timeKey(gate: String) = "$gate.time"

    /** Bound to its record: a time that an earlier version left behind, beside a record of its own, is none. */
    private fun timeValue(gate: String, encoded: String, millis: Long) = "$millis " + scopeHash("${timeKey(gate)} $millis\n$encoded")

    /** The fields that keep [record], or none, under [gate]. */
    private fun gateFields(gate: String, record: EvmPendingSend?): Map<String, String?> {
        val encoded = record?.let(::encodeGate)
        return mapOf(gate to encoded, timeKey(gate) to record?.signedAt?.let { timeValue(gate, checkNotNull(encoded), it) })
    }

    private fun encodeGate(record: EvmPendingSend): String {
        // The copies first, then the cancel: the order the record reads back in.
        check(record.hashes == record.copies + listOfNotNull(record.cancel))
        val asset = record.assetId?.let { Numeric.toHexStringNoPrefix(it.encodeToByteArray()) } ?: NO_ASSET
        val fields = listOf(record.intent, record.nonce.toString(), asset, record.copies.joinToString(","))
        return if (record.cancel == null) {
            fields.joinToString(" ").also { check(GATE_RECORD.matches(it)) }
        } else {
            (listOf(GATE_V2) + fields + record.cancel).joinToString(" ").also { check(GATE_RECORD_V2.matches(it)) }
        }
    }

    private fun encodeRecords(records: Map<String, String>): String? =
        records.takeUnless { it.isEmpty() }?.entries?.joinToString("\n") { it.key + " " + it.value }

    private fun nonceValue(nonceKey: String, nonce: BigInteger) = "$nonce " + scopeHash("$nonceKey $nonce")

    /** One durable write of every field; null removes a key. A failed write blocks its keys until restart. */
    private fun write(fields: Map<String, String?>) {
        if (fields.isEmpty()) return
        val success = try {
            val updates = fields.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()
            preferences.replaceStringsDurably(updates, fields.keys - updates.keys) &&
                fields.all { (k, v) -> preferences.getString(k) == v }
        } catch (_: Exception) {
            false
        }
        if (!success) {
            failedWrites += fields.keys
            error("Could not save the transaction status")
        }
    }

    @Synchronized
    private fun retainedNonce(key: String, hash: String): BigInteger? {
        if (hash !in read(key).values) return null
        val nonceKey = "$key.nonce.$hash"
        val metadata = preferences.getString(nonceKey) ?: return null
        val nonce = metadata.substringBefore(' ').toBigIntegerOrNull() ?: return null
        return nonce.takeIf { it.signum() >= 0 && it < EXHAUSTED_NONCE && metadata == nonceValue(nonceKey, it) }
    }

    /** Another draft for the same transfer must check this hash before signing. */
    @Synchronized
    fun pending(transfer: Transfer): String? = read(transfer.scope())[transfer.intent()]

    /**
     * True when [transfer] is the payment of the sender's unresolved send, so that [admit] decides a new review of it:
     * it is signed again with the recorded nonce, reported once it settled, or refused. False for a status record without
     * its nonce, which only [checkStatus] resolves.
     */
    @Synchronized
    fun decidedByGate(transfer: Transfer): Boolean {
        val hash = pending(transfer) ?: return false
        val record = readGate(gateKey(transfer.chainAsset.chainId, transfer.sender)) ?: beforeTheGate(transfer) ?: return false
        return record.intent == intentOf(transfer) && hash in record.copies
    }

    /** What the gate would have recorded of [transfer], which a version before the gate sent, or null without its nonce. */
    private fun beforeTheGate(transfer: Transfer): EvmPendingSend? {
        val key = transfer.scope()
        val hash = read(key)[transfer.intent()] ?: return null
        return retainedNonce(key, hash)?.let { EvmPendingSend(intentOf(transfer), it, listOf(hash), transfer.chainAsset.id) }
    }

    /** Status checks stay accessible from the asset even if the original balance is now spent. */
    @Synchronized
    fun hashes(chainId: String, sender: String, assetId: String): List<String> =
        read(key(chainId, sender, assetId)).values.toList()

    /** The gate identity of a wallet payment: its network, asset, recipient and amount. */
    fun intentOf(transfer: Transfer): String = intentOf(
        WALLET, transfer.chainAsset.chainId, transfer.chainAsset.id.lowercase(), transfer.recipient.lowercase(),
        transfer.amountInPlanks.toString()
    )

    /**
     * Decides whether [intent] may be signed now for [sender] on [chainId] ([decideEvmSend]). With a record, a node
     * is asked for the sender's latest nonce and then for the receipt of each recorded copy. A record the decision
     * resolves is dropped here with its wallet status records, or once a screen showed that the send went through or
     * cannot be verified; its history rows are closed when the network said how it ended.
     */
    suspend fun admit(chainId: String, sender: String, intent: String): SendGateDecision = withContext(Dispatchers.IO) {
        ShownSubmissions.settleShown()
        val record = synchronized(this@EvmSendJournal) { readGate(gateKey(chainId, sender)) }
            ?: return@withContext SendGateDecision.SEND
        val decision = decideEvmSend(record, intent, lookup(chainId, sender, record), phoneMillis())
        currentCoroutineContext().ensureActive()
        if (!decision.clear) return@withContext decision
        val wentThrough = decision.hash.takeIf { decision.action == SendGateDecision.Action.ALREADY_SENT }
        val unknown = decision.hash.takeIf { decision.action == SendGateDecision.Action.OUTCOME_UNKNOWN }
        if (!resolve(chainId, sender, record, wentThrough, unknown)) return@withContext SendGateDecision.REFUSE
        decision
    }

    /**
     * [admit] for a payment of the wallet. One that a version before the gate sent, and that is tried again, is the
     * sender's unresolved send from then on: it is signed again with its nonce, cancelled or reported like any other.
     */
    suspend fun admit(transfer: Transfer): SendGateDecision {
        val chainId = transfer.chainAsset.chainId
        withContext(Dispatchers.IO) {
            synchronized(this@EvmSendJournal) {
                val gate = gateKey(chainId, transfer.sender)
                if (readGate(gate) == null) beforeTheGate(transfer)?.let { write(gateFields(gate, it)) }
            }
        }
        return admit(chainId, transfer.sender, intentOf(transfer))
    }

    /**
     * Decides the user's cancel of the sender's unresolved send on [chainId] ([decideEvmCancel]) from the same lookup
     * as [admit], and returns it with the record it was made on. A record the decision resolves is dropped here, as
     * [admit] drops it, and null is returned for it.
     */
    suspend fun openCancel(chainId: String, sender: String): Pair<EvmCancelDecision, EvmPendingSend?> = withContext(Dispatchers.IO) {
        ShownSubmissions.settleShown()
        val record = synchronized(this@EvmSendJournal) { readGate(gateKey(chainId, sender)) }
        val decision = decideEvmCancel(record, record?.let { lookup(chainId, sender, it) }, phoneMillis())
        currentCoroutineContext().ensureActive()
        if (record == null || !decision.clear) return@withContext decision to record
        val wentThrough = decision.hash.takeIf { decision.action == EvmCancelDecision.Action.ALREADY_SENT }
        val unknown = decision.hash.takeIf { decision.action == EvmCancelDecision.Action.OUTCOME_UNKNOWN }
        if (!resolve(chainId, sender, record, wentThrough, unknown)) {
            return@withContext EvmCancelDecision(EvmCancelDecision.Action.REFUSE) to record
        }
        decision to null
    }

    /**
     * Ends [record], which the network settled: drops it, or when a copy [wentThrough] or its outcome is [unknown]
     * registers it to be dropped once a screen showed that. Closes the history rows of its copies, [wentThrough]
     * completed and the others failed, unless the outcome is unknown: then they say nothing the network did not.
     * False, with nothing dropped, when another send changed the record meanwhile: only this exact record is resolved.
     */
    private suspend fun resolve(chainId: String, sender: String, record: EvmPendingSend, wentThrough: String?, unknown: String?): Boolean {
        val reported = wentThrough ?: unknown
        if (reported != null) {
            ShownSubmissions.whenOutcomeShown(reported) { drop(chainId, sender, record) }
        } else if (!drop(chainId, sender, record)) {
            return false
        }
        if (unknown != null) return true
        record.assetId?.let { asset ->
            // A cancel has no history row of its own.
            record.copies.forEach { hash ->
                val status = if (hash == wentThrough) OperationLocal.Status.COMPLETED else OperationLocal.Status.FAILED
                runCatching { closeHistoryRow(chainId, sender, asset, hash, status) }
                    .onFailure { if (it is CancellationException) throw it }
            }
        }
        return true
    }

    /** Drops exactly [record] with its wallet status records. False when it changed. */
    @Synchronized
    private fun drop(chainId: String, sender: String, record: EvmPendingSend): Boolean {
        val key = gateKey(chainId, sender)
        if (readGate(key) != record) return false
        val fields = gateFields(key, null).toMutableMap()
        record.assetId?.let { asset ->
            val scope = key(chainId, sender, asset)
            fields[scope] = encodeRecords(read(scope).filterValues { it !in record.hashes })
            record.hashes.forEach { fields["$scope.nonce.$it"] = null }
        }
        write(fields)
        return true
    }

    /**
     * The nonce, then the receipts. A public endpoint spreads requests over several servers, so before the user is told
     * that nothing is known of the payment the receipts are read again, [EVM_RECEIPT_READS] times in all.
     */
    private suspend fun lookup(chainId: String, sender: String, record: EvmPendingSend): EvmGateLookup = try {
        var read = answered {
            val web3 = node(chainId) ?: return@answered null
            // The nonce first: a copy included after this read still shows its receipt below.
            val latest = web3.ethGetTransactionCount(sender, DefaultBlockParameterName.LATEST).send().resultOrThrow()
            web3.receipts(chainId, sender, record, Numeric.decodeQuantity(latest))
        }
        var reads = 1
        while (leavesEvmSendUnknown(record, read, phoneMillis()) && reads < EVM_RECEIPT_READS) {
            delay(receiptRetryMillis)
            val latest = read.latestNonce
            read = answered { node(chainId)?.receipts(chainId, sender, record, latest) }
            reads++
        }
        read
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        EvmGateLookup.Failed
    }

    private suspend fun answered(read: suspend () -> EvmGateLookup.Read?): EvmGateLookup.Read =
        checkNotNull(withTimeoutOrNull(LOOKUP_TIMEOUT_MS) { read() })

    private suspend fun node(chainId: String): Web3j? = pool.awaitTransactionNode(chainId)?.first?.takeIf { it.isOn(chainId) }

    private fun Web3j.isOn(chainId: String) = Numeric.decodeQuantity(ethChainId().send().resultOrThrow()) == chainId.toBigInteger()

    private fun Web3j.receipts(chainId: String, sender: String, record: EvmPendingSend, latestNonce: BigInteger): EvmGateLookup.Read? {
        val receipts = record.hashes.map { receiptOf(sender, it) ?: return null }
        return EvmGateLookup.Read(latestNonce, receipts).takeIf { isOn(chainId) }
    }

    /** Null when the answer cannot be trusted: a receipt of another transaction or sender, or an unknown status. */
    private fun Web3j.receiptOf(sender: String, hash: String): EvmReceipt? {
        val receipt = ethGetTransactionReceipt(hash).send().resultOrThrow() ?: return EvmReceipt.NONE
        if (!isCanonicalReceipt(receipt, sender, hash)) return null
        return when (receipt.status) {
            "0x1" -> EvmReceipt.SUCCEEDED
            "0x0" -> EvmReceipt.REVERTED
            else -> null
        }
    }

    /** The record after [hash] is signed at [now]: the first copy of a send, or another copy of the recorded one. */
    private fun gateCopy(
        record: EvmPendingSend?,
        intent: String,
        nonce: BigInteger,
        hash: String,
        assetId: String?,
        now: Long
    ): EvmPendingSend {
        if (record == null) return EvmPendingSend(intent, nonce, listOf(hash), assetId, signedAt = now)
        check(record.intent == intent && record.nonce == nonce && record.assetId == assetId)
        // The same bytes are in a node's pool anew, as a new copy is.
        if (hash in record.copies) return record.copy(signedAt = now)
        // A cancelled payment is never signed again.
        check(record.cancel == null && hash !in record.hashes && record.copies.size < EVM_MAX_COPIES)
        return record.copy(hashes = record.hashes + hash, signedAt = now)
    }

    /** The record as it was before [copy] was signed, except for what changed since. */
    private fun EvmPendingSend.without(copy: EvmRecordedCopy): EvmPendingSend = copy(
        hashes = if (copy.added) hashes - copy.hash else hashes,
        signedAt = if (signedAt == copy.signedAt) copy.earlier else signedAt
    )

    /**
     * Records the copy [hash] of a non-wallet send ([intent], see [intentOf]) signed with [nonce], before any node
     * sees it. Fails with [PriorSendUnresolved] while another send of the sender is unresolved.
     *
     * [EvmRecordedCopy.added] is false when [hash] was already recorded: the same bytes went out before and may be in a
     * node's pool, so a refusal of them now does not drop the copy ([refused]).
     */
    @Synchronized
    fun record(chainId: String, sender: String, intent: String, nonce: BigInteger, hash: String): EvmRecordedCopy {
        require(nonce.signum() >= 0 && nonce < EXHAUSTED_NONCE && EVM_HASH.matches(hash))
        val key = gateKey(chainId, sender)
        val record = readGate(key)
        val copy = hash.lowercase()
        requireAdmissible(record, intent, nonce, null, copy)
        val now = phoneMillis()
        write(gateFields(key, gateCopy(record, intent, nonce, copy, null, now)))
        return EvmRecordedCopy(copy, added = record == null || copy !in record.copies, now, record?.signedAt)
    }

    /**
     * After a node took the copy [hash]: resolves the record once a screen showed that the send was sent. With a cancel
     * recorded, an acceptance does not say which of them lands: the record waits for a receipt.
     */
    fun accepted(chainId: String, sender: String, hash: String) =
        ShownSubmissions.whenSentShown(hash) { dropAccepted(chainId, sender, hash.lowercase()) }

    @Synchronized
    private fun dropAccepted(chainId: String, sender: String, copy: String) {
        val key = gateKey(chainId, sender)
        if (readGate(key)?.takeIf { copy in it.copies && it.cancel == null } != null) write(gateFields(key, null))
    }

    /**
     * After a node definitely refused [copy]: takes back what [record] wrote for it. One node's refusal says nothing of
     * bytes that went out before: they may be in another node's pool, so such a copy stays, with its earlier time.
     */
    @Synchronized
    fun refused(chainId: String, sender: String, copy: EvmRecordedCopy) {
        val key = gateKey(chainId, sender)
        val left = readGate(key)?.takeIf { copy.hash in it.copies }?.without(copy) ?: return
        // A record left with only its cancel guards nothing: a cancel moves no funds.
        write(gateFields(key, left.takeIf { it.copies.isNotEmpty() }))
    }

    /**
     * Records the cancel [hash] of [record], signed with its nonce, before any node sees it. It replaces the record's
     * earlier cancel, so a record holds at most one, and it does not count against [EVM_MAX_COPIES]. Fails with
     * [PriorSendUnresolved] when the record changed since the cancel was decided ([openCancel]).
     */
    @Synchronized
    fun recordCancel(chainId: String, sender: String, record: EvmPendingSend, hash: String) {
        require(EVM_HASH.matches(hash))
        val key = gateKey(chainId, sender)
        if (readGate(key) != record) throw PriorSendUnresolved()
        val cancel = hash.lowercase()
        if (cancel == record.cancel) return
        check(cancel !in record.copies)
        write(gateFields(key, record.copy(hashes = record.copies + cancel, cancel = cancel)))
    }

    /** After a node definitely refused the cancel [hash]: the record's cancel is again [previous], the one it replaced. */
    @Synchronized
    fun dropCancel(chainId: String, sender: String, hash: String, previous: String?) {
        val key = gateKey(chainId, sender)
        val record = readGate(key)?.takeIf { it.cancel == hash.lowercase() && previous !in it.copies } ?: return
        write(gateFields(key, record.copy(hashes = record.copies + listOfNotNull(previous), cancel = previous)))
    }

    /**
     * Signs, records and sends a non-wallet send. A definite refusal takes back what was recorded for it ([refused]), an
     * acceptance resolves the record once that was shown ([accepted]), and anything else keeps it: the next send of the
     * sender is decided by [admit].
     */
    fun submitGated(chainId: String, sender: String, intent: String, nonce: BigInteger, node: Web3j, sign: () -> String): String {
        synchronized(this) { requireAdmissible(readGate(gateKey(chainId, sender)), intent, nonce, null, null) }
        val signed = sign()
        val hash = Hash.sha3(signed)
        val copy = record(chainId, sender, intent, nonce, hash)
        val result = try {
            node.broadcastEvmTransaction(chainId, signed)
        } catch (refusal: EthereumRequestError) {
            refused(chainId, sender, copy)
            throw refusal
        }
        accepted(chainId, sender, hash)
        return result
    }

    private fun requireAdmissible(record: EvmPendingSend?, intent: String, nonce: BigInteger, assetId: String?, hash: String?) {
        if (record == null) return
        val known = hash != null && hash in record.copies
        if (record.intent != intent || record.nonce != nonce || record.assetId != assetId ||
            (!known && (record.cancel != null || record.copies.size >= EVM_MAX_COPIES))
        ) {
            throw PriorSendUnresolved()
        }
    }

    /** Atomically test, sign and retain the hash before handing the transaction to the node. */
    internal fun submit(transfer: Transfer, node: Web3j, nonce: BigInteger, sign: () -> String): String {
        require(nonce.signum() >= 0 && nonce < EXHAUSTED_NONCE)
        val key = transfer.scope()
        val intent = transfer.intent()
        val gateIntent = intentOf(transfer)
        val chainId = transfer.chainAsset.chainId
        val gate = gateKey(chainId, transfer.sender)
        val (signed, copy) = synchronized(this) {
            val prior = read(key)
            val record = readGate(gate)
            // Only the recorded payment, signed again with its nonce, may follow an uncertain submission.
            val replacing = prior[intent]?.let { previous ->
                if (record?.intent != gateIntent || record.nonce != nonce || previous !in record.copies) {
                    throw EvmBroadcastUnknown(previous)
                }
                true
            } ?: false
            if (record != null &&
                (record.intent != gateIntent || record.nonce != nonce || record.cancel != null || record.copies.size >= EVM_MAX_COPIES)
            ) {
                throw PriorSendUnresolved()
            }
            val bytes = sign()
            val hash = Hash.sha3(bytes)
            // The recorded payment signed again with the same fees gives the same bytes: they went out before.
            val known = record?.copies?.contains(hash) == true || hash in prior.values
            val now = phoneMillis()
            val fields = gateFields(gate, gateCopy(record, gateIntent, nonce, hash, transfer.chainAsset.id, now)).toMutableMap()
            // The status record keeps the first copy: a check of it also covers the copies signed after it.
            if (!replacing) {
                val nonceKey = "$key.nonce.$hash"
                fields[key] = encodeRecords(prior + (intent to hash))
                fields[nonceKey] = nonceValue(nonceKey, nonce)
            }
            write(fields)
            bytes to EvmRecordedCopy(hash, added = !known, now, record?.signedAt)
        }
        val result = try {
            node.broadcastEvmTransaction(chainId, signed)
        } catch (refusal: EthereumRequestError) {
            takeBack(key, gate, copy)
            throw refusal
        }
        ShownSubmissions.whenSentShown(copy.hash) { release(key, gate, copy.hash) }
        return result
    }

    /** What [refused] does for a payment of the wallet, and its status record goes with a copy that is dropped. */
    @Synchronized
    private fun takeBack(key: String, gate: String, copy: EvmRecordedCopy) {
        val left = readGate(gate)?.takeIf { copy.hash in it.copies }?.without(copy)
        val fields = if (left == null) emptyMap() else gateFields(gate, left.takeIf { it.copies.isNotEmpty() })
        write(if (copy.added) fields + withoutStatus(key, setOf(copy.hash)) else fields)
    }

    /**
     * After a node took [hash], or a [settled] status: drops its gate record with every copy, and their status records.
     * With a cancel recorded, a node that took a copy does not say which of them lands: everything stays until a receipt or
     * a settled status does.
     */
    @Synchronized
    private fun release(key: String, gate: String, hash: String, settled: Boolean = false) {
        val record = readGate(gate)?.takeIf { hash in it.copies }
        if (!settled && record?.cancel != null) return
        val fields = if (record == null) emptyMap() else gateFields(gate, null)
        write(fields + withoutStatus(key, record?.hashes?.toSet() ?: setOf(hash)))
    }

    /** The fields that drop the status records of [hashes] under [key]. */
    private fun withoutStatus(key: String, hashes: Set<String>): Map<String, String?> {
        val (dropped, left) = read(key).entries.partition { it.value in hashes }
        if (dropped.isEmpty()) return emptyMap()
        return dropped.associate { "$key.nonce.${it.value}" to null } + (key to encodeRecords(left.associate { it.toPair() }))
    }

    /**
     * Read only. Never use a missing lookup, nonce advance or timeout as proof of non-execution. The records of a send
     * that failed or was replaced are dropped here, those of a confirmed one, or of one that nothing can tell about any
     * more ([decideEvmSend]), once a screen showed that. A node that still has the transaction ends nothing before that.
     */
    suspend fun checkStatus(chainId: String, sender: String, assetId: String, hash: String): Status = withContext(Dispatchers.IO) {
        require(EVM_HASH.matches(hash))
        val key = key(chainId, sender, assetId)
        val status = try {
            val web3 = pool.awaitTransactionNode(chainId)?.first ?: return@withContext Status.Unknown
            val network = chainId.toBigInteger()
            if (Numeric.decodeQuantity(web3.ethChainId().send().resultOrThrow()) != network) return@withContext Status.Unknown
            val receipt = web3.ethGetTransactionReceipt(hash).send().resultOrThrow()
            val outcome = if (receipt != null) {
                if (!web3.isCanonicalReceipt(receipt, sender, hash)) return@withContext Status.Unknown
                when (receipt.status) {
                    "0x1" -> Status.Confirmed
                    "0x0" -> Status.Failed
                    else -> return@withContext Status.Unknown
                }
            } else {
                val tx = web3.ethGetTransactionByHash(hash).send().resultOrThrow()
                if (tx != null && !hash.equals(tx.hash, true)) return@withContext Status.Unknown
                val record = recorded(chainId, sender, assetId, hash)
                    ?: tx?.nonceRaw?.let { EvmPendingSend("", tx.nonce, listOf(hash), assetId) }
                when {
                    tx != null && (record == null || !evmNonceGapIsOver(record.signedAt, phoneMillis())) -> Status.Pending
                    // Without its nonce there is nothing to compare: only a trace of the transaction itself could tell.
                    record == null ->
                        Status.Unverified.takeIf { web3.leavesEvmTransactionUnknown(chainId, sender, null, hash, true, receiptRetryMillis) }
                    tx == null && web3.provesReplacement(sender, record) -> Status.Replaced
                    // A node that has it can keep it for ever behind an unused nonce: that holds it no longer than a day.
                    else -> settledStatus(chainId, sender, record, hash) ?: Status.Pending.takeIf { tx != null }
                } ?: Status.Unknown
            }
            if (!outcome.resolved) return@withContext outcome
            if (Numeric.decodeQuantity(web3.ethChainId().send().resultOrThrow()) != network) return@withContext Status.Unknown
            currentCoroutineContext().ensureActive()
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withContext Status.Unknown
        }
        if (status != Status.Unverified) {
            closeHistoryRow(
                chainId, sender, assetId, hash,
                if (status == Status.Confirmed) OperationLocal.Status.COMPLETED else OperationLocal.Status.FAILED
            )
        }
        val gate = gateKey(chainId, sender)
        if (status == Status.Confirmed || status == Status.Unverified) {
            ShownSubmissions.whenOutcomeShown(hash) { release(key, gate, hash, settled = true) }
        } else {
            release(key, gate, hash, settled = true)
        }
        status
    }

    /** The gate record that [hash] is a copy of, or what one from before the gate would have held; null without its nonce. */
    @Synchronized
    private fun recorded(chainId: String, sender: String, assetId: String, hash: String): EvmPendingSend? =
        readGate(gateKey(chainId, sender))?.takeIf { hash in it.copies }
            ?: retainedNonce(key(chainId, sender, assetId), hash)?.let { EvmPendingSend("", it, listOf(hash), assetId) }

    /** A copy of the payment that was included is the payment, not a replacement of it. */
    private suspend fun Web3j.provesReplacement(sender: String, record: EvmPendingSend): Boolean = try {
        withTimeoutOrNull(LOOKUP_TIMEOUT_MS) { hasFinalizedReplacement(sender, record.nonce, record.copies) } == true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A network without finalized blocks, for one.
        false
    }

    /** What the next send would learn about [hash], if anything, from the same lookup and by the same rule ([decideEvmSend]). */
    private suspend fun settledStatus(chainId: String, sender: String, record: EvmPendingSend, hash: String): Status? {
        val decision = decideEvmSend(record, record.intent, lookup(chainId, sender, record), phoneMillis())
        return when (decision.action) {
            SendGateDecision.Action.OUTCOME_UNKNOWN -> Status.Unverified
            SendGateDecision.Action.CANCELLED -> Status.Replaced
            SendGateDecision.Action.SEND -> Status.Failed
            // Another copy of the payment is reported by the next send, with its own hash.
            SendGateDecision.Action.ALREADY_SENT -> Status.Confirmed.takeIf { decision.hash == hash }
            SendGateDecision.Action.RESEND_SAME, SendGateDecision.Action.REFUSE -> null
        }
    }

    private suspend fun closeHistoryRow(chainId: String, sender: String, assetId: String, hash: String, status: OperationLocal.Status) {
        operations.getOperation(hash)?.takeIf {
            it.chainId == chainId && it.chainAssetId.equals(assetId, true) && it.address.equals(sender, true) &&
                it.source == OperationLocal.Source.APP && it.status == OperationLocal.Status.PENDING
        }?.let { row -> operations.insert(row.copy(status = status)) }
    }

    companion object {
        // EIP-2681 allows this account nonce, but a transaction may not consume it.
        private val EXHAUSTED_NONCE: BigInteger = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE
        private val RECORD = Regex("[0-9a-f]{64} 0x[0-9a-f]{64}")
        private const val GATE_FIELDS =
            "([0-9a-f]{64}) (0|[1-9][0-9]{0,19}) (-|(?:[0-9a-f]{2}){1,256}) (0x[0-9a-f]{64}(?:,0x[0-9a-f]{64}){0,7})"

        /** A record without a cancel: the layout written before cancels existed, still read and written. */
        private val GATE_RECORD = Regex(GATE_FIELDS)
        private const val GATE_V2 = "v2"

        /** A record with its cancel. */
        private val GATE_RECORD_V2 = Regex("$GATE_V2 $GATE_FIELDS (0x[0-9a-f]{64})")
        private const val CANCEL_FIELD = 4
        private const val NO_ASSET = "-"
        private const val WALLET = "wallet"
        private const val LOOKUP_TIMEOUT_MS = 20_000L

        /** A digest of the fields that make two sends the same payment; no address is kept in the clear. */
        fun intentOf(vararg fields: String): String = MessageDigest.getInstance("SHA-256")
            .digest(fields.joinToString("\n") { "${it.length}:$it" }.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
    }
}
