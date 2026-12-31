package jp.co.soramitsu.wallet.impl.data.network.blockchain.balance

import org.mockito.Mockito.`when`
import jp.co.soramitsu.coredb.model.cache.CachedAssetRead
import jp.co.soramitsu.coredb.model.cache.CachedNumericState
import jp.co.soramitsu.coredb.dao.AssetDao
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSyncResult
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSource
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import java.math.BigInteger
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.account.api.domain.model.chainAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSync
import jp.co.soramitsu.common.data.network.solana.SolanaRpcBalanceSource
import jp.co.soramitsu.common.data.network.solana.SolanaRpcClient
import jp.co.soramitsu.common.data.network.solana.SolanaRpcCommitment
import jp.co.soramitsu.common.data.network.solana.SolanaRpcTokenAccount
import jp.co.soramitsu.common.data.network.solana.SolanaTransferTransactionBuilder
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.solana.SolanaIndexerClient
import jp.co.soramitsu.common.data.network.solana.SolanaIndexerServiceInfo
import jp.co.soramitsu.common.data.network.solana.SolanaNativeBalance
import jp.co.soramitsu.common.data.network.solana.SolanaTokenMetadata
import jp.co.soramitsu.common.data.network.solana.SolanaTokenMetadataBatchResponse
import jp.co.soramitsu.common.data.network.solana.SolanaTokenBalance
import jp.co.soramitsu.common.data.network.solana.SolanaWalletAssetsResponse
import jp.co.soramitsu.common.data.network.solana.SolanaWalletBalancesResponse
import jp.co.soramitsu.common.data.network.solana.SolanaWalletStateResponse
import jp.co.soramitsu.common.data.network.solana.SolanaWalletTransactionsResponse
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.model.NetworkScanKey
import jp.co.soramitsu.common.utils.SolanaKeyDerivation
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

class SolanaBalanceLoaderTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun canceledOldBalanceResultCannotPersistDiscoveredAssetsOrFreshness() = kotlinx.coroutines.test.runTest {
        val chain = solanaChain(false)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val meta = metaAccount(chain, account.publicKey, account.publicKey)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val client = FakeSolanaIndexerClient(response = balancesResponse(wallet = account.address, lamports = "55"))
        client.balanceGate = { entered.complete(Unit); kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() } }
        var persisted = 0
        val scans = NetworkScanStateStore(InMemoryPreferences())
        val loader = SolanaBalanceLoader(chain, SolanaBalanceSync(client), { persisted++ }, scans)
        val work = async { loader.loadBalance(setOf(meta)) }
        runCurrent(); assertTrue(entered.isCompleted)
        work.cancel(); release.complete(Unit); runCurrent()
        assertEquals(0, persisted)
        assertEquals(null, scans.states.value.getValue(NetworkScanKey(meta.id, chain.id)).lastSuccessMillis)
    }

    @Test
    fun missingOrAmbiguousSelectionDoesNotReadBalancesOrReplaceLastSuccess() = runBlocking {
        val chain = solanaChain(isTestNet = false)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val meta = metaAccount(chain, account.publicKey, account.publicKey)
        for (nodes in listOf(emptyList(), chain.nodes.map { it.copy(isActive = false) }, chain.nodes + chain.nodes)) {
            val client = FakeSolanaIndexerClient(response = balancesResponse(wallet = account.address, lamports = "55"))
            val scans = NetworkScanStateStore(InMemoryPreferences())
            scans.scanSucceeded(meta.id, chain.id, jp.co.soramitsu.common.model.AssetDiscoveryCoverage.Complete, 123L)
            val updates = SolanaBalanceLoader(chain.copy(nodes = nodes), SolanaBalanceSync(client), scanStateStore = scans)
                .loadBalance(setOf(meta))
            assertTrue(updates.isEmpty()); assertTrue(client.receivedWallets.isEmpty())
            val state = scans.states.value.getValue(NetworkScanKey(meta.id, chain.id))
            assertTrue(state.isStale); assertEquals(123L, state.lastSuccessMillis)
        }
    }

    @Test
    fun balanceFailureDoesNotPersistSyntheticCredentialText() = runBlocking {
        val chain = solanaChain(isTestNet = false)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val meta = metaAccount(chain, account.publicKey, account.publicKey)
        val client = FakeSolanaIndexerClient(response = balancesResponse(wallet = account.address, lamports = "55"))
        client.balanceFailure = IllegalStateException("https://fixture.invalid/credential-marker?key=synthetic-marker")
        val scans = NetworkScanStateStore(InMemoryPreferences())
        val updates = SolanaBalanceLoader(chain, SolanaBalanceSync(client), scanStateStore = scans).loadBalance(setOf(meta))
        assertTrue(updates.isEmpty())
        assertEquals("IllegalStateException", scans.states.value.getValue(NetworkScanKey(meta.id, chain.id)).errorMessage)
    }

    @Test
    fun `one historical native account is not loaded again through the other catalog alias`() = runBlocking {
        val canonical = solanaChain(isTestNet = false)
        val historical = canonical.copy(id = UniversalWalletRegistry.solanaMainnet.chainId,
            assets = canonical.assets.map { it.copy(chainId = UniversalWalletRegistry.solanaMainnet.chainId) })
        val key = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val stored = metaAccount(historical, key.publicKey, key.publicKey).let {
            it.copy(substrateAccountId = ByteArray(32) { 4 }, substratePublicKey = ByteArray(32) { 4 })
        }
        val client = FakeSolanaIndexerClient(response = balancesResponse(wallet = key.address, lamports = "2500000000"))
        val sync = SolanaBalanceSync(client)
        val results = listOf(canonical, historical).flatMap { SolanaBalanceLoader(it, sync).loadBalance(setOf(stored)) }
        assertEquals(listOf(historical.id), results.map { it.chainId })
        assertEquals(listOf(key.address), client.receivedWallets)
        // Address compatibility remains available outside balance inventory ownership.
        assertEquals(key.address, stored.address(canonical))
    }

    @Test
    fun `two exact native accounts remain separately loadable`() = runBlocking {
        val canonical = solanaChain(isTestNet = false)
        val historical = canonical.copy(id = UniversalWalletRegistry.solanaMainnet.chainId,
            assets = canonical.assets.map { it.copy(chainId = UniversalWalletRegistry.solanaMainnet.chainId) })
        val key = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val canonicalMeta = metaAccount(canonical, key.publicKey, key.publicKey)
        val historicalMeta = metaAccount(historical, key.publicKey, key.publicKey)
        val stored = canonicalMeta.copy(chainAccounts = canonicalMeta.chainAccounts + historicalMeta.chainAccounts)
        val client = FakeSolanaIndexerClient(response = balancesResponse(wallet = key.address, lamports = "2500000000"))
        val results = listOf(canonical, historical).flatMap {
            SolanaBalanceLoader(it, SolanaBalanceSync(client)).loadBalance(setOf(stored))
        }
        assertEquals(listOf(canonical.id, historical.id), results.map { it.chainId })
    }


    @Test
    fun `RPC loader preserves frozen token value but excludes it from transferable balance without indexer metadata`() = runBlocking {
        val chain = solanaChain(isTestNet = false)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val meta = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val mint = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        val tokenAccount = SolanaTransferTransactionBuilder.deriveAssociatedTokenAccountAddress(account.address, mint)
        val endpoints = mutableListOf<String?>()
        val configured = mutableListOf<List<String>>()
        val rpc = object : SolanaRpcClient by mock(SolanaRpcClient::class.java) {
            override fun withEndpoints(rpcUrls: List<String>): SolanaRpcClient = this.also { configured += rpcUrls }
            override fun withGenesisHash(expectedGenesisHash: String): SolanaRpcClient {
                assertEquals(UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH, expectedGenesisHash)
                return this
            }
            override suspend fun balance(address: String, commitment: SolanaRpcCommitment, rpcUrl: String?): Long {
                endpoints += rpcUrl
                return 2500000000
            }
            override suspend fun tokenAccounts(address: String, programAddress: String, commitment: SolanaRpcCommitment,
                rpcUrl: String?): List<SolanaRpcTokenAccount> {
                endpoints += rpcUrl
                return if (programAddress == SolanaTransferTransactionBuilder.SPL_TOKEN_PROGRAM_ADDRESS) listOf(
                    SolanaRpcTokenAccount(tokenAccount, account.address, mint, programAddress, BigInteger("1250000"), 6, true)
                ) else emptyList()
            }
        }
        val updates = SolanaBalanceLoader(chain, SolanaRpcBalanceSource(rpc) { 1234 }).loadBalance(setOf(meta))
        val token = updates.single { it.id == mint }
        assertEquals(BigInteger("1250000"), token.freeInPlanks)
        assertEquals(token.freeInPlanks, token.miscFrozenInPlanks)
        assertEquals(token.freeInPlanks, token.feeFrozenInPlanks)
        // The selected node first, then the public mainnet failover; requests are not pinned to one endpoint.
        assertEquals(listOf(listOf(UniversalWalletRegistry.SOLANA_MAINNET_RPC_URL, "https://solana-rpc.publicnode.com",
            "https://public.rpc.solanavibestation.com")), configured)
        assertEquals(List(3) { null }, endpoints)
    }

    @Test
    fun `refused token reads update SOL and keep the last token amount while the network reads as outdated`() = runBlocking {
        val chain = solanaChain(isTestNet = false, assets = listOf(
            solanaAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false),
            solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false)
        ))
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val meta = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        var lamports = 2_500_000_000L
        var refuseTokens = false
        val rpc = object : SolanaRpcClient by mock(SolanaRpcClient::class.java) {
            override fun withEndpoints(rpcUrls: List<String>): SolanaRpcClient = this
            override fun withGenesisHash(expectedGenesisHash: String): SolanaRpcClient = this
            override suspend fun balance(address: String, commitment: SolanaRpcCommitment, rpcUrl: String?) = lamports
            override suspend fun tokenAccounts(address: String, programAddress: String, commitment: SolanaRpcCommitment,
                rpcUrl: String?): List<SolanaRpcTokenAccount> {
                if (refuseTokens) throw java.io.IOException("token accounts refused by every endpoint")
                return if (programAddress == SolanaTransferTransactionBuilder.SPL_TOKEN_PROGRAM_ADDRESS) listOf(
                    SolanaRpcTokenAccount(USDC_TOKEN_ACCOUNT, account.address, USDC_MINT, programAddress, BigInteger("42000000"), 6, false)
                ) else emptyList()
            }
            override suspend fun tokenAccountsAt(addresses: List<String>, commitment: SolanaRpcCommitment, rpcUrl: String?):
                List<SolanaRpcTokenAccount?> = throw java.io.IOException("token accounts refused by every endpoint")
        }
        val scans = NetworkScanStateStore(InMemoryPreferences())
        val stored = mutableMapOf<String, BigInteger?>()
        val loader = SolanaBalanceLoader(chain, SolanaRpcBalanceSource(rpc) { 1234 }, scanStateStore = scans)
        loader.loadBalance(setOf(meta)).forEach { stored[it.id] = it.freeInPlanks }
        assertEquals(mapOf("SOL" to BigInteger("2500000000"), USDC_MINT to BigInteger("42000000")), stored)
        val complete = scans.states.value.getValue(NetworkScanKey(meta.id, chain.id))

        lamports = 3_000_000_000L; refuseTokens = true
        val updates = loader.loadBalance(setOf(meta))
        updates.forEach { stored[it.id] = it.freeInPlanks }
        // Only SOL is updated: the token row receives no update, so its last amount is kept, never zeroed.
        assertEquals(listOf("SOL"), updates.map { it.id })
        assertEquals(mapOf("SOL" to BigInteger("3000000000"), USDC_MINT to BigInteger("42000000")), stored)
        val limited = scans.states.value.getValue(NetworkScanKey(meta.id, chain.id))
        assertTrue(limited.isStale)
        assertEquals(null, limited.errorMessage)
        assertEquals(complete.lastSuccessMillis, limited.lastSuccessMillis)
        assertEquals(jp.co.soramitsu.common.model.AssetDiscoveryCoverage.Limited, limited.coverage)

        refuseTokens = false
        assertEquals(listOf("SOL", USDC_MINT), loader.loadBalance(setOf(meta)).map { it.id }.sorted())
        assertEquals(false, scans.states.value.getValue(NetworkScanKey(meta.id, chain.id)).isStale)
    }

    @Test
    fun `without any token list a held token is read directly and the others keep their last amount`() = runBlocking {
        val usdc = solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false)
        val held = usdc.copy(id = SECOND_MINT, currencyId = SECOND_MINT)
        val silent = usdc.copy(id = THIRD_MINT, currencyId = THIRD_MINT)
        val chain = solanaChain(isTestNet = false, assets = listOf(
            solanaAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false), usdc, held, silent
        ))
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val meta = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val token2022 = jp.co.soramitsu.common.data.network.solana.SolanaTokenProgram.Token2022
        val heldAccount = SolanaTransferTransactionBuilder.deriveAssociatedTokenAccountAddress(account.address, SECOND_MINT, token2022)
        val rpc = object : SolanaRpcClient by mock(SolanaRpcClient::class.java) {
            override fun withEndpoints(rpcUrls: List<String>): SolanaRpcClient = this
            override fun withGenesisHash(expectedGenesisHash: String): SolanaRpcClient = this
            override suspend fun balance(address: String, commitment: SolanaRpcCommitment, rpcUrl: String?) = 5L
            override suspend fun tokenAccounts(address: String, programAddress: String, commitment: SolanaRpcCommitment,
                rpcUrl: String?): List<SolanaRpcTokenAccount> = throw java.io.IOException("refused")
            override suspend fun tokenAccountsAt(addresses: List<String>, commitment: SolanaRpcCommitment, rpcUrl: String?) =
                addresses.map { address ->
                    if (address != heldAccount) null
                    else SolanaRpcTokenAccount(address, account.address, SECOND_MINT, token2022.programAddress, BigInteger("41"), 6, false)
                }
        }
        val scans = NetworkScanStateStore(InMemoryPreferences())

        val updates = SolanaBalanceLoader(chain, SolanaRpcBalanceSource(rpc) { 1234 }, scanStateStore = scans,
            heldAssetIds = { metaId -> if (metaId == meta.id) setOf("SOL", SECOND_MINT, THIRD_MINT) else emptySet() })
            .loadBalance(setOf(meta))

        // USDC and the third token were not found, which proves nothing without a list: they get no update and no zero.
        assertEquals(mapOf("SOL" to BigInteger("5"), SECOND_MINT to BigInteger("41")), updates.associate { it.id to it.freeInPlanks })
        assertTrue(scans.states.value.getValue(NetworkScanKey(meta.id, chain.id)).isStale)
    }

    @Test
    fun `meta account derives solana address from chain account public key`() {
        val chain = solanaChain(isTestNet = false)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)

        assertEquals(account.address, metaAccount.address(chain))
        assertEquals(account.address, metaAccount.chainAddress(chain))
    }

    @Test
    fun `solana address resolution does not fall back to substrate account id`() {
        val chain = solanaChain(isTestNet = false)
        val metaAccount = metaAccount(
            chainAccounts = emptyMap(),
            substrateAccountId = ByteArray(32)
        )

        assertEquals(null, metaAccount.address(chain))
        assertEquals(null, metaAccount.chainAddress(chain))
    }

    @Test
    fun `loads native sol balance from validated mainnet address`() = runBlocking {
        val chain = solanaChain(isTestNet = false)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val client = FakeSolanaIndexerClient(response = balancesResponse(wallet = account.address, lamports = "2500000000"))

        val updates = SolanaBalanceLoader(chain, SolanaBalanceSync(client)).loadBalance(setOf(metaAccount))

        assertEquals(listOf(UniversalWalletRegistry.SOLANA_MAINNET_RPC_URL), client.verifiedBaseUrls)
        assertEquals(listOf(account.address), client.receivedWallets)
        assertEquals(listOf(UniversalWalletRegistry.SOLANA_MAINNET_RPC_URL), client.receivedBaseUrls)
        assertEquals(1, updates.size)
        assertEquals(chain.id, updates.single().chainId)
        assertEquals("SOL", updates.single().id)
        assertTrue(account.publicKey.contentEquals(updates.single().accountId))
        assertEquals(BigInteger("2500000000"), updates.single().freeInPlanks)
    }

    @Test
    fun `loads token balances from matching solana token mints`() = runBlocking {
        val chain = solanaChain(
            isTestNet = false,
            assets = listOf(
                solanaAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false),
                solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false)
            )
        )
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val client = FakeSolanaIndexerClient(
            response = balancesResponse(
                wallet = account.address,
                lamports = "2500000000",
                tokens = listOf(tokenBalance(account.address, USDC_MINT, USDC_TOKEN_ACCOUNT, "42000000", 6, "spl-token"))
            )
        )

        val updates = SolanaBalanceLoader(chain, SolanaBalanceSync(client))
            .loadBalance(setOf(metaAccount))
            .sortedBy { it.id }

        assertEquals(listOf(UniversalWalletRegistry.SOLANA_MAINNET_RPC_URL), client.verifiedBaseUrls)
        assertEquals(listOf("SOL", USDC_MINT), updates.map { it.id })
        assertEquals(BigInteger("2500000000"), updates[0].freeInPlanks)
        assertEquals(BigInteger("42000000"), updates[1].freeInPlanks)
        assertTrue(updates.all { account.publicKey.contentEquals(it.accountId) })
    }

    @Test
    fun `discovers positive spl and token 2022 holdings by mint without merging symbols`() = runBlocking {
        val chain = solanaChain(isTestNet = false)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val tokens = listOf(
            tokenBalance(account.address, USDC_MINT, USDC_TOKEN_ACCOUNT, "10", 6, "spl-token"),
            tokenBalance(account.address, SECOND_MINT, SECOND_TOKEN_ACCOUNT, "20", 6, "token-2022")
        )
        val client = FakeSolanaIndexerClient(
            response = balancesResponse(wallet = account.address, tokens = tokens),
            metadata = tokens.map {
                SolanaTokenMetadata(
                    mint = it.mint,
                    exists = true,
                    program = it.program,
                    decimals = it.decimals,
                    name = "Duplicate symbol token",
                    symbol = "DUP",
                    syncedAt = 1L
                )
            }
        )
        val discovered = mutableListOf<Asset>()

        val updates = SolanaBalanceLoader(
            chain,
            SolanaBalanceSync(client),
            persistDiscoveredAssets = { discovered += it }
        ).loadBalance(setOf(metaAccount))

        assertEquals(setOf(USDC_MINT, SECOND_MINT), discovered.map { it.id }.toSet())
        assertTrue(discovered.all { it.symbol == "DUP" && it.type == ChainAssetType.Unknown && it.priceId == null })
        assertEquals(setOf("SOL", USDC_MINT, SECOND_MINT), updates.map { it.id }.toSet())
    }

    @Test
    fun `aggregates multiple token accounts for the same canonical mint`() = runBlocking {
        val chain = solanaChain(isTestNet = false)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val client = FakeSolanaIndexerClient(
            response = balancesResponse(
                wallet = account.address,
                tokens = listOf(
                    tokenBalance(account.address, USDC_MINT, USDC_TOKEN_ACCOUNT, "40", 6, "spl-token"),
                    tokenBalance(account.address, USDC_MINT, SECOND_TOKEN_ACCOUNT, "2", 6, "spl-token")
                )
            )
        )

        val update = SolanaBalanceLoader(chain, SolanaBalanceSync(client))
            .loadBalance(setOf(metaAccount))
            .single { it.id == USDC_MINT }

        assertEquals(BigInteger.valueOf(42), update.freeInPlanks)
    }

    @Test
    fun `successful complete scan zeros a previously held token omitted by indexer`() = runBlocking {
        val chain = solanaChain(
            isTestNet = false,
            assets = listOf(
                solanaAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false),
                solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false)
            )
        )
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val client = FakeSolanaIndexerClient(
            response = balancesResponse(
                wallet = account.address,
                tokens = listOf(
                    tokenBalance(account.address, USDC_MINT, USDC_TOKEN_ACCOUNT, "42", 6, "spl-token")
                )
            )
        )
        val loader = SolanaBalanceLoader(chain, SolanaBalanceSync(client))

        assertEquals(
            BigInteger.valueOf(42),
            loader.loadBalance(setOf(metaAccount)).single { it.id == USDC_MINT }.freeInPlanks
        )

        client.balanceResponse = balancesResponse(wallet = account.address, tokens = emptyList())

        assertEquals(
            BigInteger.ZERO,
            loader.loadBalance(setOf(metaAccount)).single { it.id == USDC_MINT }.freeInPlanks
        )
    }

    @Test
    fun `malformed known token row fails scan and preserves last solana balances`() = runBlocking {
        val chain = solanaChain(
            isTestNet = false,
            assets = listOf(
                solanaAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false),
                solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false)
            )
        )
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val client = FakeSolanaIndexerClient(
            response = balancesResponse(
                wallet = account.address,
                lamports = "55",
                tokens = listOf(
                    tokenBalance(account.address, USDC_MINT, USDC_TOKEN_ACCOUNT, "42", 6, "spl-token")
                )
            )
        )
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = SolanaBalanceLoader(chain, SolanaBalanceSync(client), scanStateStore = scanState)

        val firstUpdates = loader.loadBalance(setOf(metaAccount))
        var storedSol = firstUpdates.single { it.id == "SOL" }.freeInPlanks
        var storedUsdc = firstUpdates.single { it.id == USDC_MINT }.freeInPlanks
        val successfulState = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))

        client.balanceResponse = balancesResponse(
            wallet = account.address,
            lamports = "0",
            tokens = listOf(
                tokenBalance(account.address, USDC_MINT, USDC_TOKEN_ACCOUNT, "-1", 6, "spl-token")
            )
        )
        loader.loadBalance(setOf(metaAccount)).forEach { update ->
            when (update.id) {
                "SOL" -> storedSol = update.freeInPlanks
                USDC_MINT -> storedUsdc = update.freeInPlanks
            }
        }

        assertEquals(BigInteger.valueOf(55), storedSol)
        assertEquals(BigInteger.valueOf(42), storedUsdc)
        val failedState = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        assertTrue(failedState.isStale)
        assertEquals(successfulState.lastSuccessMillis, failedState.lastSuccessMillis)
        assertEquals("INVALID_TOKEN_BALANCE", failedState.errorMessage)
    }

    @Test
    fun `inconsistent decimals across token accounts fail scan and preserve known balance`() = runBlocking {
        val chain = solanaChain(
            isTestNet = false,
            assets = listOf(
                solanaAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false),
                solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false)
            )
        )
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val client = FakeSolanaIndexerClient(
            response = balancesResponse(
                wallet = account.address,
                tokens = listOf(
                    tokenBalance(account.address, USDC_MINT, USDC_TOKEN_ACCOUNT, "42", 6, "spl-token")
                )
            )
        )
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = SolanaBalanceLoader(chain, SolanaBalanceSync(client), scanStateStore = scanState)

        var storedUsdc = loader.loadBalance(setOf(metaAccount))
            .single { it.id == USDC_MINT }
            .freeInPlanks
        val successfulState = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))

        client.balanceResponse = balancesResponse(
            wallet = account.address,
            tokens = listOf(
                tokenBalance(account.address, USDC_MINT, USDC_TOKEN_ACCOUNT, "40", 6, "spl-token"),
                tokenBalance(account.address, USDC_MINT, SECOND_TOKEN_ACCOUNT, "2", 9, "spl-token")
            )
        )
        loader.loadBalance(setOf(metaAccount))
            .singleOrNull { it.id == USDC_MINT }
            ?.let { storedUsdc = it.freeInPlanks }

        assertEquals(BigInteger.valueOf(42), storedUsdc)
        val failedState = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        assertTrue(failedState.isStale)
        assertEquals(successfulState.lastSuccessMillis, failedState.lastSuccessMillis)
        assertEquals("INVALID_TOKEN_BALANCE", failedState.errorMessage)
    }

    @Test
    fun `endpoint failure after success preserves last solana amount and marks scan stale`() = runBlocking {
        val chain = solanaChain(isTestNet = false)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val client = FakeSolanaIndexerClient(
            response = balancesResponse(wallet = account.address, lamports = "55")
        )
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = SolanaBalanceLoader(chain, SolanaBalanceSync(client), scanStateStore = scanState)

        var storedAmount = loader.loadBalance(setOf(metaAccount)).single { it.id == "SOL" }.freeInPlanks
        client.balanceFailure = IllegalStateException("solana endpoint down")
        loader.loadBalance(setOf(metaAccount)).singleOrNull { it.id == "SOL" }?.let {
            storedAmount = it.freeInPlanks
        }

        assertEquals(BigInteger.valueOf(55), storedAmount)
        val state = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        assertTrue(state.isStale)
        assertTrue(state.lastSuccessMillis != null)
        assertEquals("IllegalStateException", state.errorMessage)
    }

    @Test
    fun `rejects malformed solana public key before balance fetch`() = runBlocking {
        val chain = solanaChain(isTestNet = false)
        val metaAccount = metaAccount(chain, publicKey = ByteArray(31), accountId = ByteArray(31))
        val client = FakeSolanaIndexerClient()

        val updates = SolanaBalanceLoader(chain, SolanaBalanceSync(client)).loadBalance(setOf(metaAccount))

        assertTrue(updates.isEmpty())
        assertTrue(client.receivedWallets.isEmpty())
        assertTrue(client.verifiedBaseUrls.isEmpty())
    }

    @Test
    fun `loads solana devnet balance through registry network`() = runBlocking {
        val chain = solanaChain(isTestNet = true)
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        val client = FakeSolanaIndexerClient(response = balancesResponse(wallet = account.address, lamports = "1"))

        val updates = SolanaBalanceLoader(chain, SolanaBalanceSync(client)).loadBalance(setOf(metaAccount))

        assertEquals(listOf(UniversalWalletRegistry.solanaDevnet.rpcUrl), client.verifiedBaseUrls)
        assertEquals(listOf(account.address), client.receivedWallets)
        assertEquals(1, updates.size)
        assertEquals("SOL", updates.single().id)
        assertEquals(BigInteger.ONE, updates.single().freeInPlanks)
    }

    @Test
    fun `provider routes universal wallet solana chains to solana balance loader`() {
        val provider = BalanceLoaderProvider(
            chainRegistry = mock(ChainRegistry::class.java),
            remoteStorageSource = mock(RemoteStorageSource::class.java),
            ethereumRemoteSource = mock(EthereumRemoteSource::class.java),
            substrateSource = mock(SubstrateRemoteSource::class.java),
            operationDao = NoopOperationDao(),
            tonRemoteSource = mock(TonRemoteSource::class.java),
            chainsRepository = mock(ChainsRepository::class.java),
            tonSyncDataRepository = mock(TonSyncDataRepository::class.java),
            bitcoinIndexerClient = mock(BitcoinIndexerClient::class.java),
            solanaBalanceSync = SolanaBalanceSync(FakeSolanaIndexerClient()),
            irohaToriiClient = mock(IrohaToriiClient::class.java)
        )

        assertTrue(provider.invoke(solanaChain(isTestNet = false)) is SolanaBalanceLoader)
    }

    @Test
    fun `the provider names the tokens that the wallet was last shown to hold`() = runBlocking {
        val chain = solanaChain(isTestNet = false, assets = listOf(
            solanaAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false),
            solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false),
            solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id, isTestNet = false).copy(id = SECOND_MINT, currencyId = SECOND_MINT)
        ))
        val account = SolanaKeyDerivation.deriveAccount(MNEMONIC)
        val meta = metaAccount(chain, publicKey = account.publicKey, accountId = account.publicKey)
        fun row(assetId: String, chainId: String, amount: CachedNumericState<BigInteger>) =
            mock(CachedAssetRead::class.java).also {
                `when`(it.id).thenReturn(assetId)
                `when`(it.chainId).thenReturn(chainId)
                `when`(it.free).thenReturn(amount)
            }
        val rows = listOf(
            row("SOL", chain.id, CachedNumericState.Known(BigInteger.TEN)),
            row(SECOND_MINT, chain.id, CachedNumericState.Known(BigInteger.ONE)),
            row(USDC_MINT, chain.id, CachedNumericState.Known(BigInteger.ZERO)),
            row(USDC_MINT, "another network", CachedNumericState.Known(BigInteger.TEN))
        )
        val assets = mock(AssetDao::class.java)
        `when`(assets.getPortfolioBalances(meta.id)).thenReturn(rows)
        var asked: Set<String>? = null
        val source = object : SolanaBalanceSource {
            override suspend fun balances(wallet: String, network: UniversalWalletRegistry.SolanaNetwork, baseUrl: String?,
                includeTokenMetadata: Boolean, fallbackUrls: List<String>, heldMints: Set<String>): SolanaBalanceSyncResult {
                asked = heldMints
                throw java.io.IOException("offline")
            }
        }
        val provider = BalanceLoaderProvider(
            chainRegistry = mock(ChainRegistry::class.java),
            remoteStorageSource = mock(RemoteStorageSource::class.java),
            ethereumRemoteSource = mock(EthereumRemoteSource::class.java),
            substrateSource = mock(SubstrateRemoteSource::class.java),
            operationDao = NoopOperationDao(),
            tonRemoteSource = mock(TonRemoteSource::class.java),
            chainsRepository = mock(ChainsRepository::class.java),
            tonSyncDataRepository = mock(TonSyncDataRepository::class.java),
            bitcoinIndexerClient = mock(BitcoinIndexerClient::class.java),
            solanaBalanceSync = source,
            irohaToriiClient = mock(IrohaToriiClient::class.java),
            assetDao = assets
        )

        assertTrue(provider.invoke(chain).loadBalance(setOf(meta)).isEmpty())
        assertEquals(setOf(SECOND_MINT), asked)
    }

    private class FakeSolanaIndexerClient(
        response: SolanaWalletBalancesResponse = balancesResponse(),
        private val metadata: List<SolanaTokenMetadata> = emptyList()
    ) : SolanaIndexerClient {
        var balanceResponse: SolanaWalletBalancesResponse = response
        var balanceFailure: Throwable? = null
        var balanceGate: suspend () -> Unit = {}
        val verifiedBaseUrls = mutableListOf<String>()
        val receivedWallets = mutableListOf<String>()
        val receivedBaseUrls = mutableListOf<String?>()

        override suspend fun serviceInfo(baseUrl: String?): SolanaIndexerServiceInfo {
            error("Unexpected Solana service-info call")
        }

        override suspend fun verifyServiceInfo(baseUrl: String?): SolanaIndexerServiceInfo {
            verifiedBaseUrls += baseUrl.orEmpty()
            return SolanaIndexerServiceInfo(
                schemaVersion = 1,
                serviceId = "si.soramitsu.io",
                serviceName = "Solswap Indexer",
                ecosystem = "solana",
                chainId = "solana:mainnet",
                network = "mainnet",
                publicBaseUrl = "https://si.soramitsu.io",
                readOnly = true
            )
        }

        override suspend fun balances(wallet: String, baseUrl: String?): SolanaWalletBalancesResponse {
            receivedWallets += wallet
            receivedBaseUrls += baseUrl
            balanceFailure?.let { throw it }
            balanceGate()
            return balanceResponse
        }

        override suspend fun assets(wallet: String, baseUrl: String?): SolanaWalletAssetsResponse {
            error("Unexpected Solana assets call")
        }

        override suspend fun state(wallet: String, baseUrl: String?): SolanaWalletStateResponse {
            error("Unexpected Solana state call")
        }

        override suspend fun transactions(
            wallet: String,
            baseUrl: String?,
            before: String?,
            limit: Int
        ): SolanaWalletTransactionsResponse {
            error("Unexpected Solana transactions call")
        }

        override suspend fun tokenMetadata(mint: String, baseUrl: String?): SolanaTokenMetadata {
            error("Unexpected Solana metadata call")
        }

        override suspend fun tokenMetadataBatch(
            mints: List<String>,
            baseUrl: String?
        ): SolanaTokenMetadataBatchResponse = SolanaTokenMetadataBatchResponse(
            total = mints.size,
            syncedAt = 1L,
            tokens = metadata.filter { it.mint in mints }
        )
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
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        fun balancesResponse(
            wallet: String = "HAgk14JpMQLgt6rVgv7cBQFJWFto5Dqxi472uT3DKpqk",
            lamports: String = "0",
            tokens: List<SolanaTokenBalance> = emptyList()
        ): SolanaWalletBalancesResponse {
            return SolanaWalletBalancesResponse(
                wallet = wallet,
                native = SolanaNativeBalance(lamports = lamports, uiAmountString = "0"),
                tokens = tokens,
                total = tokens.size + 1,
                syncedAt = 1_710_000_000_000L
            )
        }

        fun tokenBalance(
            owner: String,
            mint: String,
            accountAddress: String,
            amount: String,
            decimals: Int,
            program: String
        ): SolanaTokenBalance {
            return SolanaTokenBalance(
                accountAddress = accountAddress,
                mint = mint,
                owner = owner,
                program = program,
                programId = if (program == "token-2022") {
                    "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"
                } else {
                    "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
                },
                amount = amount,
                decimals = decimals,
                uiAmountString = amount
            )
        }

        fun metaAccount(
            chain: Chain,
            publicKey: ByteArray,
            accountId: ByteArray
        ): MetaAccount {
            return metaAccount(
                chainAccounts = mapOf(
                    chain.id to MetaAccount.ChainAccount(
                        metaId = 1,
                        chain = chain,
                        publicKey = publicKey,
                        accountId = accountId,
                        cryptoType = CryptoType.ED25519,
                        accountName = "Solana"
                    )
                )
            )
        }

        fun metaAccount(
            chainAccounts: Map<String, MetaAccount.ChainAccount>,
            substrateAccountId: ByteArray? = null
        ): MetaAccount {
            return MetaAccount(
                id = 1,
                chainAccounts = chainAccounts,
                favoriteChains = emptyMap(),
                substratePublicKey = substrateAccountId,
                substrateCryptoType = CryptoType.SR25519,
                substrateAccountId = substrateAccountId,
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

        fun solanaChain(
            isTestNet: Boolean,
            assets: List<Asset>? = null
        ): Chain {
            val network = if (isTestNet) UniversalWalletRegistry.solanaDevnet else UniversalWalletRegistry.solanaMainnet

            return Chain(
                id = network.id,
                paraId = null,
                rank = null,
                name = network.name,
                minSupportedVersion = null,
                assets = assets ?: listOf(solanaAsset(network.id, isTestNet)),
                nodes = listOf(jp.co.soramitsu.core.models.ChainNode(network.rpcUrl, "Selected fixture", true, true)),
                explorers = emptyList(),
                externalApi = Chain.ExternalApi(
                    staking = null,
                    history = Chain.ExternalApi.Section(
                        Chain.ExternalApi.Section.Type.SOLANA,
                        network.indexerBaseUrl
                    ),
                    crowdloans = null
                ),
                icon = "",
                addressPrefix = 0,
                isEthereumBased = false,
                isTestNet = isTestNet,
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

        fun solanaAsset(chainId: String, isTestNet: Boolean): Asset {
            return Asset(
                id = "SOL",
                name = "Solana",
                symbol = "SOL",
                iconUrl = "",
                chainId = chainId,
                chainName = "Solana",
                chainIcon = null,
                isTestNet = isTestNet,
                priceId = null,
                precision = 9,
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

        fun solanaTokenAsset(chainId: String, isTestNet: Boolean): Asset {
            return Asset(
                id = USDC_MINT,
                name = "USD Coin",
                symbol = "USDC",
                iconUrl = "",
                chainId = chainId,
                chainName = "Solana",
                chainIcon = null,
                isTestNet = isTestNet,
                priceId = null,
                precision = 6,
                staking = Asset.StakingType.UNSUPPORTED,
                purchaseProviders = null,
                supportStakingPool = false,
                isUtility = false,
                type = ChainAssetType.Normal,
                currencyId = USDC_MINT,
                existentialDeposit = null,
                color = null,
                isNative = false
            )
        }

        const val USDC_MINT = "So11111111111111111111111111111111111111112"
        const val USDC_TOKEN_ACCOUNT = "9xQeWvG816bUx9EPfQ4vF5xXw4wa9VFeTuzA7h4sFnH"
        const val SECOND_MINT = "4k3Dyjzvzp8eMZWUXbBCjEvwSkkk59S5i7Twj9EonXy7"
        const val THIRD_MINT = "DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263"
        const val SECOND_TOKEN_ACCOUNT = "11111111111111111111111111111111"
    }
}
