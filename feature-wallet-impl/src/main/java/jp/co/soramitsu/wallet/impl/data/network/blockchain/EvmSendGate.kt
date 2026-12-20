package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger

/**
 * The one unresolved EVM send of a sender on a network, whatever sent it: the wallet, an NFT transfer or a
 * WalletConnect request. [hashes] are every copy signed with [nonce] for [intent]: at most one of them can land.
 */
data class EvmPendingSend(
    val intent: String,
    val nonce: BigInteger,
    val hashes: List<String>,
    /** The wallet asset whose payment this is, so its status record clears with it; null for NFT and dApp sends. */
    val assetId: String? = null
)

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
 * - a copy succeeded: it went through, so report it once, clear, and stop this send;
 * - a copy reverted, or the latest nonce passed the recorded one: no copy can land any more, so clear and send;
 * - otherwise the record is unresolved: the same intent is signed again with the recorded nonce, so at most one
 *   copy lands; any other send is refused.
 * The nonce is read before the receipts: a copy included between the two reads still shows its receipt.
 */
fun decideEvmSend(record: EvmPendingSend?, intent: String, lookup: EvmGateLookup?): SendGateDecision {
    if (record == null) return SendGateDecision.SEND
    val read = lookup as? EvmGateLookup.Read ?: return SendGateDecision.REFUSE
    if (read.receipts.size != record.hashes.size) return SendGateDecision.REFUSE
    record.hashes.zip(read.receipts).firstOrNull { it.second == EvmReceipt.SUCCEEDED }?.let { (hash, _) ->
        return SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = hash)
    }
    if (EvmReceipt.REVERTED in read.receipts || read.latestNonce > record.nonce) {
        return SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    }
    if (record.intent != intent || record.hashes.size >= EVM_MAX_COPIES) return SendGateDecision.REFUSE
    return SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = record.nonce)
}

/** A payment re-signed this many times stays as it is until one copy settles. */
const val EVM_MAX_COPIES = 8
