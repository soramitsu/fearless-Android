package jp.co.soramitsu.common.data.network.solana

import jp.co.soramitsu.common.model.UniversalWalletRegistry

/** An authoritative native and token inventory; failed/partial reads must never become zero balances. */
interface SolanaBalanceSource {
    /**
     * Reads one exact wallet and cluster. For RPC sources [baseUrl] is the first JSON-RPC endpoint and
     * [fallbackUrls] are asked in order when it cannot answer; indexer sources ignore [fallbackUrls]. [heldMints] are
     * the tokens last shown with an amount: when no complete token list can be had, each is looked up on its own.
     */
    suspend fun balances(
        wallet: String,
        network: UniversalWalletRegistry.SolanaNetwork = UniversalWalletRegistry.solanaMainnet,
        baseUrl: String? = null,
        includeTokenMetadata: Boolean = true,
        fallbackUrls: List<String> = emptyList(),
        heldMints: Set<String> = emptySet()
    ): SolanaBalanceSyncResult

    /** Accounts of [mint] seen in earlier balance reads of [wallet]; a hint, to be read from a node before use. */
    fun knownTokenAccounts(wallet: String, network: UniversalWalletRegistry.SolanaNetwork, mint: String): List<String> = emptyList()
}
