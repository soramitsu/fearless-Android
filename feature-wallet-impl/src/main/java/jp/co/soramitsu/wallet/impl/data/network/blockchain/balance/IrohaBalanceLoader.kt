package jp.co.soramitsu.wallet.impl.data.network.blockchain.balance

import android.annotation.SuppressLint
import android.util.Log
import java.math.BigDecimal
import java.math.BigInteger
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.account.api.domain.model.hasChainAccount
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountAssetListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaAssetDefinitionListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiRoutes
import jp.co.soramitsu.common.model.AssetDiscoveryCoverage
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.coredb.model.AssetBalanceUpdateItem
import jp.co.soramitsu.runtime.ext.irohaAddressFromPublicKey
import jp.co.soramitsu.runtime.ext.normalizedIrohaAddress
import jp.co.soramitsu.runtime.ext.universalWalletIrohaNetwork
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.api.data.BalanceLoader
import jp.co.soramitsu.wallet.impl.data.network.blockchain.updaters.BalanceUpdateTrigger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.CancellationException

@SuppressLint("LogNotTimber")
class IrohaBalanceLoader(
    chain: Chain,
    private val toriiClient: IrohaToriiClient,
    private val persistDiscoveredAssets: suspend (List<Asset>) -> Unit = {},
    private val scanStateStore: NetworkScanStateStore? = null
) : BalanceLoader(chain) {

    private val trigger = BalanceUpdateTrigger.observe()
    private val tag = "IrohaBalanceLoader (${chain.name})"

    override suspend fun loadBalance(metaAccounts: Set<MetaAccount>): List<AssetBalanceUpdateItem> {
        return supervisorScope {
            metaAccounts.map { metaAccount ->
                async {
                    loadAssetBalances(metaAccount).map { it.balance }
                }
            }.awaitAll().flatten()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun subscribeBalance(metaAccount: MetaAccount): Flow<BalanceLoaderAction> {
        return trigger.onStart { emit(null) }.flatMapLatest { triggeredChainId ->
            channelFlow {
                val specificChainTriggered = triggeredChainId != null
                val currentChainTriggered = triggeredChainId == chain.id

                if (specificChainTriggered && currentChainTriggered.not()) return@channelFlow

                coroutineScope {
                    loadAssetBalances(metaAccount).forEach { update ->
                        send(BalanceLoaderAction.UpdateOrInsertBalance(update.balance, update.asset))
                    }
                }
            }
        }
    }

    private suspend fun loadAssetBalances(metaAccount: MetaAccount): List<IrohaAssetBalanceUpdate> {
        if (!metaAccount.hasChainAccount(chain.id)) return emptyList()
        val accountId = metaAccount.accountId(chain) ?: return emptyList()
        val address = metaAccount.address(chain)?.let(chain::normalizedIrohaAddress)
            ?: chain.irohaAddressFromPublicKey(accountId)
            ?: return emptyList()
        val network = chain.universalWalletIrohaNetwork() ?: return emptyList()
        val baseUrl = chain.externalApi?.history
            ?.takeIf { it.type == Chain.ExternalApi.Section.Type.IROHA }
            ?.url?.takeIf(String::isNotBlank) ?: IrohaToriiRoutes.requireToriiBaseUrl(network)

        scanStateStore?.scanStarted(metaAccount.id, chain.id, AssetDiscoveryCoverage.Complete)
        return try {
            val native = network.nativeAsset
            val configured = chain.assets.single { it.isNative == true }
            require(configured.id == native.id && configured.symbol == native.symbol && configured.precision == native.decimals) {
                "Unexpected native Iroha asset"
            }
            val accountAssets = loadAllAccountAssets(address, baseUrl, network)
            // Scope uniqueness is per account, across every page. An incomplete or
            // contradictory response must not zero a previously saved balance.
            val seenAccountAssetScopes = mutableSetOf<Pair<String, String>>()
            for (item in accountAssets) {
                if (item.accountId != address) error("Unexpected account in Iroha asset page")
                val presentItemAsset = requireNotNull(item.asset)
                val canonicalItemAsset = IrohaToriiRoutes.normalizeAssetDefinitionId(presentItemAsset)
                require(item.assetId == null || item.assetId == canonicalItemAsset) { "Conflicting Iroha asset IDs" }
                val canonicalScope = requireNotNull(item.scope)
                if (canonicalScope != "global") {
                    val number = canonicalScope.removePrefix("dataspace:")
                    require(number != canonicalScope && number.toULongOrNull()?.toString() == number) { "Invalid Iroha scope" }
                }
                require(item.quantity.decimalScaleOrNull() != null) { "Malformed Iroha quantity for $canonicalItemAsset" }
                require(seenAccountAssetScopes.add(canonicalItemAsset to canonicalScope)) { "Duplicate Iroha asset scope" }
            }

            val knownAssetIds = chain.assets.map(Asset::id).toSet()
            val definitionsById = loadAllAssetDefinitions(baseUrl)
            // Only the ledger's NumericSpec can attest the native unit. Display metadata and
            // observed digits must not stand in for a missing or conflicting native definition.
            val nativeScale = definitionsById[native.id]?.spec?.get("scale") as? Number
            require(nativeScale?.toDouble() == native.decimals.toDouble()) { "Unexpected native Iroha definition" }
            val holdings = accountAssets.groupBy { it.asset }
            val discoveredAssets = holdings.mapNotNull { (assetId, balances) ->
                if (assetId in knownAssetIds) return@mapNotNull null
                val definition = definitionsById[assetId]
                val precision = definition?.precisionOrNull()
                    ?: balances.maxOf { requireNotNull(it.quantity.decimalScaleOrNull()) }
                val total = balances.totalInPlanks(precision)
                if (total.signum() <= 0) return@mapNotNull null
                balances.first().toUnverifiedIrohaAsset(assetId, precision, definition)
            }

            val availableAssets = (chain.assets + discoveredAssets).distinctBy(Asset::id)
            val updates = availableAssets.map { asset ->
                val freeInPlanks = holdings[asset.id].orEmpty().totalInPlanks(asset.precision)

                IrohaAssetBalanceUpdate(
                    balance = AssetBalanceUpdateItem(
                        metaId = metaAccount.id,
                        chainId = chain.id,
                        accountId = accountId,
                        id = asset.id,
                        freeInPlanks = freeInPlanks
                    ),
                    asset = asset
                )
            }

            // Validate every quantity and build every update before any persistence side effect.
            persistDiscoveredAssets(discoveredAssets)
            scanStateStore?.scanSucceeded(metaAccount.id, chain.id, AssetDiscoveryCoverage.Complete)
            updates
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            runCatching { Log.d(tag, "balance load failed: $error") }
            scanStateStore?.scanFailed(
                metaAccount.id,
                chain.id,
                AssetDiscoveryCoverage.Complete,
                error.message ?: error::class.simpleName
            )
            // No database updates means the last-known balances remain intact. In particular,
            // a mixed valid/malformed response is never accepted as a partial fresh balance.
            emptyList()
        }
    }

    private suspend fun loadAllAccountAssets(
        address: String,
        baseUrl: String?,
        network: jp.co.soramitsu.common.model.UniversalWalletRegistry.IrohaNetwork
    ): List<IrohaAccountAssetListItem> {
        val result = mutableListOf<IrohaAccountAssetListItem>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0

        do {
            val response = toriiClient.accountAssets(
                accountId = address,
                baseUrl = baseUrl,
                limit = IrohaToriiRoutes.MAX_LIMIT,
                cursor = cursor,
                network = network
            )
            val items = checkNotNull(response.items) { "Iroha asset page is missing items" }
            result += items
            cursor = response.nextCursor ?: break
            check(seenCursors.add(cursor)) { "Iroha pagination repeated a cursor" }
            pages += 1
            check(pages < MAX_PAGES) { "Iroha pagination exceeded the safety limit" }
        } while (true)

        return result
    }

    private suspend fun loadAllAssetDefinitions(
        baseUrl: String?
    ): Map<String, IrohaAssetDefinitionListItem> {
        val result = mutableMapOf<String, IrohaAssetDefinitionListItem>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0

        do {
            val response = toriiClient.assetDefinitionsPage(
                baseUrl = baseUrl,
                limit = IrohaToriiRoutes.MAX_LIMIT,
                cursor = cursor
            )
            val items = checkNotNull(response.items) { "Iroha definition page is missing items" }
            for (item in items) {
                val id = IrohaToriiRoutes.normalizeAssetDefinitionId(item.id)
                check(result.put(id, item) == null) { "Duplicate Iroha asset definition" }
            }
            cursor = response.nextCursor ?: break
            check(seenCursors.add(cursor)) { "Iroha definition pagination repeated a cursor" }
            pages += 1
            check(pages < MAX_PAGES) { "Iroha definition pagination exceeded the safety limit" }
        } while (true)

        return result
    }

    private fun List<IrohaAccountAssetListItem>.totalInPlanks(precision: Int): BigInteger {
        require(precision in 0..255) { "Invalid Iroha asset precision" }
        return fold(BigInteger.ZERO) { total, item ->
            val value = requireNotNull(item.quantity.toPlanksOrNull(precision)) {
                "Iroha quantity precision mismatch for ${item.asset}"
            }
            if (value > maxBalanceInPlanks.subtract(total)) error("Iroha balance exceeds Numeric range")
            total.add(value)
        }
    }

    private fun IrohaAccountAssetListItem.toUnverifiedIrohaAsset(
        definitionId: String,
        precision: Int,
        definition: IrohaAssetDefinitionListItem?
    ): Asset {
        val safeName = definition?.name?.takeIf(String::isNotBlank)
            ?: assetName?.takeIf(String::isNotBlank)
        val safeSymbol = definition?.alias?.takeIf(String::isNotBlank)
            ?: assetAlias?.takeIf(String::isNotBlank)
            ?: definitionId.substringBefore('#').takeIf(String::isNotBlank)
            ?: definitionId

        return Asset(
            id = definitionId,
            name = safeName,
            symbol = safeSymbol,
            iconUrl = "",
            chainId = chain.id,
            chainName = chain.name,
            chainIcon = chain.icon,
            isTestNet = chain.isTestNet,
            priceId = null,
            precision = precision,
            staking = Asset.StakingType.UNSUPPORTED,
            purchaseProviders = null,
            supportStakingPool = false,
            isUtility = false,
            type = ChainAssetType.Unknown,
            currencyId = definitionId,
            existentialDeposit = null,
            color = null,
            isNative = false
        )
    }

    private fun IrohaAssetDefinitionListItem.precisionOrNull(): Int? {
        val raw = spec?.get("scale") ?: metadata?.entries?.firstOrNull { (key, _) ->
            key.equals("precision", ignoreCase = true) ||
                key.equals("scale", ignoreCase = true) ||
                key.equals("decimals", ignoreCase = true)
        }?.value ?: return null

        val precision = when (raw) {
            is Byte -> raw.toInt()
            is Short -> raw.toInt()
            is Int -> raw
            is Long -> raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            is Float -> raw.takeIf { it % 1f == 0f }?.toInt()
            is Double -> raw.takeIf { it % 1.0 == 0.0 }?.toInt()
            is String -> raw.toIntOrNull()
            else -> null
        }
        return precision?.takeIf { it in 0..255 }
    }

    private fun String.decimalScaleOrNull(): Int? {
        if (length > MAX_QUANTITY_LENGTH || !DECIMAL_QUANTITY.matches(this)) return null
        return substringAfter('.', "").length.takeIf { it <= 255 }
    }

    private fun String.toPlanksOrNull(precision: Int): BigInteger? {
        return runCatching {
            BigDecimal(this).movePointRight(precision).toBigIntegerExact()
        }.getOrNull()?.takeIf { it.signum() >= 0 }
    }

    private data class IrohaAssetBalanceUpdate(
        val balance: AssetBalanceUpdateItem,
        val asset: Asset
    )

    private companion object {
        val DECIMAL_QUANTITY = Regex("^(0|[1-9][0-9]*)(\\.[0-9]+)?$")
        // Up to 154 decimal digits in a positive signed 512-bit mantissa.
        val maxBalanceInPlanks = BigInteger.ONE.shiftLeft(511).subtract(BigInteger.ONE)
        const val MAX_QUANTITY_LENGTH = 154 + 1 + 255
        const val MAX_PAGES = 1_000
    }
}
