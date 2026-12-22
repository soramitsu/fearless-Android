package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import jp.co.soramitsu.common.submission.SendGateDecision

/**
 * The one unresolved EVM send of a sender on a network, whatever sent it: the wallet, an NFT transfer or a
 * WalletConnect request. [hashes] are every transaction signed with [nonce] for it: the copies of [intent] and, once
 * the user cancelled, the [cancel]. At most one of them can land.
 */
data class EvmPendingSend(
    val intent: String,
    val nonce: BigInteger,
    val hashes: List<String>,
    /** The wallet asset whose payment this is, so its status record clears with it; null for NFT and dApp sends. */
    val assetId: String? = null,
    /**
     * The cancel among [hashes]: a 0-value transaction from the sender to itself with empty data, signed with [nonce].
     * Null while the send was not cancelled. There is at most one; a new cancel replaces it.
     */
    val cancel: String? = null
) {
    /** The copies of the payment itself: every recorded transaction but the cancel. */
    val copies: List<String> get() = hashes.filter { it != cancel }
}

/** The receipt of one recorded copy. */
enum class EvmReceipt { SUCCEEDED, REVERTED, NONE }

/** What a node said, read in this order: the sender's latest nonce, then the receipt of each recorded copy. */
sealed interface EvmGateLookup {
    data class Read(val latestNonce: BigInteger, val receipts: List<EvmReceipt>) : EvmGateLookup
    data object Failed : EvmGateLookup
}

/**
 * Decides a new EVM send of [intent] while [record] may be unresolved:
 * - no record: send;
 * - a lookup failure: refuse and keep the record;
 * - a copy of the payment succeeded: it went through, so report it once, clear, and stop this send;
 * - the cancel succeeded: the payment was cancelled, so report that once, clear, and stop this send;
 * - a recorded transaction reverted: it used the nonce and paid nothing, so clear and send;
 * - the latest nonce passed the recorded one and no recorded transaction has a receipt: none can land any more, but
 *   that proves nothing about whether one did. Another server can lag behind, and nodes prune old receipts. Report it
 *   once as unverified, clear, and stop this send, also when it is the same payment;
 * - otherwise the record is unresolved: the same intent is signed again with the recorded nonce, so at most one
 *   copy lands, until it was signed [EVM_MAX_COPIES] times or cancelled; any other send is refused.
 * The nonce is read before the receipts: a copy included between the two reads still shows its receipt.
 */
fun decideEvmSend(record: EvmPendingSend?, intent: String, lookup: EvmGateLookup?): SendGateDecision {
    if (record == null) return SendGateDecision.SEND
    val read = lookup as? EvmGateLookup.Read ?: return SendGateDecision.REFUSE
    if (read.receipts.size != record.hashes.size) return SendGateDecision.REFUSE
    settledEvmSend(record, read)?.let { return it }
    // After a cancel the user no longer wants the payment: it is not signed again, even unchanged.
    if (record.cancel != null || record.intent != intent || record.copies.size >= EVM_MAX_COPIES) {
        return SendGateDecision.REFUSE
    }
    return SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = record.nonce)
}

/** What the receipts and the latest nonce settle, or null while one of the recorded transactions can still land. */
private fun settledEvmSend(record: EvmPendingSend, read: EvmGateLookup.Read): SendGateDecision? {
    val succeeded = record.hashes.zip(read.receipts).filter { it.second == EvmReceipt.SUCCEEDED }.map { it.first }
    succeeded.firstOrNull { it != record.cancel }?.let { hash ->
        return SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = hash)
    }
    record.cancel?.takeIf { it in succeeded }?.let { hash ->
        return SendGateDecision(SendGateDecision.Action.CANCELLED, clear = true, hash = hash)
    }
    if (EvmReceipt.REVERTED in read.receipts) return SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    if (read.latestNonce > record.nonce) {
        return SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = record.copies.last())
    }
    return null
}

/** A payment re-signed this many times stays as it is until one copy settles. A cancel does not count. */
const val EVM_MAX_COPIES = 8

/** What the user's cancel of a sender's unresolved EVM send may do. [clear] says whether the record is dropped. */
data class EvmCancelDecision(
    val action: Action,
    val clear: Boolean = false,
    /**
     * The copy that went through for [Action.ALREADY_SENT], the included cancel for [Action.CANCELLED], the last copy
     * for [Action.OUTCOME_UNKNOWN].
     */
    val hash: String? = null,
    /** For [Action.CANCEL]: the nonce the cancel is signed with, the recorded one. */
    val nonce: BigInteger? = null
) {
    enum class Action {
        /** Sign the cancel with [nonce]: a copy of the payment can still land, so the cancel competes with it. */
        CANCEL,

        /** The recorded send reverted, or none was recorded: nothing is signed. */
        NOTHING_TO_CANCEL,

        /** The network could not be asked: nothing is signed and the record stays. */
        REFUSE,

        /** The payment went through ([hash]): it is reported once and nothing is signed. */
        ALREADY_SENT,

        /** Nothing recorded can land any more, and nothing tells whether [hash] did: reported once, nothing is signed. */
        OUTCOME_UNKNOWN,

        /** An earlier cancel was included ([hash]): the payment was cancelled; reported once, nothing is signed. */
        CANCELLED
    }
}

/**
 * Decides the user's cancel of [record] from the same lookup as [decideEvmSend]: without a record, or once a recorded
 * transaction reverted, there is nothing to cancel; a copy or a cancel that was included, or a nonce that was used with
 * no receipt to tell by what, is reported once; a lookup failure refuses. Otherwise the cancel is signed with the
 * recorded nonce. It is not bounded by [EVM_MAX_COPIES]: a record holds at most one cancel, and a later one replaces it
 * with higher fees ([evmCancelFees]).
 */
fun decideEvmCancel(record: EvmPendingSend?, lookup: EvmGateLookup?): EvmCancelDecision {
    if (record == null) return EvmCancelDecision(EvmCancelDecision.Action.NOTHING_TO_CANCEL)
    val read = lookup as? EvmGateLookup.Read ?: return EvmCancelDecision(EvmCancelDecision.Action.REFUSE)
    if (read.receipts.size != record.hashes.size) return EvmCancelDecision(EvmCancelDecision.Action.REFUSE)
    val settled = settledEvmSend(record, read) ?: return EvmCancelDecision(EvmCancelDecision.Action.CANCEL, nonce = record.nonce)
    return when (settled.action) {
        SendGateDecision.Action.ALREADY_SENT -> EvmCancelDecision(EvmCancelDecision.Action.ALREADY_SENT, clear = true, hash = settled.hash)
        SendGateDecision.Action.CANCELLED -> EvmCancelDecision(EvmCancelDecision.Action.CANCELLED, clear = true, hash = settled.hash)
        SendGateDecision.Action.OUTCOME_UNKNOWN ->
            EvmCancelDecision(EvmCancelDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = settled.hash)
        else -> EvmCancelDecision(EvmCancelDecision.Action.NOTHING_TO_CANCEL, clear = true)
    }
}

/** Per-gas fees of an EVM transaction: an EIP-1559 cap and tip, or a legacy gas price ([tip] null). */
data class EvmFees(val maxFee: BigInteger, val tip: BigInteger?)

/** At least 10% above [price], rounded up: what a node asks of a transaction replacing one with the same nonce. */
fun bumpedEvmFee(price: BigInteger): BigInteger = (price * BigInteger.valueOf(11) + BigInteger.valueOf(9)) / BigInteger.TEN

/**
 * The fees of a cancel. Each is at least the current [estimate], and, when the node still knows recorded transactions
 * ([known]), at least 10% above the highest of them, rounded up, so that a node takes the cancel as their replacement.
 * A legacy price counts as both cap and tip. The cancel is legacy when the estimate is.
 */
fun evmCancelFees(known: List<EvmFees>, estimate: EvmFees): EvmFees {
    val knownCap = known.maxOfOrNull { it.maxFee }?.let(::bumpedEvmFee)
    val knownTip = known.maxOfOrNull { it.tip ?: it.maxFee }?.let(::bumpedEvmFee)
    if (estimate.tip == null) return EvmFees(listOfNotNull(estimate.maxFee, knownCap, knownTip).max(), null)
    val tip = listOfNotNull(estimate.tip, knownTip).max()
    return EvmFees(listOfNotNull(estimate.maxFee, knownCap, tip).max(), tip)
}

/** The least gas of a cancel, a plain transfer of nothing to the sender itself, on a network that counts only execution. */
val EVM_CANCEL_MIN_GAS: BigInteger = BigInteger.valueOf(21_000)

/**
 * The gas limit of a cancel from the node's [estimate] for it: [EVM_CANCEL_MIN_GAS] when the estimate is no more, else
 * 20% above the estimate, rounded up. A rollup that counts its L1 data in gas (Arbitrum, for one) refuses a cancel
 * with a fixed 21000, so the hold could never be cleared there.
 */
fun evmCancelGasLimit(estimate: BigInteger): BigInteger =
    if (estimate <= EVM_CANCEL_MIN_GAS) EVM_CANCEL_MIN_GAS else (estimate * BigInteger.valueOf(12) + BigInteger.valueOf(9)) / BigInteger.TEN
