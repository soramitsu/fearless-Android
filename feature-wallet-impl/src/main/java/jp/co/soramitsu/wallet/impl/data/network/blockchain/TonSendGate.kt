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
    /** The phone's clock (seconds) when the message was kept; null in a record that an earlier version wrote. */
    val recordedAt: Long? = null,
    /** A node took the message, and a screen showed the user that it was sent. */
    val seen: Boolean = false
)

/** The wallet's seqno, read after the clocks. */
sealed interface TonSeqnoLookup {
    data class Read(val seqno: Int) : TonSeqnoLookup
    data object Failed : TonSeqnoLookup
}

/**
 * Decides a new TON message of [intent] while [record] may be unresolved. [now] is the clock its expiry is compared
 * with, [phone] the phone's own clock, which the record's time was taken from (all in seconds):
 * - no record: send;
 * - the wallet's seqno moved past the recorded one: the message was processed, or another took its seqno, so it can
 *   never be processed any more. The user saw that it was sent: clear and send. Otherwise it is reported, cleared once a
 *   screen showed that, and this send stops;
 * - while the record holds ([holds]) only the same message goes out again, whatever the lookup said; any other send is
 *   refused;
 * - afterwards a lookup failure refuses;
 * - a seqno that is not higher then proves nothing: a node that lags behind says the same of a message that was
 *   processed, and a wallet whose account was deleted, as a "send all" of another app can do, counts from 0 again. A
 *   message the user saw as sent stops nothing. Any other is reported once as unverified and cleared once that was seen.
 *   The next message is signed with that very seqno, so if the node was behind it costs a refused message.
 */
fun decideTonSend(record: TonPendingSend?, intent: String, now: Long, phone: Long, lookup: TonSeqnoLookup?): SendGateDecision {
    if (record == null) return SendGateDecision.SEND
    val seqno = (lookup as? TonSeqnoLookup.Read)?.seqno
    val processed = seqno != null && seqno > record.seqno
    return when {
        processed && !record.seen -> SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = record.hash)
        processed -> SendGateDecision(SendGateDecision.Action.SEND, clear = true)
        record.holds(now, phone) ->
            if (record.intent == intent) SendGateDecision(SendGateDecision.Action.RESEND_SAME) else SendGateDecision.REFUSE
        seqno == null -> SendGateDecision.REFUSE
        record.seen -> SendGateDecision(SendGateDecision.Action.SEND, clear = true)
        else -> SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = record.hash)
    }
}

/**
 * Until [TON_EXPIRY_MARGIN_SECONDS] after [TonPendingSend.validUntil], but never longer than [TON_LONGEST_HOLD_SECONDS]
 * after the message was kept, and not at all when the phone's clock was set to before that. A record without that time
 * holds unless its expiry is further ahead than a hold can last: only a website, or a clock that was wrong, chose it.
 */
private fun TonPendingSend.holds(now: Long, phone: Long): Boolean = now <= validUntil + TON_EXPIRY_MARGIN_SECONDS &&
    if (recordedAt != null) phone in recordedAt..recordedAt + TON_LONGEST_HOLD_SECONDS else validUntil <= now + TON_LONGEST_HOLD_SECONDS

/** How long after its valid_until a message still counts as live, for a clock that differs from the network's. */
const val TON_EXPIRY_MARGIN_SECONDS = 60L

/** The longest time a message may be valid for, five minutes, and [TON_EXPIRY_MARGIN_SECONDS]. */
const val TON_LONGEST_HOLD_SECONDS = 360L
