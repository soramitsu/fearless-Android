package jp.co.soramitsu.common.data.network.solana

/**
 * Names the token accounts of a mainnet wallet when the app's own nodes refuse to. Only addresses are taken from it:
 * owner, mint, program and amount are always read from a node that proved the cluster's genesis hash. It is never
 * asked for a blockhash, a simulation or a broadcast.
 */
interface SolanaTokenAccountListing {
    /** True when the list is known to be complete, so that a token it leaves out is not held. */
    val complete: Boolean

    /** Distinct token account addresses, or an exception when the service did not give a readable list. */
    suspend fun accountAddresses(wallet: String): List<String>
}
