package jp.co.soramitsu.common.submission

import java.math.BigInteger

/** An unresolved extrinsic of an account on a network, of any kind, as the gate sees it. */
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
 * Decides a new extrinsic of the account while [record] may be unresolved:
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

/** What the unresolved extrinsics of an account together allow. [settled] are the positions of the records it drops. */
data class AccountSubmissionDecision(
    val action: SendGateDecision.Action,
    val settled: Set<Int> = emptySet(),
    /** The earlier extrinsic, for [SendGateDecision.Action.ALREADY_SENT]. */
    val hash: String? = null
)

/**
 * Decides a new extrinsic of an account while each of [records] may be unresolved, whatever kind of operation it is.
 * There is normally at most one; records an earlier version kept per wallet or per feature can add more:
 * - any of them still unresolved: refuse, and drop nothing;
 * - one whose nonce was used: report it once and stop. It is dropped with those that can never land; another one with
 *   a used nonce stays, so that each is reported;
 * - otherwise drop them all and send.
 */
fun decideAccountSubmission(records: List<SubstratePendingSend>, lookup: SubstrateGateLookup?): AccountSubmissionDecision {
    val decisions = records.map { decideSubstrateSend(it, lookup) }
    if (decisions.any { it.action == SendGateDecision.Action.REFUSE }) return AccountSubmissionDecision(SendGateDecision.Action.REFUSE)
    val dead = decisions.indices.filterTo(mutableSetOf()) { decisions[it].action == SendGateDecision.Action.SEND }
    val sent = decisions.indexOfFirst { it.action == SendGateDecision.Action.ALREADY_SENT }
    return if (sent < 0) {
        AccountSubmissionDecision(SendGateDecision.Action.SEND, dead)
    } else {
        AccountSubmissionDecision(SendGateDecision.Action.ALREADY_SENT, dead + sent, decisions[sent].hash)
    }
}
