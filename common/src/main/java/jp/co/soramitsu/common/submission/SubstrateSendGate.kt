package jp.co.soramitsu.common.submission

import java.math.BigInteger

/** An unresolved extrinsic of an account on a network, of any kind, as the gate sees it. */
data class SubstratePendingSend(
    val transactionHash: String,
    /** The nonce it was signed with; null for a record kept before nonces were. */
    val nonce: BigInteger?,
    /** The last block that can include it, or for one [withoutEra] the last one it is waited for. Null: never known. */
    val lastValidBlock: BigInteger?,
    /** A node accepted it, and the user was told it was sent. */
    val acknowledged: Boolean,
    /** As [acknowledged], but its record holds the account until it is settled. That stops no other extrinsic then. */
    val toldSent: Boolean = false,
    /** Signed without a mortal era: no block proves that it can never be included. */
    val withoutEra: Boolean = false,
    /** Its exact bytes were found in a finalized block. */
    val included: Boolean = false
)

/** Read in this order: the finalized head, then the sender's nonce in that block's state. */
sealed interface SubstrateGateLookup {
    data class Read(val finalizedHead: BigInteger, val accountNonce: BigInteger) : SubstrateGateLookup
    data object Failed : SubstrateGateLookup
}

/**
 * Decides a new extrinsic of the account while [record] may be unresolved:
 * - no record, or one a node acknowledged: send (the acknowledged record is dropped);
 * - a lookup failure: refuse and keep it;
 * - found in a finalized block, or the finalized nonce passed the recorded one: it was included or replaced, so report
 *   it once, clear, and stop;
 * - otherwise refuse until the finalized head reached its last valid block. A finalized nonce equal to the recorded one
 *   then proves that it can never be included: clear and send. Nothing tells what became of it without a nonce, without
 *   a mortal era, or when the finalized nonce is 0 or below the recorded one: a payment that takes the balance under
 *   the existential deposit removes the account, and a removed account answers 0. Report that once, clear, and stop, so
 *   that no record holds an account for good. The cost is one extra stop for a first transaction that never landed;
 * - one the user was already told was sent ([SubstratePendingSend.toldSent]) is cleared wherever the others are
 *   reported, and does not stop this extrinsic.
 */
fun decideSubstrateSend(record: SubstratePendingSend?, lookup: SubstrateGateLookup?): SendGateDecision {
    if (record == null) return SendGateDecision.SEND
    if (record.acknowledged) return SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    val read = lookup as? SubstrateGateLookup.Read ?: return SendGateDecision.REFUSE
    val action = when {
        record.included || record.nonce != null && read.accountNonce > record.nonce -> SendGateDecision.Action.ALREADY_SENT
        record.lastValidBlock == null || read.finalizedHead < record.lastValidBlock -> return SendGateDecision.REFUSE
        record.nonce == read.accountNonce && read.accountNonce.signum() > 0 && !record.withoutEra -> SendGateDecision.Action.SEND
        else -> SendGateDecision.Action.OUTCOME_UNKNOWN
    }
    return if (record.toldSent || action == SendGateDecision.Action.SEND) {
        SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    } else {
        SendGateDecision(action, clear = true, hash = record.transactionHash)
    }
}

/**
 * What the unresolved extrinsics of an account together allow. [settled] are the positions of the records it drops now,
 * and [reported] is that of the one the user is told about, which is dropped once a screen showed it.
 */
data class AccountSubmissionDecision(
    val action: SendGateDecision.Action,
    val settled: Set<Int> = emptySet(),
    val reported: Int? = null,
    /** The earlier extrinsic, for [SendGateDecision.Action.ALREADY_SENT] and [SendGateDecision.Action.OUTCOME_UNKNOWN]. */
    val hash: String? = null
)

/**
 * Decides a new extrinsic of an account while each of [records] may be unresolved, whatever kind of operation it is.
 * There is normally at most one; records an earlier version kept per wallet or per feature can add more:
 * - any of them still unresolved: refuse, and drop nothing;
 * - one that went through, or whose outcome nothing can tell any more: report it and stop. Those that need no report
 *   are dropped; another one to report stays, so that each is reported in its turn;
 * - otherwise drop them all and send.
 */
fun decideAccountSubmission(records: List<SubstratePendingSend>, lookup: SubstrateGateLookup?): AccountSubmissionDecision {
    val decisions = records.map { decideSubstrateSend(it, lookup) }
    if (decisions.any { it.action == SendGateDecision.Action.REFUSE }) return AccountSubmissionDecision(SendGateDecision.Action.REFUSE)
    val silent = decisions.indices.filterTo(mutableSetOf()) { decisions[it].action == SendGateDecision.Action.SEND }
    val reported = decisions.indexOfFirst { it.action != SendGateDecision.Action.SEND }
    return if (reported < 0) {
        AccountSubmissionDecision(SendGateDecision.Action.SEND, silent)
    } else {
        AccountSubmissionDecision(decisions[reported].action, silent, reported, decisions[reported].hash)
    }
}
