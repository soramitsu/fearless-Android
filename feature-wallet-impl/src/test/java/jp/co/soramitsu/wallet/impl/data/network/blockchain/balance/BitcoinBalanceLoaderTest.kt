package jp.co.soramitsu.wallet.impl.data.network.blockchain.balance

import com.google.gson.JsonPrimitive
import java.math.BigInteger
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraStats
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransaction
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransactionInput
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransactionOutput
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTxStatus
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraUtxo
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinTransactionHistorySync
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSync
import jp.co.soramitsu.common.data.network.solana.SolanaIndexerClient
import jp.co.soramitsu.common.data.secrets.v3.SubstrateSecrets
import jp.co.soramitsu.common.data.storage.WalletSelectionEpoch
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.model.NetworkScanKey
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.BitcoinKeyDerivation
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.coredb.model.OperationLocal
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.TonSyncDataRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.runtime.storage.source.RemoteStorageSource
import jp.co.soramitsu.wallet.api.data.BalanceLoader
import jp.co.soramitsu.wallet.impl.data.historySource.BitcoinHistorySource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SubstrateRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.subquery.ExplorerOnlyHistoryException
import jp.co.soramitsu.wallet.impl.domain.interfaces.TransactionFilter
import jp.co.soramitsu.wallet.impl.domain.model.Operation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

class BitcoinBalanceLoaderTest {

    // Secrets are read only in an unlocked session (4.3.2); these tests run unlocked.
    @org.junit.Before
    fun unlockWalletSession() = jp.co.soramitsu.common.data.storage.pin.WalletSessionLock.unlock()

    @org.junit.After
    fun lockWalletSession() = jp.co.soramitsu.common.data.storage.pin.WalletSessionLock.lock()

    @Test
    fun checkedPasswordRootFindsLaterDepositsAndChangeInBalancesAndHistory() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val password = "public-vector"
        val primary = BitcoinKeyDerivation.deriveAccount(MNEMONIC, password)
        val user = metaAccount(chain, primary.publicKey, ACCOUNT_ID)
        val accounts = mock(AccountRepository::class.java)
        val words = SubstrateSecrets(BaseKeypair(ByteArray(32), ByteArray(32)), ByteArray(16),
            substrateDerivationPath = "///$password")
        org.mockito.Mockito.`when`(accounts.getSelectedMetaAccount()).thenReturn(user)
        org.mockito.Mockito.`when`(accounts.getSubstrateSecrets(user.id)).thenReturn(words)
        val later = BitcoinKeyDerivation.deriveKey(MNEMONIC, password, "m/84'/0'/0'/0/1").address
        val change = BitcoinKeyDerivation.deriveKey(MNEMONIC, password, "m/84'/0'/0'/1/0").address
        val client = FakeBitcoinIndexerClient()
        val empty = BitcoinEsploraStats(0, 0, 0, 0, 0)
        client.lookup = { address ->
            val stats = when (address) {
                later -> BitcoinEsploraStats(1, 10_000, 1, 10_000, 2)
                change -> BitcoinEsploraStats(1, 3_850, 0, 0, 1)
                else -> empty
            }
            BitcoinEsploraAddress(address, stats, empty)
        }
        client.addressResponse = client.lookup!!.invoke(change)
        val update = BitcoinBalanceLoader(chain, client, accountRepository = accounts).loadBalance(setOf(user)).single()
        assertEquals(BigInteger.valueOf(3_850), update.freeInPlanks)
        assertEquals(BigInteger.ZERO, update.miscFrozenInPlanks)
        assertTrue(MAINNET_ADDRESS !in client.receivedAddresses)
        assertTrue(client.receivedAddresses.containsAll(listOf(primary.firstReceiveAddress, later, change)))
        val payment = BitcoinEsploraTransaction(
            "a".repeat(64), BitcoinEsploraTxStatus(true, blockHeight = 100, blockTime = 1_710_000_000),
            fee = 150,
            vin = listOf(BitcoinEsploraTransactionInput(BitcoinEsploraTransactionOutput(later, JsonPrimitive(10_000)))),
            vout = listOf(BitcoinEsploraTransactionOutput(change, JsonPrimitive(3_850)),
                BitcoinEsploraTransactionOutput(MAINNET_ADDRESS, JsonPrimitive(6_000)))
        )
        client.history = { address -> if (address == later || address == change) listOf(payment) else emptyList() }
        val source = BitcoinHistorySource(BitcoinTransactionHistorySync(client), "https://bitcoin.example/api", accounts)
        val page = source.getOperations(100, null, setOf(TransactionFilter.TRANSFER), ACCOUNT_ID,
            chain, chain.assets.single(), primary.firstReceiveAddress)
        val operation = page.items.single()
        assertEquals(primary.firstReceiveAddress, operation.address)
        val transfer = operation.type as Operation.Type.Transfer
        assertEquals(MAINNET_ADDRESS, transfer.receiver)
        assertEquals(primary.firstReceiveAddress, transfer.sender)
        assertEquals(BigInteger.valueOf(6_000), transfer.amount)
        assertEquals(BigInteger.valueOf(150), transfer.fee)
        assertTrue(MAINNET_ADDRESS !in client.receivedAddresses)
    }

    @Test
    fun aLegacyAccountMatchesTheEmptyPassphraseAndStopsWhenLockedOrReselected() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val user = metaAccount(chain, BitcoinKeyDerivation.deriveAccount(MNEMONIC).publicKey, ACCOUNT_ID)
        val accounts = mock(AccountRepository::class.java)
        val words = SubstrateSecrets(BaseKeypair(ByteArray(32), ByteArray(32)), ByteArray(16),
            substrateDerivationPath = "///public-vector")
        org.mockito.Mockito.`when`(accounts.getSelectedMetaAccount()).thenReturn(user)
        org.mockito.Mockito.`when`(accounts.getSubstrateSecrets(user.id)).thenReturn(words)
        val client = FakeBitcoinIndexerClient()
        val loader = BitcoinBalanceLoader(chain, client, accountRepository = accounts)
        client.lookup = {
            WalletSessionLock.lock()
            client.addressResponse
        }
        assertTrue(loader.loadBalance(setOf(user)).isEmpty())
        assertEquals(listOf(MAINNET_ADDRESS), client.receivedAddresses)
        WalletSessionLock.unlock()
        client.lookup = {
            WalletSelectionEpoch.beginChange()
            WalletSelectionEpoch.endChange()
            client.addressResponse
        }
        val source = BitcoinHistorySource(BitcoinTransactionHistorySync(client), "https://bitcoin.example/api", accounts)
        suspend fun load() = source.getOperations(100, null, setOf(TransactionFilter.TRANSFER), ACCOUNT_ID,
            chain, chain.assets.single(), MAINNET_ADDRESS)
        assertTrue(runCatching { load() }.exceptionOrNull() is ExplorerOnlyHistoryException)
        assertEquals(listOf(MAINNET_ADDRESS, MAINNET_ADDRESS), client.receivedAddresses)
        WalletSessionLock.lock()
        org.mockito.Mockito.clearInvocations(accounts)
        assertTrue(runCatching { load() }.exceptionOrNull() is ExplorerOnlyHistoryException)
        org.mockito.Mockito.verifyNoInteractions(accounts)
        assertEquals(2, client.receivedAddresses.size)
    }

    @Test
    fun staleAccountIdsAndPartialIndexerResponsesNeverReplaceCachedHistory() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val user = metaAccount(chain, BitcoinKeyDerivation.deriveAccount(MNEMONIC).publicKey, ACCOUNT_ID)
        val accounts = mock(AccountRepository::class.java)
        org.mockito.Mockito.`when`(accounts.getSelectedMetaAccount()).thenReturn(user)
        val client = FakeBitcoinIndexerClient()
        val source = BitcoinHistorySource(BitcoinTransactionHistorySync(client), "https://bitcoin.example/api", accounts)
        suspend fun load(id: ByteArray) = source.getOperations(100, null, setOf(TransactionFilter.TRANSFER), id,
            chain, chain.assets.single(), MAINNET_ADDRESS)
        assertTrue(runCatching { load(ByteArray(32)) }.exceptionOrNull() is ExplorerOnlyHistoryException)
        org.mockito.Mockito.verify(accounts, org.mockito.Mockito.never()).getChainAccountSecrets(user.id, chain.id)
        client.history = { address ->
            assertEquals(MAINNET_ADDRESS, address)
            emptyList()
        }
        assertTrue(load(ACCOUNT_ID).items.isEmpty())
        client.history = { throw IllegalArgumentException("unavailable") }
        assertTrue(runCatching { load(ACCOUNT_ID) }.exceptionOrNull() is ExplorerOnlyHistoryException)
        client.history = { throw kotlinx.coroutines.CancellationException() }
        assertTrue(runCatching { load(ACCOUNT_ID) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun `other historical catalog alias does not query or duplicate this exact native account`() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val alias = chain.copy(id = UniversalWalletRegistry.bitcoinMainnet.chainId,
            assets = chain.assets.map { it.copy(chainId = UniversalWalletRegistry.bitcoinMainnet.chainId) })
        val key = BitcoinKeyDerivation.deriveAccount(MNEMONIC)
        val stored = metaAccount(chain, key.publicKey, key.publicKey)
        val client = mock(BitcoinIndexerClient::class.java)
        assertTrue(BitcoinBalanceLoader(alias, client).loadBalance(setOf(stored)).isEmpty())
        org.mockito.Mockito.verifyNoInteractions(client)
    }


    @Test
    fun `a locked wallet reads no root secret until the PIN, and view-only reads none at all`() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val account = BitcoinKeyDerivation.deriveAccount(MNEMONIC, network = BitcoinKeyDerivation.Network.Mainnet)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = ACCOUNT_ID)
        val client = FakeBitcoinIndexerClient(
            addressResponse = BitcoinEsploraAddress(MAINNET_ADDRESS, BitcoinEsploraStats(1, 1_000, 0, 0, 1), BitcoinEsploraStats(0, 0, 0, 0, 0))
        )
        val repository = org.mockito.Mockito.mock(jp.co.soramitsu.account.api.domain.interfaces.AccountRepository::class.java)
        val loader = BitcoinBalanceLoader(chain, client, accountRepository = repository)
        jp.co.soramitsu.common.data.storage.pin.WalletSessionLock.lock()

        val pending = kotlinx.coroutines.withTimeoutOrNull(300) { loader.loadBalance(setOf(metaAccount)) }
        assertEquals(null, pending)
        org.mockito.Mockito.verifyNoInteractions(repository)

        jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess.enter()
        try {
            val viewOnly = loader.loadBalance(setOf(metaAccount))
            assertEquals(1, viewOnly.size)
            org.mockito.Mockito.verifyNoInteractions(repository)
        } finally {
            jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess.pinResetCompleted()
        }
    }

    @Test
    fun `loads native bitcoin balance from validated mainnet address`() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val account = BitcoinKeyDerivation.deriveAccount(MNEMONIC, network = BitcoinKeyDerivation.Network.Mainnet)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = ACCOUNT_ID)
        val client = FakeBitcoinIndexerClient(
            addressResponse = BitcoinEsploraAddress(
                address = MAINNET_ADDRESS,
                chainStats = BitcoinEsploraStats(1, 1_500, 1, 300, 2),
                mempoolStats = BitcoinEsploraStats(1, 200, 1, 50, 2)
            )
        )

        val updates = BitcoinBalanceLoader(chain, client).loadBalance(setOf(metaAccount))

        assertEquals(listOf(MAINNET_ADDRESS), client.receivedAddresses)
        assertEquals(listOf(BitcoinIndexerRoutes.Network.Mainnet), client.receivedNetworks)
        assertEquals(listOf(UniversalWalletRegistry.BITCOIN_MAINNET_INDEXER_BASE_URL), client.receivedBaseUrls)
        assertEquals(1, updates.size)
        assertEquals(chain.id, updates.single().chainId)
        assertEquals("BTC", updates.single().id)
        assertTrue(ACCOUNT_ID.contentEquals(updates.single().accountId))
        assertEquals(BigInteger.valueOf(1_350), updates.single().freeInPlanks)
        assertEquals(BigInteger.valueOf(150), updates.single().miscFrozenInPlanks)
        assertEquals(BigInteger.valueOf(150), updates.single().feeFrozenInPlanks)
    }

    @Test
    fun `unconfirmed outgoing spend refreshes a nonnegative total instead of leaving stale funds`() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val account = BitcoinKeyDerivation.deriveAccount(MNEMONIC)
        val meta = metaAccount(chain, publicKey = account.publicKey, accountId = ACCOUNT_ID)
        val client = FakeBitcoinIndexerClient(addressResponse = BitcoinEsploraAddress(MAINNET_ADDRESS,
            BitcoinEsploraStats(1, 1000, 0, 0, 1), BitcoinEsploraStats(0, 0, 1, 700, 1)))
        val scan = NetworkScanStateStore(InMemoryPreferences())
        val updates = BitcoinBalanceLoader(chain, client, scanStateStore = scan).loadBalance(setOf(meta))
        assertEquals(BigInteger.valueOf(300), updates.single().freeInPlanks)
        assertTrue(!scan.states.value.getValue(NetworkScanKey(meta.id, chain.id)).isStale)
        client.addressResponse = client.addressResponse!!.copy(mempoolStats = BitcoinEsploraStats(0, 0, 1, 1001, 1))
        assertTrue(BitcoinBalanceLoader(chain, client).loadBalance(setOf(meta)).isEmpty())
    }

    @Test
    fun `rejects malformed bitcoin public key before balance fetch`() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val metaAccount = metaAccount(chain, publicKey = ByteArray(32), accountId = ACCOUNT_ID)
        val client = FakeBitcoinIndexerClient()

        val updates = BitcoinBalanceLoader(chain, client).loadBalance(setOf(metaAccount))

        assertTrue(updates.isEmpty())
        assertTrue(client.receivedAddresses.isEmpty())
    }

    @Test
    fun `negative bitcoin payload preserves cached balance and cannot remain fresh`() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val account = BitcoinKeyDerivation.deriveAccount(MNEMONIC, network = BitcoinKeyDerivation.Network.Mainnet)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = ACCOUNT_ID)
        val client = FakeBitcoinIndexerClient(
            addressResponse = BitcoinEsploraAddress(
                address = MAINNET_ADDRESS,
                chainStats = BitcoinEsploraStats(1, 80, 0, 0, 1),
                mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
            )
        )
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = BitcoinBalanceLoader(chain, client, scanStateStore = scanState)

        var storedAmount = loader.loadBalance(setOf(metaAccount)).single().freeInPlanks
        val successfulState = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        assertTrue(!successfulState.isStale)
        client.addressResponse = BitcoinEsploraAddress(
            address = MAINNET_ADDRESS,
            chainStats = BitcoinEsploraStats(1, 100, 1, 200, 2),
            mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
        )
        loader.loadBalance(setOf(metaAccount)).singleOrNull()?.let { storedAmount = it.freeInPlanks }

        assertEquals(BigInteger.valueOf(80), storedAmount)
        assertEquals(listOf(MAINNET_ADDRESS, MAINNET_ADDRESS), client.receivedAddresses)
        val failedState = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        assertTrue(failedState.isStale)
        assertEquals(successfulState.lastSuccessMillis, failedState.lastSuccessMillis)
        assertEquals("Invalid Bitcoin balance payload", failedState.errorMessage)
    }

    @Test
    fun `valid authoritative bitcoin zero replaces prior balance and remains fresh`() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val account = BitcoinKeyDerivation.deriveAccount(MNEMONIC, network = BitcoinKeyDerivation.Network.Mainnet)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = ACCOUNT_ID)
        val client = FakeBitcoinIndexerClient(
            addressResponse = BitcoinEsploraAddress(
                address = MAINNET_ADDRESS,
                chainStats = BitcoinEsploraStats(1, 80, 0, 0, 1),
                mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
            )
        )
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = BitcoinBalanceLoader(chain, client, scanStateStore = scanState)

        assertEquals(BigInteger.valueOf(80), loader.loadBalance(setOf(metaAccount)).single().freeInPlanks)
        client.addressResponse = BitcoinEsploraAddress(
            address = MAINNET_ADDRESS,
            chainStats = BitcoinEsploraStats(0, 0, 0, 0, 0),
            mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
        )

        assertEquals(BigInteger.ZERO, loader.loadBalance(setOf(metaAccount)).single().freeInPlanks)
        val state = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        assertTrue(!state.isStale)
        assertTrue(state.errorMessage == null)
        assertTrue(state.lastSuccessMillis != null)
    }

    @Test
    fun `endpoint failure after success preserves last bitcoin amount and marks scan stale`() = runBlocking {
        val chain = bitcoinChain(isTestNet = false)
        val account = BitcoinKeyDerivation.deriveAccount(MNEMONIC, network = BitcoinKeyDerivation.Network.Mainnet)
        val metaAccount = metaAccount(chain, publicKey = account.publicKey, accountId = ACCOUNT_ID)
        val client = FakeBitcoinIndexerClient(
            addressResponse = BitcoinEsploraAddress(
                address = MAINNET_ADDRESS,
                chainStats = BitcoinEsploraStats(1, 80, 0, 0, 1),
                mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
            )
        )
        val scanState = NetworkScanStateStore(InMemoryPreferences())
        val loader = BitcoinBalanceLoader(chain, client, scanStateStore = scanState)

        var storedAmount = loader.loadBalance(setOf(metaAccount)).single().freeInPlanks
        client.addressFailure = IllegalStateException("bitcoin endpoint down")
        loader.loadBalance(setOf(metaAccount)).singleOrNull()?.let { storedAmount = it.freeInPlanks }

        assertEquals(BigInteger.valueOf(80), storedAmount)
        val state = scanState.states.value.getValue(NetworkScanKey(metaAccount.id, chain.id))
        assertTrue(state.isStale)
        assertTrue(state.lastSuccessMillis != null)
        assertEquals("bitcoin endpoint down", state.errorMessage)
    }

    @Test
    fun `provider routes universal wallet bitcoin chains to bitcoin balance loader`() {
        val provider = BalanceLoaderProvider(
            chainRegistry = mock(ChainRegistry::class.java),
            remoteStorageSource = mock(RemoteStorageSource::class.java),
            ethereumRemoteSource = mock(EthereumRemoteSource::class.java),
            substrateSource = mock(SubstrateRemoteSource::class.java),
            operationDao = NoopOperationDao(),
            tonRemoteSource = mock(TonRemoteSource::class.java),
            chainsRepository = mock(ChainsRepository::class.java),
            tonSyncDataRepository = mock(TonSyncDataRepository::class.java),
            bitcoinIndexerClient = FakeBitcoinIndexerClient(),
            solanaBalanceSync = SolanaBalanceSync(mock(SolanaIndexerClient::class.java)),
            irohaToriiClient = mock(IrohaToriiClient::class.java)
        )

        assertTrue(provider.invoke(bitcoinChain(isTestNet = false)) is BitcoinBalanceLoader)
    }

    private class FakeBitcoinIndexerClient(
        addressResponse: BitcoinEsploraAddress = BitcoinEsploraAddress(
            address = MAINNET_ADDRESS,
            chainStats = BitcoinEsploraStats(0, 0, 0, 0, 0),
            mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
        )
    ) : BitcoinIndexerClient {
        var addressResponse: BitcoinEsploraAddress = addressResponse
        var lookup: ((String) -> BitcoinEsploraAddress)? = null
        var history: ((String) -> List<BitcoinEsploraTransaction>)? = null
        var addressFailure: Throwable? = null
        val receivedAddresses = mutableListOf<String>()
        val receivedNetworks = mutableListOf<BitcoinIndexerRoutes.Network>()
        val receivedBaseUrls = mutableListOf<String?>()

        override suspend fun address(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): BitcoinEsploraAddress {
            receivedAddresses += address
            receivedNetworks += network
            receivedBaseUrls += baseUrl

            addressFailure?.let { throw it }

            return lookup?.invoke(address) ?: addressResponse
        }

        override suspend fun utxos(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): List<BitcoinEsploraUtxo> = if (addressResponse.totalSats <= 0) emptyList() else listOf(
            BitcoinEsploraUtxo("a".repeat(64), 0, addressResponse.totalSats.coerceAtMost(addressResponse.confirmedSats),
                jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTxStatus(true)))

        override suspend fun transactions(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?,
            lastSeenTxid: String?,
            mempool: Boolean
        ): List<BitcoinEsploraTransaction> = history?.invoke(address) ?: error("Unexpected transactions call")

        override suspend fun feeEstimates(
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): Map<String, Double> = error("Unexpected fee estimates call")

        override suspend fun broadcastTransaction(
            txHex: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): String = error("Unexpected broadcast call")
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
        const val MAINNET_ADDRESS = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
        val ACCOUNT_ID = ByteArray(32) { 9 }

        fun metaAccount(
            chain: Chain,
            publicKey: ByteArray,
            accountId: ByteArray
        ): MetaAccount {
            return MetaAccount(
                id = 1,
                chainAccounts = mapOf(
                    chain.id to MetaAccount.ChainAccount(
                        metaId = 1,
                        chain = chain,
                        publicKey = publicKey,
                        accountId = accountId,
                        cryptoType = CryptoType.ECDSA,
                        accountName = "Bitcoin"
                    )
                ),
                favoriteChains = emptyMap(),
                substratePublicKey = null,
                substrateCryptoType = CryptoType.SR25519,
                substrateAccountId = null,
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

        fun bitcoinChain(isTestNet: Boolean): Chain {
            val network = if (isTestNet) UniversalWalletRegistry.bitcoinTestnet else UniversalWalletRegistry.bitcoinMainnet

            return Chain(
                id = network.id,
                paraId = null,
                rank = null,
                name = network.name,
                minSupportedVersion = null,
                assets = listOf(bitcoinAsset(network.id, isTestNet)),
                nodes = emptyList(),
                explorers = emptyList(),
                externalApi = Chain.ExternalApi(
                    staking = null,
                    history = Chain.ExternalApi.Section(
                        Chain.ExternalApi.Section.Type.BITCOIN,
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

        fun bitcoinAsset(chainId: String, isTestNet: Boolean): Asset {
            return Asset(
                id = "BTC",
                name = "Bitcoin",
                symbol = "BTC",
                iconUrl = "",
                chainId = chainId,
                chainName = "Bitcoin",
                chainIcon = null,
                isTestNet = isTestNet,
                priceId = null,
                precision = 8,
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
