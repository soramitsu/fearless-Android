package jp.co.soramitsu.common.data.network.solana

/** A token account list that cannot be used: the next service is asked, and no amount changes because of it. */
class SolanaTokenAccountListingException(message: String) : IllegalStateException(message)
