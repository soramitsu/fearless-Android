package jp.co.soramitsu.common.submission

import java.math.BigInteger
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.resources.ResourceManager

/**
 * What a per-sender send gate allows before anything new is signed. At most one send per sender and network can be
 * unresolved; [clear] says whether this decision ends that record: at once, or for one that is reported
 * ([Action.ALREADY_SENT], [Action.OUTCOME_UNKNOWN]) once a screen showed it ([ShownSubmissions]).
 */
data class SendGateDecision(
    val action: Action,
    val clear: Boolean = false,
    /** The earlier send, for [Action.ALREADY_SENT] and [Action.OUTCOME_UNKNOWN]; the included cancel, for [Action.CANCELLED]. */
    val hash: String? = null,
    /** For an EVM [Action.RESEND_SAME]: the nonce the replacement is signed with. */
    val nonce: BigInteger? = null
) {
    enum class Action {
        /** Sign and send this payment as a new one. */
        SEND,

        /** Only the recorded payment may go out again: the same message, or the same intent with its nonce. */
        RESEND_SAME,

        /** Another payment of the sender is unresolved: nothing is signed or sent. */
        REFUSE,

        /** The earlier payment went through: it is reported until a screen showed it, and this one is not sent. */
        ALREADY_SENT,

        /** EVM only: the user's cancel of the earlier payment was included instead. Reported once; this one is not sent. */
        CANCELLED,

        /** Nothing can tell any more what became of the earlier one. Reported as [ALREADY_SENT] is. */
        OUTCOME_UNKNOWN
    }

    companion object {
        val SEND = SendGateDecision(Action.SEND)
        val REFUSE = SendGateDecision(Action.REFUSE)
    }
}

/**
 * The nonce an EVM send is signed with after [decideEvmSend]: null for a new send, the recorded one to sign the same
 * payment again. Throws when nothing may be signed: [PriorSendWentThrough], [PriorSendUnverified] and
 * [PriorSendCancelled] report the earlier payment once, [PriorSendUnresolved] refuses while it can still land.
 */
fun SendGateDecision.evmReplacementNonce(): BigInteger? = when (action) {
    SendGateDecision.Action.SEND -> null
    SendGateDecision.Action.RESEND_SAME -> requireNotNull(nonce)
    SendGateDecision.Action.ALREADY_SENT -> throw PriorSendWentThrough(requireNotNull(hash))
    SendGateDecision.Action.CANCELLED -> throw PriorSendCancelled()
    SendGateDecision.Action.OUTCOME_UNKNOWN -> throw PriorSendUnverified(requireNotNull(hash))
    SendGateDecision.Action.REFUSE -> throw PriorSendUnresolved()
}

/**
 * An earlier payment of this sender has not settled, so this one was not signed. Names nothing private. [message], when
 * the thrower gives one, is the text for the user, so a screen that shows a failure's message shows this one correctly.
 */
class PriorSendUnresolved(message: String? = null, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * An earlier payment of this sender went through, so this one was not sent. Reported until a screen showed it
 * ([ShownSubmissions]). [message] as above.
 */
class PriorSendWentThrough(val transactionHash: String, message: String? = null) : IllegalStateException(message)

/**
 * Nothing can tell any more whether an earlier transaction of this account went through, so it no longer holds the
 * account and this one was not sent. Reported until a screen showed it ([ShownSubmissions]). [message] as above.
 */
class PriorSendUnverified(val transactionHash: String, message: String? = null) : IllegalStateException(message)

/** The user's cancel of the sender's earlier EVM payment was included, so that payment did not go through. Reported once. */
class PriorSendCancelled : IllegalStateException()

/** A cancel was asked while the sender has no earlier EVM payment that can still land. Nothing was signed. */
class NoPriorSendToCancel : IllegalStateException()

/**
 * A payment may have been sent: its outcome is unknown until the network shows it. Check this hash first. [message] as
 * for [PriorSendUnresolved].
 */
open class SendOutcomeUnknown(val transactionHash: String, message: String? = null, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/** The user-facing text of a send-gate outcome, or null for any other failure. It names only the earlier hash. */
fun ResourceManager.sendGateMessage(error: Throwable): String? = when (error) {
    is PriorSendWentThrough -> priorWentThroughMessage(error.transactionHash)
    is PriorSendUnresolved -> getString(R.string.send_prior_unresolved)
    is PriorSendUnverified -> priorUnverifiedMessage(error.transactionHash)
    is PriorSendCancelled -> getString(R.string.send_prior_cancelled)
    is SendOutcomeUnknown -> getString(R.string.signing_transaction_unconfirmed, error.transactionHash)
    else -> null
}

/** The user's record of [hash] goes once a screen showed this text ([ShownSubmissions]). */
fun ResourceManager.priorWentThroughMessage(hash: String): String =
    ShownSubmissions.message(hash, getString(R.string.send_prior_went_through, hash))

/** As [priorWentThroughMessage], for an earlier one that nobody can tell the outcome of. */
fun ResourceManager.priorUnverifiedMessage(hash: String): String = unverifiedMessage(hash, prior = true)

/** Nobody can tell the outcome of [hash], the payment that the user looks at or, when [prior], one before it. */
fun ResourceManager.unverifiedMessage(hash: String, prior: Boolean = false): String {
    val text = if (prior) R.string.send_solana_prior_unverified else R.string.send_solana_payment_unverified
    return ShownSubmissions.message(hash, getString(text) + "\n\n" + hash)
}
