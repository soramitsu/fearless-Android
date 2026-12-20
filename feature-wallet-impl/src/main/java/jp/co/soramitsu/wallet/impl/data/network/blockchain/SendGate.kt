package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.feature_wallet_impl.R

/**
 * What a per-sender send gate allows before anything new is signed. At most one send per sender and network can be
 * unresolved; [clear] says whether that record is dropped by this decision.
 */
data class SendGateDecision(
    val action: Action,
    val clear: Boolean = false,
    /** The earlier send, for [Action.ALREADY_SENT]. */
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

        /** The earlier payment went through: it is reported once and this one is not sent. */
        ALREADY_SENT
    }

    companion object {
        val SEND = SendGateDecision(Action.SEND)
        val REFUSE = SendGateDecision(Action.REFUSE)
    }
}

/** An earlier payment of this sender has not settled, so this one was not signed. Names nothing private. */
class PriorSendUnresolved : IllegalStateException()

/** An earlier payment of this sender went through, so this one was not sent. Reported once. */
class PriorSendWentThrough(val transactionHash: String) : IllegalStateException()

/** A payment may have been sent: its outcome is unknown until the network shows it. Check this hash first. */
open class SendOutcomeUnknown(val transactionHash: String) : IllegalStateException()

/** The user-facing text of a send-gate outcome, or null for any other failure. It names only the earlier hash. */
fun ResourceManager.sendGateMessage(error: Throwable): String? = when (error) {
    is PriorSendWentThrough -> getString(R.string.send_prior_went_through, error.transactionHash)
    is PriorSendUnresolved -> getString(R.string.send_prior_unresolved)
    is SendOutcomeUnknown -> getString(R.string.signing_transaction_unconfirmed, error.transactionHash)
    else -> null
}
