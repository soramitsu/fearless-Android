package jp.co.soramitsu.wallet.impl.data.repository.tranfser

/** Typed review and pending-state failures for localized send UI. */
class NativeSendException(val code: Code, val transactionId: String? = null) : IllegalStateException(code.name) {
    enum class Code {
        SIMULATION_FAILED, REVIEW_REQUIRED, WALLET_CHANGED, PAYMENT_PENDING, PAYMENT_FAILED, QUOTE_EXPIRED, STORAGE_UNAVAILABLE,
        UNSUPPORTED_ACCOUNT,
        /** No node received the payment; its record was removed and nothing left the wallet. */
        PAYMENT_NOT_SENT,
        /** A node refused the payment before relaying it; its record was removed and nothing left the wallet. */
        PAYMENT_REFUSED,
        /** The payment's blockhash expired with no trace on the network; its record was removed. */
        PAYMENT_EXPIRED,
        /** The payment expired with no trace, but too long ago for any host to show that nothing left the wallet; its record goes once a screen showed this. */
        PAYMENT_UNVERIFIED,
        /** A confirmed transaction spent the payment's coins, so it can never confirm; its record was removed. */
        PAYMENT_REPLACED,
        /**
         * No Bitcoin service that answered has the payment any more, which proves nothing. Once a screen showed this it
         * holds nothing, and the account's next payment spends one of its coins.
         */
        PAYMENT_DROPPED,
        /** An earlier payment expired with no trace and its record was removed; this payment was not sent. */
        PRIOR_PAYMENT_EXPIRED,
        /** The same for an earlier payment; this payment was not sent. */
        PRIOR_PAYMENT_UNVERIFIED,
        /** A confirmed transaction spent an earlier payment's coins; its record was removed and this payment was not sent. */
        PRIOR_PAYMENT_REPLACED,
        /** [PAYMENT_DROPPED] for an earlier payment; this payment was not sent. */
        PRIOR_PAYMENT_DROPPED
    }
}

/**
 * Proof that a retained payment can never land, raised by a network's submit or status step: nothing reached a
 * node, a node refused it before relaying, it expired unseen, or a transaction in a block spent its coins
 * ([Reason.REPLACED]). Only the executor decides what the proof allows.
 * For [Reason.EXPIRED], [corroborated] says whether at least two distinct hosts proved the expiry on their own; a
 * single host's proof keeps the payment pending while a second one can still check it ([decideExpiry]).
 */
class NativeSendNeverLandedException(val reason: Reason, val corroborated: Boolean = false) : Exception(reason.name) {
    enum class Reason { NOT_SENT, REFUSED, EXPIRED, REPLACED }
}

/**
 * No service that answered has the retained Bitcoin payment, and no block has a transaction that spent its coins. It
 * can still land, so the executor only gives it up after a time ([maySendBesideUnlisted]), which is longer when not
 * [everyService] answered.
 */
class NativeSendUnlistedException(val everyService: Boolean) : Exception("everyService=$everyService")
