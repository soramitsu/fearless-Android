package jp.co.soramitsu.common.data.network.solana

/** A changed or expired payment returns to review instead of changing signed intent. */
class SolanaPaymentQuoteException(val code: Code) : IllegalStateException(code.name) {
    enum class Code {
        REVIEW_CHANGED,
        BLOCKHASH_EXPIRED,
        FEE_UNAVAILABLE,
        INSUFFICIENT_TOKEN_BALANCE,
        TOO_MANY_TOKEN_ACCOUNTS,

        /** An extension this app does not know, or one it cannot read. */
        UNSUPPORTED_TOKEN,
        TOKEN_CHARGES_FEE,
        TOKEN_HAS_TRANSFER_HOOK,
        TOKEN_PAUSED,
        TOKEN_NOT_TRANSFERABLE,

        /** The token shows an amount that differs from the one a transfer moves. */
        TOKEN_AMOUNT_SCALED,

        /** A new account of this token starts frozen, and the recipient has none yet. */
        TOKEN_NEEDS_RECIPIENT_ACCOUNT,
        TOKEN_ACCOUNT_REQUIRES_MEMO,

        /** The recipient's account takes confidential transfers only. */
        TOKEN_ACCOUNT_CONFIDENTIAL_ONLY
    }
}
