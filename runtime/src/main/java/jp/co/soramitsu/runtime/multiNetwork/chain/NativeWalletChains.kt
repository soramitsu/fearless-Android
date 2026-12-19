package jp.co.soramitsu.runtime.multiNetwork.chain

import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.core.models.ChainNode
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonMainnetChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonTestnetChainId

/**
 * App-owned network definitions do not depend on the Substrate/EVM registry.
 * Preserve recognized historical ids as separate catalog entries: rewriting an
 * id would disconnect a stored chain account or its asset visibility preference.
 * The two Iroha ledgers use separate Torii endpoints and native asset IDs.
 */
internal fun nativeWalletChains(existingChainIds: Set<String> = emptySet()): List<Chain> {
    val bitcoin = UniversalWalletRegistry.bitcoinMainnet
    val solana = UniversalWalletRegistry.solanaMainnet
    val mainnets = listOf(
        nativeWalletChain(
            bitcoin.id, bitcoin.name, bitcoin.nativeAsset.id, bitcoin.nativeAsset.symbol,
            bitcoin.nativeAsset.decimals, "bitcoin", bitcoin.indexerBaseUrl,
            Chain.ExternalApi.Section.Type.BITCOIN, emptyList()
        ),
        nativeWalletChain(
            solana.id, solana.name, solana.nativeAsset.id, solana.nativeAsset.symbol,
            solana.nativeAsset.decimals, "solana", solana.indexerBaseUrl,
            Chain.ExternalApi.Section.Type.SOLANA,
            listOf(ChainNode(solana.rpcUrl, solana.name, isActive = true, isDefault = true))
        )
    )
    val iroha = listOf(UniversalWalletRegistry.tairaRegistryEntry, UniversalWalletRegistry.nexusRegistryEntry)
        .map { profile ->
            val asset = requireNotNull(profile.nativeAsset)
            nativeWalletChain(
                profile.id, profile.displayName, asset.id, asset.symbol, asset.decimals,
                priceId = null,
                indexerUrl = profile.endpoints.single { it.readOnly }.url,
                historyType = Chain.ExternalApi.Section.Type.IROHA,
                nodes = emptyList(),
                iconName = "xor",
                testnet = profile.id == UniversalWalletRegistry.taira.id
            )
        }
    return (mainnets + iroha).flatMap { chain ->
        val aliases = when (chain.id) {
            bitcoin.id -> setOf(bitcoin.id, bitcoin.chainId)
            solana.id -> setOf(solana.id, solana.chainId)
            UniversalWalletRegistry.taira.id -> UniversalWalletRegistry.taira.chainIds
            UniversalWalletRegistry.nexus.id -> UniversalWalletRegistry.nexus.chainIds
            else -> error("Unknown native chain")
        }
        val retainedIds = aliases.filter(existingChainIds::contains)
            .ifEmpty { listOf(chain.id) }
        retainedIds.map { retainedId ->
            chain.copy(id = retainedId, assets = chain.assets.map { it.copy(chainId = retainedId) })
        }
    }
}

// Keep both global IDs available even if the signed catalog omits or disables one.
// The historical asset ID is scoped by chain ID in Room and must survive upgrades.
internal fun tonWalletChains(): List<Chain> = listOf(
    tonMainnetChainId to UniversalWalletRegistry.tonMainnetRegistryEntry,
    tonTestnetChainId to UniversalWalletRegistry.tonTestnetRegistryEntry
).map { (id, network) ->
    val testnet = id == tonTestnetChainId
    val name = if (testnet) network.displayName else "TON Mainnet"
    val asset = requireNotNull(network.nativeAsset)
    val indexer = network.endpoints.single { it.readOnly }.url
    val explorer = if (testnet) "https://testnet.tonviewer.com" else "https://tonviewer.com"
    nativeWalletChain(
        id, name, "2ba4723a-74b4-4a6f-a888-e51937773807-239", asset.symbol, asset.decimals,
        priceId = if (testnet) null else "the-open-network",
        indexerUrl = indexer,
        historyType = Chain.ExternalApi.Section.Type.TON,
        nodes = listOf(ChainNode(indexer, name, isActive = true, isDefault = true)),
        iconName = "ton",
        testnet = testnet
    ).copy(
        rank = null,
        ecosystem = Ecosystem.Ton,
        remoteAssetsSource = Chain.RemoteAssetsSource.OnChain,
        tonBridgeUrl = "https://connect.ton.org/bridge",
        explorers = listOf(
            Chain.Explorer(Chain.Explorer.Type.TONVIEWER, listOf("tonAccount", "tonTransaction"), "$explorer/{type}/{value}")
        )
    )
}

private fun nativeWalletChain(
    id: String,
    name: String,
    assetId: String,
    symbol: String,
    precision: Int,
    priceId: String?,
    indexerUrl: String,
    historyType: Chain.ExternalApi.Section.Type,
    nodes: List<ChainNode>,
    iconName: String = requireNotNull(priceId),
    testnet: Boolean = false
): Chain = Chain(
    id = id,
    paraId = null,
    rank = 1,
    name = name,
    minSupportedVersion = null,
    assets = listOf(Asset(
        id = assetId,
        name = if (historyType == Chain.ExternalApi.Section.Type.IROHA) symbol else name,
        symbol = symbol,
        iconUrl = "file:///android_asset/native-icons/$iconName.svg",
        chainId = id,
        chainName = name,
        chainIcon = "file:///android_asset/native-icons/$iconName.svg",
        isTestNet = testnet,
        priceId = priceId,
        precision = precision,
        staking = Asset.StakingType.UNSUPPORTED,
        purchaseProviders = null,
        supportStakingPool = false,
        isUtility = true,
        type = ChainAssetType.Normal,
        currencyId = null,
        existentialDeposit = null,
        color = null,
        isNative = true
    )),
    nodes = nodes,
    explorers = emptyList(),
    externalApi = Chain.ExternalApi(
        staking = null,
        history = Chain.ExternalApi.Section(historyType, indexerUrl),
        crowdloans = null
    ),
    icon = "file:///android_asset/native-icons/$iconName.svg",
    addressPrefix = 0,
    isEthereumBased = false,
    isTestNet = testnet,
    hasCrowdloans = false,
    parentId = null,
    supportStakingPool = false,
    isEthereumChain = false,
    chainlinkProvider = false,
    supportNft = false,
    isUsesAppId = false,
    identityChain = null,
    // The persisted compatibility enum predates native networks. Consumers must
    // dispatch by the native id/history type before this legacy field.
    ecosystem = Ecosystem.Substrate,
    remoteAssetsSource = null
)
