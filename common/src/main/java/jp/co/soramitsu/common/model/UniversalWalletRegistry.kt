package jp.co.soramitsu.common.model

import jp.co.soramitsu.common.utils.IrohaDataModel

object UniversalWalletRegistry {
    const val BITCOIN_MAINNET_INDEXER_BASE_URL = "https://blockstream.info/api"
    const val BITCOIN_TESTNET_INDEXER_BASE_URL = "https://blockstream.info/testnet/api"
    const val TON_INDEXER_BASE_URL = "https://ti.soramitsu.io"
    const val SOLANA_INDEXER_BASE_URL = "https://si.soramitsu.io"
    const val SOLANA_MAINNET_RPC_URL = "https://api.mainnet-beta.solana.com"
    const val SOLANA_DEVNET_RPC_URL = "https://api.devnet.solana.com"
    // Solana SDK ClusterType::get_genesis_hash; never infer a cluster from a custom URL.
    const val SOLANA_MAINNET_GENESIS_HASH = "5eykt4UsFv8P8NJdTREpY1vzqKqZKvdpKuc147dw2N9d"
    const val SOLANA_DEVNET_GENESIS_HASH = "EtWTRABZaYq6iMfeYKouRu166VU2xqa1wcaWoxPkrZBG"

    val bitcoinMainnet = BitcoinNetwork(
        id = "bitcoin-mainnet",
        chainId = "bitcoin:mainnet",
        name = "Bitcoin",
        slip44CoinType = 0,
        addressHrp = "bc",
        accountPath = UniversalWalletDerivationPaths.BITCOIN_MAINNET_ACCOUNT,
        firstReceivePath = UniversalWalletDerivationPaths.BITCOIN_MAINNET_FIRST_RECEIVE,
        indexerBaseUrl = BITCOIN_MAINNET_INDEXER_BASE_URL,
        defaultGapLimit = 20,
        enabledByDefault = true,
        nativeAsset = BitcoinNativeAsset(
            id = "BTC",
            symbol = "BTC",
            decimals = 8
        )
    )

    val bitcoinTestnet = BitcoinNetwork(
        id = "bitcoin-testnet",
        chainId = "bitcoin:testnet",
        name = "Bitcoin Testnet",
        slip44CoinType = 1,
        addressHrp = "tb",
        accountPath = UniversalWalletDerivationPaths.BITCOIN_TESTNET_ACCOUNT,
        firstReceivePath = UniversalWalletDerivationPaths.BITCOIN_TESTNET_FIRST_RECEIVE,
        indexerBaseUrl = BITCOIN_TESTNET_INDEXER_BASE_URL,
        defaultGapLimit = 20,
        enabledByDefault = false,
        nativeAsset = BitcoinNativeAsset(
            id = "BTC",
            symbol = "BTC",
            decimals = 8
        )
    )

    val solanaMainnet = SolanaNetwork(
        id = "solana-mainnet",
        chainId = "solana:mainnet",
        name = "Solana",
        indexerBaseUrl = SOLANA_INDEXER_BASE_URL,
        rpcUrl = SOLANA_MAINNET_RPC_URL,
        genesisHash = SOLANA_MAINNET_GENESIS_HASH,
        enabledByDefault = true,
        nativeAsset = SolanaNativeAsset(
            id = "SOL",
            symbol = "SOL",
            decimals = 9
        )
    )

    val solanaDevnet = SolanaNetwork(
        id = "solana-devnet",
        chainId = "solana:devnet",
        name = "Solana Devnet",
        indexerBaseUrl = SOLANA_INDEXER_BASE_URL,
        rpcUrl = SOLANA_DEVNET_RPC_URL,
        genesisHash = SOLANA_DEVNET_GENESIS_HASH,
        enabledByDefault = false,
        nativeAsset = SolanaNativeAsset(
            id = "SOL",
            symbol = "SOL",
            decimals = 9
        )
    )

    const val TAIRA_XOR_ASSET_DEFINITION_ID = "6TEAJqbb8oEPmLncoNiMRbLEK6tw"
    const val MINAMOTO_XOR_ASSET_DEFINITION_ID = "6QkzMtaz7jvBUWnMcuqmR59X4JU2"
    const val LEGACY_TAIRA_CHAIN_ID = "iroha3-taira"

    val taira = IrohaNetwork(
        id = "taira-testnet",
        chainId = "fc56984b-2be7-431d-840e-21514d1883f0",
        legacyIds = setOf(LEGACY_TAIRA_CHAIN_ID),
        // The ledger that taira.sora.org has answered for since October 2026, again since 25 December 2026.
        // The one of the 22 December restart (data model 5, COMMITTED) moved to reset.sorafs.taira.sora.org.
        networkId = "hash:4978D0BD15FC32B834672B27BBD8A03653B1DF060A1EEE7E9374D29AF3886D91#6774",
        dataModel = IrohaDataModel.KEYED,
        nativeAsset = UniversalWalletRegistryAsset(TAIRA_XOR_ASSET_DEFINITION_ID, "XOR", 9, "XOR"),
        chainDiscriminant = 369,
        toriiBaseUrl = "https://taira.sora.org",
        enabledByDefault = true,
        features = emptyList()
    )

    val nexus = IrohaNetwork(
        id = "sora-nexus-mainnet",
        chainId = "sora:nexus:global",
        networkId = "hash:92BA5E1F9D6327C0CF8591C9F879D9F2F2A87C2B43EFEC86B3717138B6719BD3#FE85",
        // Its migration to COMMITTED is planned (hyperledger-iroha specs/account_id_commitment.md, 9.3).
        dataModel = IrohaDataModel.KEYED,
        nativeAsset = UniversalWalletRegistryAsset(MINAMOTO_XOR_ASSET_DEFINITION_ID, "XOR", 9, "XOR"),
        chainDiscriminant = 753,
        toriiBaseUrl = "https://minamoto.sora.org",
        // Production activation stays gated. The wallet explicitly lists the read-only endpoint.
        enabledByDefault = false,
        features = emptyList()
    )

    val irohaNetworks = listOf(taira, nexus)

    val bitcoinMainnetRegistryEntry = bitcoinMainnet.toRegistryEntry()
    val bitcoinTestnetRegistryEntry = bitcoinTestnet.toRegistryEntry()
    val tonMainnetRegistryEntry = UniversalWalletChainRegistryEntry(
        id = "ton-mainnet",
        ecosystem = UniversalWalletEcosystem.Ton,
        chainId = "ton:mainnet",
        displayName = "TON",
        enabledByDefault = true,
        nativeAsset = UniversalWalletRegistryAsset(
            id = "TON",
            symbol = "TON",
            decimals = 9,
            name = "Toncoin"
        ),
        derivationPath = UniversalWalletDerivationPaths.TON_DEFAULT,
        slip44CoinType = 607,
        endpoints = listOf(
            UniversalWalletRegistryEndpoint(
                id = "ton-mainnet-indexer",
                kind = UniversalWalletRegistryEndpointKind.Indexer,
                url = TON_INDEXER_BASE_URL,
                readOnly = true
            )
        )
    )
    val tonTestnetRegistryEntry = tonMainnetRegistryEntry.copy(
        id = "ton-testnet",
        chainId = "ton:testnet",
        displayName = "TON Testnet",
        enabledByDefault = false,
        endpoints = listOf(
            UniversalWalletRegistryEndpoint(
                id = "ton-testnet-indexer",
                kind = UniversalWalletRegistryEndpointKind.Indexer,
                url = "https://testnet.tonapi.io",
                readOnly = true
            )
        )
    )
    val solanaMainnetRegistryEntry = solanaMainnet.toRegistryEntry(
        derivationPath = UniversalWalletDerivationPaths.SOLANA_DEFAULT,
        slip44CoinType = 501
    )
    val solanaDevnetRegistryEntry = solanaDevnet.toRegistryEntry(
        derivationPath = UniversalWalletDerivationPaths.SOLANA_DEFAULT,
        slip44CoinType = 501
    )
    val tairaRegistryEntry = taira.toRegistryEntry(displayName = "SORA Taira Testnet")
    val nexusRegistryEntry = nexus.toRegistryEntry(displayName = "SORA Minamoto Mainnet")
    val chainRegistry = UniversalWalletChainRegistry(
        chains = listOf(
            bitcoinMainnetRegistryEntry,
            bitcoinTestnetRegistryEntry,
            tonMainnetRegistryEntry,
            tonTestnetRegistryEntry,
            solanaMainnetRegistryEntry,
            solanaDevnetRegistryEntry,
            tairaRegistryEntry,
            nexusRegistryEntry
        )
    )

    data class IrohaNetwork(
        val id: String,
        val chainId: String,
        val chainDiscriminant: Int,
        val toriiBaseUrl: String?,
        val enabledByDefault: Boolean,
        val features: List<String>,
        /** The genesis. A payment is signed only for it, and only while the node reports [dataModel]. Change both together. */
        val networkId: String,
        val dataModel: IrohaDataModel,
        val nativeAsset: UniversalWalletRegistryAsset,
        val legacyIds: Set<String> = emptySet(),
        /**
         * Names the balances this ledger holds: the genesis they started from. A migration that carries the balances into
         * a new genesis keeps this name, so that a payment left open before it still holds a second one. A ledger that
         * starts with new balances, as Taira does after a reset, takes its own genesis.
         */
        val balancesOrigin: String = networkId
    ) {
        /** Catalog aliases share a ledger. The genesis hash remains independent of the storage key. */
        val chainIds = setOf(id, chainId) + legacyIds
    }

    data class BitcoinNetwork(
        val id: String,
        val chainId: String,
        val name: String,
        val slip44CoinType: Int,
        val addressHrp: String,
        val accountPath: String,
        val firstReceivePath: String,
        val indexerBaseUrl: String,
        val defaultGapLimit: Int,
        val enabledByDefault: Boolean,
        val nativeAsset: BitcoinNativeAsset
    )

    data class BitcoinNativeAsset(
        val id: String,
        val symbol: String,
        val decimals: Int
    )

    data class SolanaNetwork(
        val id: String,
        val chainId: String,
        val name: String,
        val indexerBaseUrl: String,
        val rpcUrl: String,
        val genesisHash: String,
        val enabledByDefault: Boolean,
        val nativeAsset: SolanaNativeAsset
    )

    data class SolanaNativeAsset(
        val id: String,
        val symbol: String,
        val decimals: Int
    )

    private fun BitcoinNetwork.toRegistryEntry() = UniversalWalletChainRegistryEntry(
        id = id,
        ecosystem = UniversalWalletEcosystem.Bitcoin,
        chainId = chainId,
        displayName = name,
        enabledByDefault = enabledByDefault,
        nativeAsset = UniversalWalletRegistryAsset(
            id = nativeAsset.id,
            symbol = nativeAsset.symbol,
            decimals = nativeAsset.decimals,
            name = name
        ),
        derivationPath = accountPath,
        slip44CoinType = slip44CoinType,
        endpoints = listOf(
            UniversalWalletRegistryEndpoint(
                id = "$id-indexer",
                kind = UniversalWalletRegistryEndpointKind.Indexer,
                url = indexerBaseUrl,
                readOnly = true
            )
        )
    )

    private fun SolanaNetwork.toRegistryEntry(
        derivationPath: String,
        slip44CoinType: Int
    ) = UniversalWalletChainRegistryEntry(
        id = id,
        ecosystem = UniversalWalletEcosystem.Solana,
        chainId = chainId,
        displayName = name,
        enabledByDefault = enabledByDefault,
        nativeAsset = UniversalWalletRegistryAsset(
            id = nativeAsset.id,
            symbol = nativeAsset.symbol,
            decimals = nativeAsset.decimals,
            name = name
        ),
        derivationPath = derivationPath,
        slip44CoinType = slip44CoinType,
        endpoints = listOf(
            UniversalWalletRegistryEndpoint(
                id = "$id-indexer",
                kind = UniversalWalletRegistryEndpointKind.Indexer,
                url = indexerBaseUrl,
                readOnly = true
            ),
            UniversalWalletRegistryEndpoint(
                id = "$id-rpc",
                kind = UniversalWalletRegistryEndpointKind.Rpc,
                url = rpcUrl,
                readOnly = false,
                priority = 1
            )
        )
    )

    private fun IrohaNetwork.toRegistryEntry(displayName: String) = UniversalWalletChainRegistryEntry(
        id = id,
        ecosystem = UniversalWalletEcosystem.Iroha,
        chainId = chainId,
        displayName = displayName,
        enabledByDefault = enabledByDefault,
        nativeAsset = nativeAsset,
        derivationPath = UniversalWalletDerivationPaths.IROHA_DEFAULT,
        slip44CoinType = 617,
        features = features,
        endpoints = toriiBaseUrl?.let { baseUrl ->
            listOf(
                UniversalWalletRegistryEndpoint(
                    id = "$id-torii",
                    kind = UniversalWalletRegistryEndpointKind.Torii,
                    url = baseUrl.removeSuffix("/"),
                    readOnly = true
                )
            )
        } ?: emptyList()
    )
}
