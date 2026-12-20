package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger

/** The unresolved plain transfer of a sender on a network, as the send gate sees it. */
data class SubstratePendingSend(
    val transactionHash: String,
    /** The nonce it was signed with; null for a record kept before nonces were. */
    val nonce: BigInteger?,
    /** The last block that can include it; null when its validity window is unknown. */
    val lastValidBlock: BigInteger?,
    /** A node accepted it, and the user was told it was sent. */
    val acknowledged: Boolean
)

/** Read in this order: the finalized head, then the sender's nonce in that block's state. */
sealed interface SubstrateGateLookup {
    data class Read(val finalizedHead: BigInteger, val accountNonce: BigInteger) : SubstrateGateLookup
    data object Failed : SubstrateGateLookup
}

/**
 * Decides a new plain transfer while [record] may be unresolved:
 * - no record, or one a node acknowledged: send (the acknowledged record is dropped);
 * - a lookup failure, or a record without its nonce: refuse and keep it;
 * - the finalized nonce passed the recorded one: it was included or replaced, so report it once, clear, and stop;
 * - otherwise, once the finalized head reached its last valid block it can never be included: clear and send;
 * - otherwise refuse.
 */
fun decideSubstrateSend(record: SubstratePendingSend?, lookup: SubstrateGateLookup?): SendGateDecision {
    if (record == null) return SendGateDecision.SEND
    if (record.acknowledged) return SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    val read = lookup as? SubstrateGateLookup.Read ?: return SendGateDecision.REFUSE
    val nonce = record.nonce ?: return SendGateDecision.REFUSE
    if (read.accountNonce > nonce) {
        return SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = record.transactionHash)
    }
    val lastValid = record.lastValidBlock ?: return SendGateDecision.REFUSE
    if (read.finalizedHead >= lastValid) return SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    return SendGateDecision.REFUSE
}
