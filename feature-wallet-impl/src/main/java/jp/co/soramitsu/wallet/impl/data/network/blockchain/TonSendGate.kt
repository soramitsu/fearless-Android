package jp.co.soramitsu.wallet.impl.data.network.blockchain

import jp.co.soramitsu.common.submission.SendGateDecision


/**
 * The last external message of a TON wallet, kept from before it is handed to a node. A V4R2 wallet processes at
 * most one message per seqno, and none after [validUntil].
 */
data class TonPendingSend(
    val intent: String,
    val boc: String,
    val hash: String,
    val seqno: Int,
    val validUntil: Long,
    /** A node took the message, and a screen showed the user that it was sent. */
    val accepted: Boolean
)

/** The wallet's seqno, read after the clock. */
sealed interface TonSeqnoLookup {
    data class Read(val seqno: Int) : TonSeqnoLookup
    data object Failed : TonSeqnoLookup
}

/**
 * Decides a new TON message of [intent] at [now] (seconds) while [record] may be unresolved:
 * - no record: send;
 * - the wallet's seqno moved past the recorded one: the message was processed, or another took its seqno, so it can
 *   never be processed any more; an accepted record is cleared and this send goes on, an unaccepted one is reported,
 *   cleared once a screen showed that, and this send stops;
 * - until [TON_EXPIRY_MARGIN_SECONDS] after [TonPendingSend.validUntil] (clocks differ) only the same message goes
 *   out again, whatever the lookup said; any other send is refused;
 * - afterwards a lookup failure refuses; an unchanged seqno means the message can never be processed: clear and send;
 * - a seqno below the recorded one refuses.
 */
fun decideTonSend(record: TonPendingSend?, intent: String, now: Long, lookup: TonSeqnoLookup?): SendGateDecision {
    if (record == null) return SendGateDecision.SEND
    val read = lookup as? TonSeqnoLookup.Read
    if (read != null && read.seqno > record.seqno) {
        return if (record.accepted) {
            SendGateDecision(SendGateDecision.Action.SEND, clear = true)
        } else {
            SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = record.hash)
        }
    }
    if (now <= record.validUntil + TON_EXPIRY_MARGIN_SECONDS) {
        return if (record.intent == intent) SendGateDecision(SendGateDecision.Action.RESEND_SAME) else SendGateDecision.REFUSE
    }
    if (read == null || read.seqno < record.seqno) return SendGateDecision.REFUSE
    return SendGateDecision(SendGateDecision.Action.SEND, clear = true)
}

/** How long after its valid_until a message still counts as live, for a clock that differs from the network's. */
const val TON_EXPIRY_MARGIN_SECONDS = 60L
