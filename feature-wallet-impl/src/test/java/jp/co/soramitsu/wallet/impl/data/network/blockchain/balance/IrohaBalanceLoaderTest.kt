package jp.co.soramitsu.wallet.impl.data.network.blockchain.balance

import com.google.gson.Gson
import java.math.BigInteger
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountAssetListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountAssetListResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountHistoryPage
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountListResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaAssetDefinitionListResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaAssetDefinitionListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaPipelineTransactionStatusResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiRoutes
import jp.co.soramitsu.common.data.network.iroha.IrohaTransactionSubmissionReceipt
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSync
import jp.co.soramitsu.common.data.network.solana.SolanaIndexerClient
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.model.NetworkScanKey
import jp.co.soramitsu.common.utils.IrohaKeyDerivation
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.coredb.model.OperationLocal
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.TonSyncDataRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.runtime.storage.source.RemoteStorageSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SubstrateRemoteSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

class IrohaBalanceLoaderTest {
    @Test
    fun invalidIdentityOrRepeatedScopeCannotPublishDiscoveryOrBalance() = runBlocking {
        val chain = irohaChain()
        val account = metaAccount(chain, IrohaKeyDerivation.deriveAccount(MNEMONIC).publicKey)
        val valid = IrohaAccountAssetListItem(tairaAddress, chain.assets.single().id, quantity = "2", scope = "global")
        val held = valid.copy(asset = HELD_ASSET_ID)
        val invalid = listOf(
            held.copy(accountId = null),
            held.copy(accountId = tairaAddress.lowercase()),
            held.copy(asset = "xor#sora"),
            held.copy(assetId = valid.asset),
            held.copy(scope = null),
            held.copy(scope = "rewards"),
            held.copy(scope = "dataspace:01"),
            held.copy(scope = "dataspace:18446744073709551616"),
            held.copy(quantity = " 1"),
            held.copy(quantity = "9".repeat(500)),
            valid
        )
        for (row in invalid) {
            val client = FakeIrohaToriiClient()
            client.assetPage = { cursor ->
                if (cursor == null) IrohaAccountAssetListResponse(items = listOf(valid), nextCursor = "next")
                else IrohaAccountAssetListResponse(items = listOf(row))
            }
            var persisted = false
            val loader = IrohaBalanceLoader(chain, client, persistDiscoveredAssets = { persisted = true })
            assertTrue(loader.loadBalance(setOf(account)).isEmpty())
            assertTrue(!persisted)
            assertTrue(client.definitionCursors.isEmpty())
        }
    }

    @Test
    fun incompleteOrAmbiguousNativeDefinitionCannotReplaceEvenAnEmptyBalance() = runBlocking {
        val chain = irohaChain()
        val account = metaAccount(chain, IrohaKeyDerivation.deriveAccount(MNEMONIC).publicKey)
        val native = nativeDefinition()
        val untrustedCatalogs = listOf(
            emptyList(),
            listOf(nativeDefinition(UniversalWalletRegistry.nexus)),
            listOf(native.copy(spec = null, metadata = mapOf("precision" to 9))),
            listOf(native.copy(spec = mapOf("scale" to "9"))),
            listOf(native.copy(spec = mapOf("scale" to 9.5))),
            listOf(native.copy(spec = mapOf("scale" to 18))),
            listOf(native, native.copy(spec = mapOf("scale" to 1))),
            listOf(native, native.copy(id = "xor#sora"))
        )
        for (definitions in untrustedCatalogs) {
            val client = FakeIrohaToriiClient()
            client.definitionPage = { cursor ->
                if (cursor == null) IrohaAssetDefinitionListResponse(definitions.take(1), "next")
                else IrohaAssetDefinitionListResponse(definitions.drop(1))
            }
            var persisted = false
            val loader = IrohaBalanceLoader(chain, client, persistDiscoveredAssets = { persisted = true })
            assertTrue(loader.loadBalance(setOf(account)).isEmpty())
            assertTrue(!persisted)
        }
        val valid = IrohaBalanceLoader(chain, FakeIrohaToriiClient())
        assertEquals(BigInteger.ZERO, valid.loadBalance(setOf(account)).single().freeInPlanks)
    }

    @Test
    fun conflictingNativeConfigurationCannotStartBalanceDiscovery() = runBlocking {
        val chain = irohaChain()
        val native = chain.assets.single()
        val account = metaAccount(chain, IrohaKeyDerivation.deriveAccount(MNEMONIC).publicKey)
        val client = mock(IrohaToriiClient::class.java)
        for (asset in listOf(native.copy(id = HELD_ASSET_ID), native.copy(symbol = "xOR"), native.copy(precision = 18))) {
            val loader = IrohaBalanceLoader(chain.copy(assets = listOf(asset)), client)
            assertTrue(loader.loadBalance(setOf(account)).isEmpty())
        }
        org.mockito.Mockito.verifyNoInteractions(client)
    }

    @Test
    fun numericBoundAppliesToTheSumOfAllDistinctScopes() = runBlocking {
        val chain = irohaChain()
        val account = metaAccount(chain, IrohaKeyDerivation.deriveAccount(MNEMONIC).publicKey)
        val maximum = BigInteger.ONE.shiftLeft(511).subtract(BigInteger.ONE)
        fun quantity(planks: BigInteger) = planks.toBigDecimal(chain.assets.single().precision).toPlainString()
        val atLimit = IrohaAccountAssetListItem(tairaAddress, chain.assets.single().id, quantity = quantity(maximum), scope = "global")
        val additional = atLimit.copy(scope = "dataspace:18446744073709551615", quantity = quantity(BigInteger.ONE))
        val client = FakeIrohaToriiClient(listOf(atLimit))
        val loader = IrohaBalanceLoader(chain, client)
        assertEquals(maximum, loader.loadBalance(setOf(account)).single().freeInPlanks)
        client.accountAssetItems = listOf(atLimit, additional)
        assertTrue(loader.loadBalance(setOf(account)).isEmpty())
        client.accountAssetItems = listOf(atLimit.copy(quantity = quantity(maximum.add(BigInteger.ONE))))
        assertTrue(loader.loadBalance(setOf(account)).isEmpty())
    }

    @Test
    fun `other historical catalog alias does not query or duplicate this exact native account`() = runBlocking {
        val chain = irohaChain()
        val alias = chain.copy(id = UniversalWalletRegistry.taira.chainId,
            assets = chain.assets.map { it.copy(chainId = UniversalWalletRegistry.taira.chainId) })
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val stored = metaAccount(chain, key.publicKey)
        val client = mock(IrohaToriiClient::class.java)
        assertTrue(IrohaBalanceLoader(alias, client).loadBalance(setOf(stored)).isEmpty())
        org.mockito.Mockito.verifyNoInteractions(client)
    }

    @Test
    fun `Minamoto balances and all definition pages use its production origin and nine decimals`() = runBlocking {
        val network = UniversalWalletRegistry.nexus
        val asset = irohaAsset(network.id).copy(id = network.nativeAsset.id, precision = 9, isTestNet = false)
        val chain = irohaChain().copy(id = network.id, isTestNet = false, assets = listOf(asset), externalApi = null)
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC).publicKey
        val address = IrohaKeyDerivation.deriveAddress(MNEMONIC, chainDiscriminant = network.chainDiscriminant).i105
        val client = FakeIrohaToriiClient(listOf(
            IrohaAccountAssetListItem(accountId = address, asset = asset.id, quantity = "1.000000001", scope = "global"),
            IrohaAccountAssetListItem(accountId = address, asset = DISCOVERED_ASSET_ID, assetName = asset.id, assetAlias = asset.id, quantity = "3", scope = "global")
        ))
        client.definitionPage = { cursor ->
            if (cursor == null) IrohaAssetDefinitionListResponse(emptyList(), "p2")
            else IrohaAssetDefinitionListResponse(listOf(nativeDefinition(network)))
        }
        val rows = IrohaBalanceLoader(chain, client).loadBalance(setOf(metaAccount(chain, key)))
        assertEquals(address, client.lastAccountId)
        assertEquals(network.toriiBaseUrl, client.lastBaseUrl)
        assertEquals(listOf(network.toriiBaseUrl, network.toriiBaseUrl), client.definitionOrigins)
        assertEquals(BigInteger("1000000001"), rows.single { it.id == asset.id }.freeInPlanks)
        assertTrue(rows.none { it.id == UniversalWalletRegistry.taira.nativeAsset.id })
    }

    @Test
    fun `a page for another ledger cannot overwrite the saved balance`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC).publicKey
        val mainnet = IrohaKeyDerivation.deriveAddress(MNEMONIC, chainDiscriminant = UniversalWalletRegistry.nexus.chainDiscriminant).i105
        val client = FakeIrohaToriiClient(listOf(IrohaAccountAssetListItem(mainnet, TAIRA_XOR_ID, quantity = "100", scope = "global")))
        assertTrue(IrohaBalanceLoader(chain, client).loadBalance(setOf(metaAccount(chain, key))).isEmpty())
    }

    @Test
    fun `Torii spec scale takes precedence over display metadata and observed digits`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC).publicKey
        val definition = Gson().fromJson(
            """{"id":"$DISCOVERED_ASSET_ID","spec":{"scale":9},"metadata":{"precision":6}}""",
            IrohaAssetDefinitionListItem::class.java
        )
        val client = FakeIrohaToriiClient(
            items = listOf(IrohaAccountAssetListItem(accountId = tairaAddress, asset = DISCOVERED_ASSET_ID, quantity = "1.25", scope = "global")),
            definitions = listOf(
                definition,
                IrohaAssetDefinitionListItem(id = HELD_ASSET_ID, alias = DISCOVERED_ASSET_ID, metadata = mapOf("precision" to 2))
            )
        )
        val rows = IrohaBalanceLoader(chain, client).loadBalance(setOf(metaAccount(chain, key)))
        assertEquals(BigInteger("1250000000"), rows.single { it.id == DISCOVERED_ASSET_ID }.freeInPlanks)
    }

    @Test
    fun `loads taira account asset balances through torii`() = runBlocking {
        val chain = irohaChain()
        val account = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val address = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val client = FakeIrohaToriiClient(
            items = listOf(
                IrohaAccountAssetListItem(
                    accountId = address,
                    asset = TAIRA_XOR_ID,
                    quantity = "1.5", scope = "global"
                ),
                IrohaAccountAssetListItem(
                    accountId = address,
                    asset = TAIRA_XOR_ID,
                    quantity = "0.25",
                    scope = "dataspace:2"
                )
            )
        )
        val metaAccount = metaAccount(chain, account.publicKey)

        val updates = IrohaBalanceLoader(chain, client).loadBalance(setOf(metaAccount))

        assertEquals(address, client.lastAccountId)
        assertEquals(UniversalWalletRegistry.taira.toriiBaseUrl, client.lastBaseUrl)
        assertEquals(IrohaToriiRoutes.MAX_LIMIT, client.lastLimit)
        assertEquals(listOf<String?>(null), client.cursors)
        assertEquals(1, updates.size)
        assertEquals(TAIRA_XOR_ID, updates.single().id)
        assertEquals(BigInteger("1750000000"), updates.single().freeInPlanks)
    }

    @Test
    fun `paginates and discovers every held iroha asset definition`() = runBlocking {
        val chain = irohaChain()
        val account = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val address = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val items = (0..IrohaToriiRoutes.MAX_LIMIT).map { index ->
            IrohaAccountAssetListItem(
                accountId = address,
                asset = "3FJNd7DSWFdhfhQ7EraZ${index.toString(9).replace('0', 'A')}",
                assetAlias = "DUP",
                quantity = "1", scope = "global"
            )
        }
        val client = FakeIrohaToriiClient(items)
        val discovered = mutableListOf<Asset>()

        val updates = IrohaBalanceLoader(
            chain,
            client,
            persistDiscoveredAssets = { discovered += it }
        ).loadBalance(setOf(metaAccount(chain, account.publicKey)))

        assertEquals(listOf(null, "assets-500"), client.cursors)
        assertEquals(items.size, discovered.size)
        assertEquals(items.size, discovered.map { it.id }.distinct().size)
        assertTrue(discovered.all { it.symbol == "DUP" && it.type == ChainAssetType.Unknown && it.priceId == null })
        assertEquals(items.size, updates.count { it.freeInPlanks?.signum() == 1 })
        assertEquals(BigInteger.ZERO, updates.single { it.id == TAIRA_XOR_ID }.freeInPlanks)
    }

    @Test
    fun `uses asset definition precision instead of observed quantity scale`() = runBlocking {
        val chain = irohaChain()
        val account = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val address = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val client = FakeIrohaToriiClient(
            items = listOf(IrohaAccountAssetListItem(address, HELD_ASSET_ID, quantity = "1", scope = "global")),
            definitions = listOf(
                IrohaAssetDefinitionListItem(
                    id = HELD_ASSET_ID,
                    name = "Bank USD",
                    alias = "USD",
                    metadata = mapOf("precision" to 2.0)
                )
            )
        )
        val discovered = mutableListOf<Asset>()

        val update = IrohaBalanceLoader(chain, client, persistDiscoveredAssets = { discovered += it })
            .loadBalance(setOf(metaAccount(chain, account.publicKey)))
            .single { it.id == HELD_ASSET_ID }

        assertEquals(2, discovered.single().precision)
        assertEquals(BigInteger.valueOf(100), update.freeInPlanks)
    }

    @Test
    fun `paginates definitions beyond torii limit before converting held amount`() = runBlocking {
        val chain = irohaChain()
        val account = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val address = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val heldDefinitionId = "62bcN1tWttDZ3jcFEXnEc94rmtFS"
        val definitions = (0 until IrohaToriiRoutes.MAX_LIMIT).map { index ->
            IrohaAssetDefinitionListItem(id = "3FJNd7DSWFdhfhQ7EraZ" + index.toString(9).replace('0', 'A'))
        } + IrohaAssetDefinitionListItem(
            id = heldDefinitionId,
            alias = "LATE",
            metadata = mapOf("precision" to 4)
        )
        val client = FakeIrohaToriiClient(
            items = listOf(IrohaAccountAssetListItem(address, heldDefinitionId, quantity = "1", scope = "global")),
            definitions = definitions
        )

        val update = IrohaBalanceLoader(chain, client)
            .loadBalance(setOf(metaAccount(chain, account.publicKey)))
            .single { it.id == heldDefinitionId }

        assertEquals(listOf(null, "definitions-500"), client.definitionCursors)
        assertEquals(BigInteger("10000"), update.freeInPlanks)
    }

    @Test
    fun `successful complete scan zeros a previously held asset omitted by torii`() = runBlocking {
        val baseChain = irohaChain()
        val previousHolding = irohaAsset(baseChain.id).copy(
            id = HELD_ASSET_ID,
            name = "Bank USD",
            symbol = "USD",
            precision = 2,
            isUtility = false,
            isNative = false,
            type = ChainAssetType.Unknown,
            currencyId = HELD_ASSET_ID
        )
        val chain = baseChain.copy(assets = baseChain.assets + previousHolding)
        val account = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val address = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val client = FakeIrohaToriiClient(
            items = listOf(IrohaAccountAssetListItem(address, HELD_ASSET_ID, quantity = "1.25", scope = "global"))
        )
        val loader = IrohaBalanceLoader(chain, client)
        val metaAccount = metaAccount(chain, account.publicKey)

        assertEquals(
            BigInteger.valueOf(125),
            loader.loadBalance(setOf(metaAccount)).single { it.id == HELD_ASSET_ID }.freeInPlanks
        )

        client.accountAssetItems = emptyList()

        assertEquals(
            BigInteger.ZERO,
            loader.loadBalance(setOf(metaAccount)).single { it.id == HELD_ASSET_ID }.freeInPlanks
        )
    }

    @Test
    fun `mixed valid and malformed iroha quantities fail scan without partial balance`() = runBlocking {
        val chain = irohaChain()
        val account = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val address = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val client = FakeIrohaToriiClient(
            items = listOf(IrohaAccountAssetListItem(address, TAIRA_XOR_ID, quantity = "2", scope = "global"))
        )
        val metaAccount = metaAccount(chain, account.publicKey)
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = IrohaBalanceLoader(chain, client, scanStateStore = scanState)

        var storedAmount = loader.loadBalance(setOf(metaAccount)).single().freeInPlanks
        val successfulState = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        client.accountAssetItems = listOf(
            IrohaAccountAssetListItem(address, TAIRA_XOR_ID, quantity = "3", scope = "global"),
            IrohaAccountAssetListItem(address, TAIRA_XOR_ID, quantity = "not-a-quantity", scope = "dataspace:2")
        )
        loader.loadBalance(setOf(metaAccount)).singleOrNull()?.let { storedAmount = it.freeInPlanks }

        assertEquals(BigInteger("2000000000"), storedAmount)
        val failedState = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        assertTrue(failedState.isStale)
        assertEquals(successfulState.lastSuccessMillis, failedState.lastSuccessMillis)
        assertEquals("Malformed Iroha quantity for 6TEAJqbb8oEPmLncoNiMRbLEK6tw", failedState.errorMessage)
    }

    @Test
    fun `endpoint failure after success preserves last iroha amount and marks scan stale`() = runBlocking {
        val chain = irohaChain()
        val account = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val address = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val client = FakeIrohaToriiClient(
            items = listOf(IrohaAccountAssetListItem(address, TAIRA_XOR_ID, quantity = "2", scope = "global"))
        )
        val metaAccount = metaAccount(chain, account.publicKey)
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = IrohaBalanceLoader(chain, client, scanStateStore = scanState)

        var storedAmount = loader.loadBalance(setOf(metaAccount)).single().freeInPlanks
        client.accountAssetsFailure = IllegalStateException("iroha endpoint down")
        loader.loadBalance(setOf(metaAccount)).singleOrNull()?.let { storedAmount = it.freeInPlanks }

        assertEquals(BigInteger("2000000000"), storedAmount)
        val state = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        assertTrue(state.isStale)
        assertTrue(state.lastSuccessMillis != null)
        assertEquals("iroha endpoint down", state.errorMessage)
    }

    @Test
    fun `provider routes universal wallet iroha chains to torii iroha loader`() = runBlocking {
        val loader = provider().invoke(irohaChain())

        assertTrue(loader is IrohaBalanceLoader)
    }

    @Test
    fun malformedIrohaChainDoesNotFallThroughToAnotherBalanceLoader() {
        val chain = irohaChain()
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { provider().invoke(chain.copy(id = "unknown-ledger")) }
        val variant = chain.copy(id = chain.id.uppercase(), externalApi = null)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { provider().invoke(variant) }
    }

    private fun provider(
        irohaToriiClient: IrohaToriiClient = FakeIrohaToriiClient()
    ): BalanceLoaderProvider {
        return BalanceLoaderProvider(
            chainRegistry = mock(ChainRegistry::class.java),
            remoteStorageSource = mock(RemoteStorageSource::class.java),
            ethereumRemoteSource = mock(EthereumRemoteSource::class.java),
            substrateSource = mock(SubstrateRemoteSource::class.java),
            operationDao = NoopOperationDao(),
            tonRemoteSource = mock(TonRemoteSource::class.java),
            chainsRepository = mock(ChainsRepository::class.java),
            tonSyncDataRepository = mock(TonSyncDataRepository::class.java),
            bitcoinIndexerClient = mock(BitcoinIndexerClient::class.java),
            solanaBalanceSync = SolanaBalanceSync(mock(SolanaIndexerClient::class.java)),
            irohaToriiClient = irohaToriiClient
        )
    }

    @Test
    fun `follows opaque cursors through empty asset and definition pages`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val client = FakeIrohaToriiClient()
        client.assetPage = { cursor ->
            when (cursor) {
                null -> IrohaAccountAssetListResponse(items = emptyList(), nextCursor = "opaque-assets_A")
                "opaque-assets_A" -> IrohaAccountAssetListResponse(items = emptyList(), nextCursor = "opaque-assets_B")
                "opaque-assets_B" -> IrohaAccountAssetListResponse(
                    items = listOf(IrohaAccountAssetListItem(accountId = tairaAddress, asset = HELD_ASSET_ID, quantity = "1.25", scope = "global"))
                )
                else -> error("Unexpected asset cursor: $cursor")
            }
        }
        client.definitionPage = { cursor ->
            when (cursor) {
                null -> IrohaAssetDefinitionListResponse(items = emptyList(), nextCursor = "opaque-definitions_A")
                "opaque-definitions_A" -> IrohaAssetDefinitionListResponse(items = emptyList(), nextCursor = "opaque-definitions_B")
                "opaque-definitions_B" -> IrohaAssetDefinitionListResponse(
                    items = listOf(nativeDefinition(), IrohaAssetDefinitionListItem(id = HELD_ASSET_ID, metadata = mapOf("precision" to 2)))
                )
                else -> error("Unexpected definition cursor: $cursor")
            }
        }

        val update = IrohaBalanceLoader(chain, client).loadBalance(setOf(metaAccount(chain, key.publicKey)))
            .single { it.id == HELD_ASSET_ID }

        assertEquals(BigInteger.valueOf(125), update.freeInPlanks)
        assertEquals(listOf(null, "opaque-assets_A", "opaque-assets_B"), client.cursors)
        assertEquals(listOf(null, "opaque-definitions_A", "opaque-definitions_B"), client.definitionCursors)
    }

    @Test
    fun `repeated asset cursor preserves saved balances and marks scan stale`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val account = metaAccount(chain, key.publicKey)
        val client = FakeIrohaToriiClient(items = listOf(IrohaAccountAssetListItem(accountId = tairaAddress, asset = TAIRA_XOR_ID, quantity = "2", scope = "global")))
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = IrohaBalanceLoader(chain, client, scanStateStore = scanState)
        var stored = loader.loadBalance(setOf(account)).single().freeInPlanks
        client.assetPage = { IrohaAccountAssetListResponse(items = emptyList(), nextCursor = "repeated") }

        loader.loadBalance(setOf(account)).singleOrNull()?.let { stored = it.freeInPlanks }

        assertEquals(BigInteger("2000000000"), stored)
        assertEquals("Iroha pagination repeated a cursor", scanState.states.value.getValue(NetworkScanKey(account.id, chain.id)).errorMessage)
        assertTrue(scanState.states.value.getValue(NetworkScanKey(account.id, chain.id)).isStale)
    }

    @Test
    fun `repeated definition cursor rejects the entire balance scan`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val account = metaAccount(chain, key.publicKey)
        val client = FakeIrohaToriiClient(items = listOf(IrohaAccountAssetListItem(accountId = tairaAddress, asset = TAIRA_XOR_ID, quantity = "2", scope = "global")))
        client.definitionPage = { IrohaAssetDefinitionListResponse(items = emptyList(), nextCursor = "repeated") }
        val scanState = NetworkScanStateStore(InMemoryPreferences())

        assertTrue(IrohaBalanceLoader(chain, client, scanStateStore = scanState).loadBalance(setOf(account)).isEmpty())
        assertEquals("Iroha definition pagination repeated a cursor", scanState.states.value.getValue(NetworkScanKey(account.id, chain.id)).errorMessage)
    }

    @Test
    fun `asset cursor cycle cannot publish partial balances`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val client = FakeIrohaToriiClient()
        client.assetPage = { cursor ->
            IrohaAccountAssetListResponse(
                items = listOf(IrohaAccountAssetListItem(accountId = tairaAddress, asset = TAIRA_XOR_ID, quantity = "2", scope = "global")),
                nextCursor = if (cursor == "A") "B" else "A"
            )
        }

        assertTrue(IrohaBalanceLoader(chain, client).loadBalance(setOf(metaAccount(chain, key.publicKey))).isEmpty())
        assertEquals(listOf(null, "A", "B"), client.cursors)
    }

    @Test
    fun `endless unique asset cursors stop at the safety bound`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val client = FakeIrohaToriiClient()
        client.assetPage = { IrohaAccountAssetListResponse(items = emptyList(), nextCursor = "page-${client.cursors.size}") }

        assertTrue(IrohaBalanceLoader(chain, client).loadBalance(setOf(metaAccount(chain, key.publicKey))).isEmpty())
        assertEquals(1000, client.cursors.size)
    }

    @Test
    fun `later asset page failure cannot zero the saved balance`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val account = metaAccount(chain, key.publicKey)
        val client = FakeIrohaToriiClient(items = listOf(IrohaAccountAssetListItem(accountId = tairaAddress, asset = TAIRA_XOR_ID, quantity = "2", scope = "global")))
        val loader = IrohaBalanceLoader(chain, client)
        var stored = loader.loadBalance(setOf(account)).single().freeInPlanks
        client.assetPage = { cursor ->
            if (cursor == null) IrohaAccountAssetListResponse(items = emptyList(), nextCursor = "later") else error("Page unavailable")
        }

        loader.loadBalance(setOf(account)).singleOrNull()?.let { stored = it.freeInPlanks }

        assertEquals(BigInteger("2000000000"), stored)
    }

    @Test
    fun `malformed asset pages decoded by gson preserve saved balances`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val account = metaAccount(chain, key.publicKey)
        val client = FakeIrohaToriiClient(items = listOf(IrohaAccountAssetListItem(accountId = tairaAddress, asset = TAIRA_XOR_ID, quantity = "2", scope = "global")))
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = IrohaBalanceLoader(chain, client, scanStateStore = scanState)
        var stored = loader.loadBalance(setOf(account)).single().freeInPlanks
        for (json in listOf("{}", "{\"next_cursor\":null}", "{\"items\":null,\"next_cursor\":null}")) {
            client.assetPage = { Gson().fromJson(json, IrohaAccountAssetListResponse::class.java) }
            loader.loadBalance(setOf(account)).singleOrNull()?.let { stored = it.freeInPlanks }
            assertEquals(BigInteger("2000000000"), stored)
            assertEquals("Iroha asset page is missing items", scanState.states.value.getValue(NetworkScanKey(account.id, chain.id)).errorMessage)
            assertTrue(scanState.states.value.getValue(NetworkScanKey(account.id, chain.id)).isStale)
        }
    }

    @Test
    fun `malformed definition pages decoded by gson cannot publish balances`() = runBlocking {
        val chain = irohaChain()
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC)
        val account = metaAccount(chain, key.publicKey)
        val client = FakeIrohaToriiClient(items = listOf(IrohaAccountAssetListItem(accountId = tairaAddress, asset = TAIRA_XOR_ID, quantity = "2", scope = "global")))
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = IrohaBalanceLoader(chain, client, scanStateStore = scanState)
        for (json in listOf("{}", "{\"next_cursor\":null}", "{\"items\":null,\"next_cursor\":null}")) {
            client.definitionPage = { Gson().fromJson(json, IrohaAssetDefinitionListResponse::class.java) }
            assertTrue(loader.loadBalance(setOf(account)).isEmpty())
            assertEquals("Iroha definition page is missing items", scanState.states.value.getValue(NetworkScanKey(account.id, chain.id)).errorMessage)
        }
    }

    private class FakeIrohaToriiClient(
        items: List<IrohaAccountAssetListItem> = emptyList(),
        definitions: List<IrohaAssetDefinitionListItem> = emptyList()
    ) : IrohaToriiClient {
        private val definitions = listOf(nativeDefinition()) + definitions
        var accountAssetItems: List<IrohaAccountAssetListItem> = items
        var accountAssetsFailure: Throwable? = null
        var lastAccountId: String? = null
            private set
        var lastBaseUrl: String? = null
            private set
        var lastLimit: Int? = null
            private set
        val cursors = mutableListOf<String?>()
        val definitionCursors = mutableListOf<String?>()
        val definitionOrigins = mutableListOf<String?>()
        var assetPage: ((String?) -> IrohaAccountAssetListResponse)? = null
        var definitionPage: ((String?) -> IrohaAssetDefinitionListResponse)? = null

        override suspend fun health(baseUrl: String?): String = "ok"

        override suspend fun accounts(
            baseUrl: String?,
            limit: Int?,
            cursor: String?
        ): IrohaAccountListResponse = throw NotImplementedError()

        override suspend fun account(
            accountId: String,
            baseUrl: String?,
            network: UniversalWalletRegistry.IrohaNetwork
        ): IrohaAccountListItem = throw NotImplementedError()

        override suspend fun accountAssets(
            accountId: String,
            baseUrl: String?,
            limit: Int?,
            cursor: String?,
            network: UniversalWalletRegistry.IrohaNetwork
        ): IrohaAccountAssetListResponse {
            accountAssetsFailure?.let { throw it }
            lastAccountId = accountId
            lastBaseUrl = baseUrl
            lastLimit = limit
            cursors += cursor
            assetPage?.let { return it(cursor) }
            val resolvedOffset = cursor?.removePrefix("assets-")?.toInt() ?: 0
            val resolvedLimit = limit ?: accountAssetItems.size
            val pageItems = accountAssetItems.drop(resolvedOffset.toInt()).take(resolvedLimit)

            return IrohaAccountAssetListResponse(
                items = pageItems,
                nextCursor = (resolvedOffset + pageItems.size).takeIf { it < accountAssetItems.size }?.let { "assets-$it" }
            )
        }

        override suspend fun assetDefinitions(baseUrl: String?): IrohaAssetDefinitionListResponse =
            IrohaAssetDefinitionListResponse(
                items = definitions
            )

        override suspend fun assetDefinitionsPage(
            baseUrl: String?,
            limit: Int?,
            cursor: String?
        ): IrohaAssetDefinitionListResponse {
            definitionCursors += cursor
            definitionOrigins += baseUrl
            definitionPage?.let { return it(cursor) }
            val resolvedOffset = cursor?.removePrefix("definitions-")?.toInt() ?: 0
            val resolvedLimit = limit ?: definitions.size
            val pageItems = definitions.drop(resolvedOffset.toInt()).take(resolvedLimit)
            return IrohaAssetDefinitionListResponse(
                items = pageItems,
                nextCursor = (resolvedOffset + pageItems.size).takeIf { it < definitions.size }?.let { "definitions-$it" }
            )
        }

        override suspend fun submitTransaction(
            noritoBytes: ByteArray,
            baseUrl: String?
        ): IrohaTransactionSubmissionReceipt = throw NotImplementedError()

        override suspend fun transactionStatus(
            hash: String,
            baseUrl: String?,
            scope: IrohaToriiRoutes.TransactionStatusScope
        ): IrohaPipelineTransactionStatusResponse = throw NotImplementedError()

        override suspend fun accountHistory(
            accountId: String,
            baseUrl: String?,
            limit: Int?,
            cursor: String?,
            filter: String?,
            network: UniversalWalletRegistry.IrohaNetwork
        ): IrohaAccountHistoryPage = throw NotImplementedError()
    }

    private class NoopOperationDao : OperationDao() {
        override suspend fun insert(operation: OperationLocal) = Unit

        override suspend fun insertAll(operations: List<OperationLocal>) = Unit

        override fun observe(
            address: String,
            chainId: String,
            chainAssetId: String,
            statusUp: OperationLocal.Status
        ): Flow<List<OperationLocal>> = flowOf(emptyList())

        override suspend fun getOperation(hash: String): OperationLocal? = null

        override suspend fun getOperations(): List<OperationLocal> = emptyList()

        override suspend fun getCompletedModuleOperations(
            address: String,
            chainId: String,
            chainAssetId: String,
            module: String,
            status: OperationLocal.Status
        ): List<OperationLocal> = emptyList()

        override fun observeOperations(): Flow<List<OperationLocal>> = flowOf(emptyList())

        override fun observeOperations(chainId: String): Flow<List<OperationLocal>> = flowOf(emptyList())

        override fun observeOperationAddresses(chainId: String, address: String, limit: Int): Flow<List<String>> = flowOf(emptyList())

        override fun getOperationAddresses(chainId: String, address: String, limit: Int): List<String> = emptyList()

        override suspend fun clearBySource(
            address: String,
            chainId: String,
            chainAssetId: String,
            source: OperationLocal.Source
        ): Int = 0

        override suspend fun clearOld(
            address: String,
            chainId: String,
            chainAssetId: String,
            minTime: Long
        ): Int = 0

        override suspend fun clearByHashes(
            address: String,
            chainId: String,
            chainAssetId: String,
            hashes: Set<String>
        ): Int = 0
    }

    private companion object {
        const val TAIRA_XOR_ID = UniversalWalletRegistry.TAIRA_XOR_ASSET_DEFINITION_ID
        const val HELD_ASSET_ID = "61CtjvNd9T3THAR65GsMVHr82Bjc"
        const val DISCOVERED_ASSET_ID = "6J17xHVNbp8VcFbsrodic8gRqJxx"

        fun nativeDefinition(network: UniversalWalletRegistry.IrohaNetwork = UniversalWalletRegistry.taira) =
            IrohaAssetDefinitionListItem(id = network.nativeAsset.id, spec = mapOf("scale" to network.nativeAsset.decimals))

        private val tairaAddress by lazy {
            IrohaKeyDerivation.deriveAddress(MNEMONIC, chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant).i105
        }
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        fun metaAccount(chain: Chain, publicKey: ByteArray): MetaAccount {
            return MetaAccount(
                id = 1,
                chainAccounts = mapOf(
                    chain.id to MetaAccount.ChainAccount(
                        metaId = 1,
                        chain = chain,
                        publicKey = publicKey,
                        accountId = publicKey,
                        cryptoType = CryptoType.ED25519,
                        accountName = "Iroha"
                    )
                ),
                favoriteChains = emptyMap(),
                substratePublicKey = ByteArray(32),
                substrateCryptoType = CryptoType.SR25519,
                substrateAccountId = ByteArray(32),
                ethereumAddress = null,
                ethereumPublicKey = null,
                tonPublicKey = null,
                isSelected = true,
                isBackedUp = true,
                googleBackupAddress = null,
                name = "Wallet",
                initialized = true
            )
        }

        fun irohaChain(): Chain {
            val network = UniversalWalletRegistry.taira

            return Chain(
                id = network.id,
                paraId = null,
                rank = null,
                name = "Taira Testnet",
                minSupportedVersion = null,
                assets = listOf(irohaAsset(network.id)),
                nodes = emptyList(),
                explorers = emptyList(),
                externalApi = Chain.ExternalApi(
                    staking = null,
                    history = Chain.ExternalApi.Section(
                        Chain.ExternalApi.Section.Type.IROHA,
                        network.toriiBaseUrl ?: "https://taira.sora.org"
                    ),
                    crowdloans = null
                ),
                icon = "",
                addressPrefix = 0,
                isEthereumBased = false,
                isTestNet = true,
                hasCrowdloans = false,
                parentId = null,
                supportStakingPool = false,
                isEthereumChain = false,
                chainlinkProvider = false,
                supportNft = false,
                isUsesAppId = false,
                identityChain = null,
                ecosystem = Ecosystem.Substrate,
                remoteAssetsSource = null
            )
        }

        fun irohaAsset(chainId: String): Asset {
            return Asset(
                id = TAIRA_XOR_ID,
                name = "XOR",
                symbol = "XOR",
                iconUrl = "",
                chainId = chainId,
                chainName = "Taira Testnet",
                chainIcon = null,
                isTestNet = true,
                priceId = null,
                precision = UniversalWalletRegistry.taira.nativeAsset.decimals,
                staking = Asset.StakingType.UNSUPPORTED,
                purchaseProviders = null,
                supportStakingPool = false,
                isUtility = true,
                type = ChainAssetType.Normal,
                currencyId = null,
                existentialDeposit = null,
                color = null,
                isNative = true
            )
        }
    }
}
