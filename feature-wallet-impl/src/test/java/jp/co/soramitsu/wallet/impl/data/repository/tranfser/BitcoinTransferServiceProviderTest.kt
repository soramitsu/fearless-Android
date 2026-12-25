package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraStats
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransaction
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTxStatus
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraUtxo
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountAssetListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountAssetListResponse
import jp.co.soramitsu.irohaconnect.api.IrohaNativePayments
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountHistoryPage
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountListResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaAssetDefinitionListResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaPipelineTransactionStatus
import jp.co.soramitsu.common.data.network.iroha.IrohaPipelineTransactionStatusResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiRoutes
import jp.co.soramitsu.common.data.network.iroha.IrohaTransactionSubmissionPayload
import jp.co.soramitsu.common.data.network.iroha.IrohaTransactionSubmissionReceipt
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import jp.co.soramitsu.common.data.network.NetworkApiCreator
import jp.co.soramitsu.common.data.network.WalletProviderPool
import jp.co.soramitsu.common.data.network.send.PendingWalletSend
import jp.co.soramitsu.common.data.network.solana.RetrofitSolanaRpcClient
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSync
import jp.co.soramitsu.common.data.network.solana.SolanaBroadcastException
import jp.co.soramitsu.common.data.network.solana.SolanaBroadcastOptions
import jp.co.soramitsu.common.data.network.solana.SolanaRpcApi
import jp.co.soramitsu.common.data.network.solana.SolanaSignatureOutcome
import jp.co.soramitsu.common.data.network.solana.SolanaFeeForMessageResponse
import jp.co.soramitsu.common.data.network.solana.SolanaIndexerClient
import jp.co.soramitsu.common.data.network.solana.SolanaIndexerServiceInfo
import jp.co.soramitsu.common.data.network.solana.SolanaLatestBlockhash
import jp.co.soramitsu.common.data.network.solana.SolanaLatestBlockhashResponse
import jp.co.soramitsu.common.data.network.solana.SolanaNativeBalance
import jp.co.soramitsu.common.data.network.solana.SolanaRpcClient
import jp.co.soramitsu.common.data.network.solana.SolanaRpcCommitment
import jp.co.soramitsu.common.data.network.solana.SolanaRpcContext
import jp.co.soramitsu.common.data.network.solana.SolanaSimulationOptions
import jp.co.soramitsu.common.data.network.solana.SolanaSimulationResponse
import jp.co.soramitsu.common.data.network.solana.SolanaSimulationValue
import jp.co.soramitsu.common.data.network.solana.SolanaTokenMetadata
import jp.co.soramitsu.common.data.network.solana.SolanaTokenMetadataBatchResponse
import jp.co.soramitsu.common.data.network.solana.SolanaTokenBalance
import jp.co.soramitsu.common.data.network.solana.SolanaTokenProgram
import jp.co.soramitsu.common.data.network.solana.SolanaTransferTransactionBuilder
import jp.co.soramitsu.common.data.network.solana.SolanaWalletAssetsResponse
import jp.co.soramitsu.common.data.network.solana.SolanaWalletBalancesResponse
import jp.co.soramitsu.common.data.network.solana.SolanaWalletStateResponse
import jp.co.soramitsu.common.data.network.solana.SolanaWalletTransactionsResponse
import jp.co.soramitsu.common.data.network.ton.AccountStatus
import jp.co.soramitsu.common.data.network.ton.SendBlockchainMessageRequest
import jp.co.soramitsu.common.data.network.ton.TonAccountData
import jp.co.soramitsu.common.data.secrets.v3.SubstrateSecrets
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.BitcoinKeyDerivation
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.common.utils.IrohaDataModel
import jp.co.soramitsu.common.utils.IrohaKeyDerivation
import jp.co.soramitsu.common.utils.SolanaKeyDerivation
import jp.co.soramitsu.common.utils.SolanaSigner
import jp.co.soramitsu.common.utils.TonKeyDerivation
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.extrinsic.keypair_provider.SingleKeypairProvider
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.coredb.dao.AssetDao
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.fearless_utils.encrypt.mnemonic.MnemonicCreator
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.common.di.modules.NetworkModule
import jp.co.soramitsu.testshared.any
import jp.co.soramitsu.testshared.eq
import jp.co.soramitsu.testshared.network.DroppingServer
import jp.co.soramitsu.testshared.whenever
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SubstrateRemoteSource
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import jp.co.soramitsu.common.utils.v4r2tonAddress
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.mockito.Mockito.mock
import retrofit2.HttpException
import retrofit2.Response
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import jp.co.soramitsu.common.data.network.send.WalletSendJournal
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.data.network.solana.SolanaRpcAccountInfo
import jp.co.soramitsu.common.data.network.solana.SolanaRpcTokenAccount
import jp.co.soramitsu.common.data.network.solana.SolanaRpcSignatureStatus
import jp.co.soramitsu.common.data.network.solana.SolanaPublicKeyCodec
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.ArgumentMatchers.anySet
import org.mockito.ArgumentMatchers.anyString
import java.util.UUID
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Base64

class BitcoinTransferServiceProviderTest {
    @Test
    fun `wrapped recovery only scans approved accounts and cannot reuse an old review`() = runBlocking {
        val chain = bitcoinChain()
        val meta = bitcoinMetaAccount(chain)
        val preferences = testPreferences()
        val settings = jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts(preferences)
        fun selection() = settings.read(meta.id, chain.id, MAINNET_ADDRESS)
        val wrapped = "37VucYSaXLCAsxYyAPfbSi9eh4iEcbShgf"
        val client = FakeBitcoinIndexerClient(funded = mapOf(wrapped to 100_000))
        val service = provider(accountRepository(meta, MNEMONIC), bitcoinIndexerClient = client, wrappedAccounts = settings).provide(chain)
        fun intent() = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal("0.0005"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        assertTrue(runCatching { service.getTransferFee(intent()) }.isFailure)
        assertEquals(0, client.wrappedReads)
        val original = selection()
        settings.toggle(original)
        assertTrue(runCatching { settings.toggle(original) }.isFailure)
        assertTrue(jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts(preferences).read(meta.id, chain.id, MAINNET_ADDRESS).enabled)
        assertTrue(!settings.read(meta.id + 1, chain.id, MAINNET_ADDRESS).enabled)
        assertTrue(!settings.read(meta.id, "testnet", MAINNET_ADDRESS).enabled)
        assertTrue(!settings.read(meta.id, chain.id, MAINNET_RECIPIENT).enabled)
        val lock = jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
        val locked = lock.isLocked()
        try {
            lock.lock()
            assertTrue(runCatching { service.getTransferFee(intent()) }.isFailure)
            assertEquals(0, client.wrappedReads)
            lock.unlock()
            val payment = intent()
            val fee = service.getTransferFee(payment)
            assertTrue(client.wrappedReads > 0)
            assertEquals(0, BigDecimal("0.00000328").compareTo(fee))
            settings.toggle(selection())
            settings.toggle(selection())
            assertTrue(runCatching { service.transfer(payment.copy(estimateFee = fee)) }.isFailure)
            assertEquals(0, client.broadcastCalls)
            val fresh = intent()
            service.transfer(fresh.copy(estimateFee = service.getTransferFee(fresh)))
            assertEquals(1, client.broadcastCalls)
            assertTrue(requireNotNull(client.lastBroadcastTxHex).contains("17160014"))
        } finally {
            if (locked) lock.lock() else lock.unlock()
        }
    }

    @Test
    fun `bitcoin max and dust absorbed sends do not require a nonexistent change output`() = runBlocking {
        for (max in listOf(true, false)) {
            val chain = bitcoinChain(); val client = FakeBitcoinIndexerClient()
            val service = provider(accountRepository(bitcoinMetaAccount(chain), MNEMONIC), bitcoinIndexerClient = client).provide(chain)
            val intent = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal("0.00099750"), chain.assets.single(),
                quoteId = UUID.randomUUID().toString(), sendMax = max)
            val amount = if (max) service.getTransferMaxAmount(intent) else intent.amount
            val fee = service.getTransferFee(intent)
            assertEquals(0, BigDecimal("0.001").compareTo(amount + fee))
            assertEquals(64, service.transfer(intent.copy(amount = amount, estimateFee = fee)).length)
            assertEquals(1, client.broadcastCalls)
        }
    }


    @Test
    fun `view only unlock cannot quote or retry a retained native payment`() = runBlocking {
        val chain = bitcoinChain(); val client = FakeBitcoinIndexerClient()
        val service = provider(accountRepository(bitcoinMetaAccount(chain), MNEMONIC), bitcoinIndexerClient = client).provide(chain)
        val intent = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal("0.0005"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        val fee = service.getTransferFee(intent)
        service.transfer(intent.copy(estimateFee = fee))
        val calls = client.broadcastCalls
        jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess.enter()
        try {
            assertTrue(runCatching { service.getTransferFee(intent) }.isFailure)
            assertTrue(runCatching { service.transfer(intent.copy(estimateFee = fee)) }.isFailure)
            assertEquals(calls, client.broadcastCalls)
        } finally { jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess.pinResetCompleted() }
    }

    @Test
    fun `bitcoin provider signs the reviewed fee and own change then keeps ambiguous retry bytes`() = runBlocking {
        val chain = bitcoinChain(); val client = FakeBitcoinIndexerClient()
        val service = provider(accountRepository(bitcoinMetaAccount(chain), MNEMONIC), bitcoinIndexerClient = client).provide(chain)
        assertTrue(service is BitcoinTransferService)
        val intent = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal("0.0005"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        val fee = service.getTransferFee(intent)
        assertEquals(0, BigDecimal("0.00000282").compareTo(fee))
        val txid = service.transfer(intent.copy(estimateFee = fee))
        val payload = requireNotNull(client.lastBroadcastTxHex)
        assertEquals(64, txid.length)
        assertTrue(payload.contains("fdffffff"))
        assertEquals(txid, service.transfer(intent.copy(estimateFee = fee)))
        assertEquals(payload, client.lastBroadcastTxHex)
        assertEquals(1, client.feeEstimateCalls)
        assertEquals(BitcoinIndexerRoutes.Network.Mainnet, client.lastBroadcastNetwork)
    }

    @Test
    fun `bitcoin payment review and explorer use the selected output type and preserve Base58 case`() = runBlocking {
        val chain = bitcoinChain()
        val client = FakeBitcoinIndexerClient()
        val service = provider(accountRepository(bitcoinMetaAccount(chain), MNEMONIC), bitcoinIndexerClient = client).provide(chain)
        for ((recipient, sats) in listOf(
            "112D2adLM3UKy4Z4giRbReR6gjWuvHUqB" to 288,
            "31h38a54tFMrR8kzBnP2241MFD2EUHtGha" to 284,
            "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3" to 306,
            "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0" to 306
        )) {
            val intent = Transfer(MAINNET_ADDRESS, recipient, BigDecimal("0.0005"), chain.assets.single())
            assertEquals(sats, service.getTransferFee(intent).movePointRight(8).intValueExact())
            val explorer = jp.co.soramitsu.wallet.impl.presentation.send.NativeSendExplorer.url(chain, recipient, false)
            assertEquals("https://mempool.space/address/$recipient", explorer)
        }
        assertEquals(0, client.broadcastCalls)
    }

    @Test
    fun `bitcoin quote rejects sender root and changed reviewed inputs without broadcasting`() = runBlocking {
        val chain = bitcoinChain(); val client = FakeBitcoinIndexerClient()
        val accounts = accountRepository(bitcoinMetaAccount(chain), MNEMONIC)
        val service = provider(accounts, bitcoinIndexerClient = client).provide(chain)
        val intent = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal("0.0005"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        assertTrue(runCatching { service.getTransferFee(intent.copy(sender = MAINNET_RECIPIENT)) }.isFailure)
        val bad = provider(accountRepository(bitcoinMetaAccount(chain), OTHER_MNEMONIC), bitcoinIndexerClient = client).provide(chain)
        assertTrue(runCatching { bad.getTransferFee(intent) }.isFailure)
        assertEquals(0, client.utxoCalls)
        val fee = service.getTransferFee(intent)
        client.spent = true
        assertTrue(runCatching { service.transfer(intent.copy(estimateFee = fee)) }.isFailure)
        assertEquals(null, client.lastBroadcastTxHex)
    }

    @Test
    fun `bitcoin max is exact sweep and missing process quote never re-plans at send`() = runBlocking {
        val chain = bitcoinChain(); val client = FakeBitcoinIndexerClient()
        val service = provider(accountRepository(bitcoinMetaAccount(chain), MNEMONIC), bitcoinIndexerClient = client).provide(chain)
        val intent = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal("0.0005"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        assertEquals(0, BigDecimal("0.0009978").compareTo(service.getTransferMaxAmount(intent.copy(quoteId = null))))
        assertTrue(runCatching { service.transfer(intent) }.exceptionOrNull() is NativeSendException)
        assertEquals(null, client.lastBroadcastTxHex)
    }

    @Test
    fun `bitcoin invalid raw amount and missing mnemonic fail without broadcast`() = runBlocking {
        val chain = bitcoinChain(); val client = FakeBitcoinIndexerClient()
        val service = provider(accountRepository(bitcoinMetaAccount(chain), null), bitcoinIndexerClient = client).provide(chain)
        val intent = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal("0.0005"), chain.assets.single())
        assertTrue(runCatching { service.getTransferFee(intent) }.isFailure)
        val enabled = provider(accountRepository(bitcoinMetaAccount(chain), MNEMONIC), bitcoinIndexerClient = client).provide(chain)
        assertTrue(runCatching { enabled.getTransferFee(intent.copy(amount = BigDecimal("999999999999"))) }.isFailure)
        assertEquals(null, client.lastBroadcastTxHex)
    }

    @Test
    fun `solana native send uses RPC quote priority exact fee and unchanged signed simulation`() = runBlocking {
        val chain = solanaChain(); val rpc = FakeSolanaRpcClient(); val indexer = FakeSolanaIndexerClient()
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc,
            solanaBalanceSync = SolanaBalanceSync(indexer)).provide(chain)
        assertTrue(service is SolanaTransferService)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        val fee = service.getTransferFee(intent)
        val result = service.transfer(intent.copy(estimateFee = fee))
        assertEquals(rpc.lastExpectedSignature, result)
        assertEquals(0, BigDecimal("0.000005").compareTo(fee))
        assertEquals(false, rpc.lastSimulationOptions?.replaceRecentBlockhash)
        assertEquals(true, rpc.lastSimulationOptions?.sigVerify)
        assertEquals(rpc.simulated, rpc.broadcasted)
        assertEquals(null, indexer.lastBalancesWallet)
        assertEquals(PUBLIC_SOLANA_MAINNET, rpc.endpoints)
        assertEquals(UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH, rpc.genesisHash)
    }

    @Test
    fun `solana SPL quote includes creation rent and sources come from RPC not indexer`() = runBlocking {
        val asset = solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id)
        val chain = solanaChain(assets = listOf(solanaAsset(asset.chainId), asset)); val rpc = FakeSolanaRpcClient()
        val indexer = FakeSolanaIndexerClient()
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc,
            solanaBalanceSync = SolanaBalanceSync(indexer)).provide(chain)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("1.25"), asset, quoteId = UUID.randomUUID().toString())
        val fee = service.getTransferFee(intent)
        assertEquals(0, BigDecimal("0.00204428").compareTo(fee))
        val result = service.transfer(intent.copy(estimateFee = fee))
        assertEquals(rpc.lastExpectedSignature, result)
        assertEquals(null, indexer.lastBalancesWallet)
    }

    @Test
    fun `solana plain Token-2022 uses reviewed rent and signed simulation with a program change veto`() = runBlocking {
        val asset = solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id)
        val chain = solanaChain(assets = listOf(solanaAsset(asset.chainId), asset))
        for (programChanged in listOf(true, false)) {
            val rpc = FakeSolanaRpcClient().apply { tokenProgram = SolanaTransferTransactionBuilder.TOKEN_2022_PROGRAM_ADDRESS }
            val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc).provide(chain)
            val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("1.25"), asset, quoteId = UUID.randomUUID().toString())
            val fee = service.getTransferFee(intent)
            assertEquals(0, BigDecimal("0.00207908").compareTo(fee))
            if (programChanged) {
                rpc.tokenProgram = SPL_TOKEN_PROGRAM_ID
                assertTrue(runCatching { service.transfer(intent.copy(estimateFee = fee)) }.isFailure)
                assertEquals(null, rpc.simulated)
                assertEquals(null, rpc.broadcasted)
            } else {
                val result = service.transfer(intent.copy(estimateFee = fee))
                assertEquals(rpc.lastExpectedSignature, result)
                assertEquals(true, rpc.lastSimulationOptions?.sigVerify)
                assertEquals(rpc.simulated, rpc.broadcasted)
            }
        }
    }

    @Test
    fun `solana lookalike token program wrong recipient and expired quote fail before submission`() = runBlocking {
        val asset = solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id)
        val chain = solanaChain(assets = listOf(solanaAsset(asset.chainId), asset)); val rpc = FakeSolanaRpcClient()
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc).provide(chain)
        val token = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("1.25"), asset)
        rpc.tokenProgram = LOOKALIKE_TOKEN_PROGRAM_ID
        assertTrue(runCatching { service.getTransferFee(token) }.isFailure)
        rpc.tokenProgram = SPL_TOKEN_PROGRAM_ID
        assertTrue(runCatching { service.getTransferFee(token.copy(recipient = SPL_TOKEN_MINT)) }.isFailure)
        val native = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), chain.assets.first(), quoteId = UUID.randomUUID().toString())
        val fee = service.getTransferFee(native); rpc.height = 100
        assertTrue(runCatching { service.transfer(native.copy(estimateFee = fee)) }.isFailure)
        assertEquals(null, rpc.broadcasted)
    }

    @Test
    fun `solana devnet isolates provider and native max uses actual quoted fee`() = runBlocking {
        val chain = solanaChain(UniversalWalletRegistry.solanaDevnet); val rpc = FakeSolanaRpcClient()
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc).provide(chain)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal.ONE, chain.assets.single())
        assertEquals(0, BigDecimal("9.999995").compareTo(service.getTransferMaxAmount(intent)))
        assertEquals(listOf(UniversalWalletRegistry.SOLANA_DEVNET_RPC_URL), rpc.endpoints)
        assertEquals(UniversalWalletRegistry.SOLANA_DEVNET_GENESIS_HASH, rpc.genesisHash)
    }

    @Test
    fun `solana sender secret and exact displayed fee guards stop broadcast`() = runBlocking {
        val chain = solanaChain(); val rpc = FakeSolanaRpcClient()
        val accounts = accountRepository(solanaMetaAccount(chain), OTHER_MNEMONIC)
        val service = provider(accounts, solanaRpcClient = rpc).provide(chain)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        assertTrue(runCatching { service.getTransferFee(intent.copy(sender = SOLANA_RECIPIENT)) }.isFailure)
        val fee = service.getTransferFee(intent)
        assertTrue(runCatching { service.transfer(intent.copy(estimateFee = fee + BigDecimal.ONE)) }.isFailure)
        assertTrue(runCatching { service.transfer(intent.copy(estimateFee = fee)) }.isFailure)
        assertEquals(null, rpc.broadcasted)
    }

    @Test
    fun `solana invalid raw native amount fails before RPC`() = runBlocking {
        val chain = solanaChain(); val rpc = FakeSolanaRpcClient()
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc).provide(chain)
        assertTrue(runCatching { service.getTransferFee(Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("999999999999"), chain.assets.single())) }.isFailure)
        assertTrue(rpc.urls.isEmpty())
    }

    @Test
    fun `provider routes iroha chains to fail closed iroha transfer service`() {
        val chain = irohaChain()
        val sourceAddress = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val recipientAddress = IrohaAddressCodec.encode(
            publicKeyHex = "11".repeat(32),
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        )
        val service = provider(
            accountRepository = accountRepository(
                metaAccount = irohaMetaAccount(chain),
                mnemonic = MNEMONIC
            )
        ).provide(chain)

        assertTrue(service is IrohaTransferService)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { service.getTransferFee(Transfer(sourceAddress, recipientAddress, BigDecimal.ONE, chain.assets.single())) }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                service.transfer(Transfer(sourceAddress, recipientAddress, BigDecimal.ONE, chain.assets.single()))
            }
        }
    }

    @Test
    fun `taira wallet binds review checks spendable and reuses the settled hash`() {
        val network = UniversalWalletRegistry.taira
        val chain = irohaChain(network)
        val torii = FakeIrohaToriiClient()
        val sender = IrohaKeyDerivation.deriveAddress(MNEMONIC).i105
        val recipient = IrohaAddressCodec.encode("11".repeat(32), network.chainDiscriminant)
        var signatures = 0
        val protocol = object : IrohaNativePayments {
            override suspend fun quote(payment: IrohaNativePayments.Payment) = "0.01"
            override suspend fun prepare(
                payment: IrohaNativePayments.Payment,
                approvedFee: String,
                signReviewedDigest: (ByteArray) -> ByteArray
            ): IrohaNativePayments.Signed {
                assertEquals(sender, payment.authority)
                assertEquals(recipient, payment.destination)
                assertEquals(network.networkId, payment.networkId)
                assertEquals("0.01", approvedFee)
                assertEquals(64, signReviewedDigest(ByteArray(32) { 5 }).size)
                signatures++
                return IrohaNativePayments.Signed(SIGNED_TRANSACTION_BYTES, SIGNED_TRANSACTION_HASH)
            }
        }
        val factory = provider(
            accountRepository = accountRepository(irohaMetaAccount(chain), MNEMONIC),
            irohaToriiClient = torii,
            irohaTransferSigner = TairaPaymentSigner(protocol, testPreferences())
        )
        val payment = Transfer(sender, recipient, BigDecimal("1.25"), chain.assets.single(),
            estimateFee = BigDecimal("0.01"), quoteId = UUID.randomUUID().toString())
        assertThrows(NativeSendException::class.java) { runBlocking { factory.provide(chain).transfer(payment) } }
        assertEquals(BigDecimal("0.01"), runBlocking { factory.provide(chain).getTransferFee(payment) })
        torii.spendable = "1.25"
        assertThrows(NativeSendException::class.java) { runBlocking { factory.provide(chain).transfer(payment) } }
        torii.spendable = "1.26"
        assertEquals(BigDecimal("1.25"), runBlocking { factory.provide(chain).getTransferMaxAmount(payment.copy(sendMax = true)) })
        assertThrows(NativeSendException::class.java) { runBlocking { factory.provide(chain).transfer(payment.copy(amount = BigDecimal.ONE)) } }
        assertThrows(NativeSendException::class.java) { runBlocking { factory.provide(chain).transfer(payment.copy(estimateFee = BigDecimal.ZERO)) } }
        assertEquals(0, signatures)
        repeat(2) { assertEquals(SIGNED_TRANSACTION_HASH, runBlocking { factory.provide(chain).transfer(payment) }) }
        assertEquals(1, signatures)
        assertEquals(1, torii.postCount)
    }

    @Test
    fun `an open iroha payment is kept under a name that outlives the address format`() {
        val network = UniversalWalletRegistry.taira
        val chain = irohaChain(network)
        val sender = IrohaKeyDerivation.deriveAddress(MNEMONIC).i105
        val written = mutableMapOf<String, String>()
        val protocol = object : IrohaNativePayments {
            override suspend fun quote(payment: IrohaNativePayments.Payment) = "0.01"
            override suspend fun prepare(
                payment: IrohaNativePayments.Payment,
                approvedFee: String,
                signReviewedDigest: (ByteArray) -> ByteArray
            ) = IrohaNativePayments.Signed(SIGNED_TRANSACTION_BYTES, SIGNED_TRANSACTION_HASH)
        }
        val service = provider(
            accountRepository = accountRepository(irohaMetaAccount(chain), MNEMONIC),
            irohaToriiClient = FakeIrohaToriiClient().apply { spendable = "10" },
            irohaTransferSigner = TairaPaymentSigner(protocol, testPreferences(written))
        ).provide(chain)
        val payment = Transfer(sender, IrohaAddressCodec.encode("11".repeat(32), network.chainDiscriminant), BigDecimal.ONE,
            chain.assets.single(), estimateFee = BigDecimal("0.01"), quoteId = UUID.randomUUID().toString())
        runBlocking { service.getTransferFee(payment); service.transfer(payment) }

        // The account's two addresses, before and after a network changes its format, give one name.
        val key = IrohaKeyDerivation.deriveAccount(MNEMONIC).publicKeyHex
        val names = IrohaDataModel.entries.map {
            val address = IrohaAddressCodec.encode(key, network.chainDiscriminant, it)
            "iroha:${network.balancesOrigin}:${IrohaAddressCodec.committedAddress(address)}"
        }
        val name = names.distinct().single()
        assertTrue(written.keys.toString(), "wallet.iroha.payment.v1.${WalletSendJournal.scopeHash(name)}" in written)
        // A ledger that starts with new balances takes a new name, so payments of the ledger before it hold nothing.
        assertEquals(network.networkId, network.balancesOrigin)
    }

    @Test
    fun `iroha transfer builds signed transfer request and submits norito to torii`() {
        val chain = irohaChain()
        val signer = FakeIrohaTransferSigner()
        val toriiClient = FakeIrohaToriiClient()
        val sourceAddress = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val recipientAddress = IrohaAddressCodec.encode(
            publicKeyHex = "11".repeat(32),
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        )
        val service = provider(
            accountRepository = accountRepository(
                metaAccount = irohaMetaAccount(chain),
                mnemonic = MNEMONIC
            ),
            irohaToriiClient = toriiClient,
            irohaTransferSigner = signer
        ).provide(chain)
        val transfer = Transfer(sourceAddress, recipientAddress, BigDecimal("1.25"), chain.assets.single())

        val fee = runBlocking {
            service.getTransferFee(transfer)
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { service.transfer(transfer.copy(estimateFee = BigDecimal("0.02"))) }
        }
        assertNull(signer.lastRequest)
        val hash = runBlocking {
            service.transfer(transfer.copy(estimateFee = fee))
        }

        assertEquals(BigDecimal("0.01"), fee)
        assertEquals("0.01", signer.lastRequest?.approvedMaxFee)
        assertEquals(SIGNED_TRANSACTION_HASH, hash)
        assertEquals(SIGNED_TRANSACTION_BYTES.toList(), toriiClient.lastSubmittedNorito?.toList())
        assertEquals(UniversalWalletRegistry.taira.toriiBaseUrl, toriiClient.lastSubmitBaseUrl)
        assertEquals("1.25", signer.lastRequest?.amount)
        assertEquals(UniversalWalletRegistry.taira.nativeAsset.id, signer.lastRequest?.assetDefinitionId)
        assertEquals(UniversalWalletRegistry.taira.networkId, signer.lastRequest?.networkId)
        assertEquals(sourceAddress, signer.lastRequest?.authority)
        assertEquals(UniversalWalletRegistry.taira.chainId, signer.lastRequest?.chainId)
        assertEquals("m/44'/617'/0'/0'", signer.lastRequest?.derivationPath)
        assertEquals(recipientAddress, signer.lastRequest?.destinationAccountId)
        assertEquals(MNEMONIC, signer.lastRequest?.mnemonicOrSeed)
        assertEquals("taira", signer.lastRequest?.network)
        assertEquals(IrohaKeyDerivation.deriveAccount(MNEMONIC).publicKeyHex, signer.lastRequest?.signingPublicKeyHex)
        assertEquals(sourceAddress, signer.lastRequest?.sourceAccountId)
        assertEquals(UniversalWalletRegistry.taira.nativeAsset.id + "#$sourceAddress", signer.lastRequest?.sourceAssetId)
        assertTrue(signer.lastRequest?.transactionMetadata?.isEmpty() == true)
    }

    @Test
    fun `iroha transfer builds nexus signed transfer request and submits norito to minamoto torii`() {
        val chain = irohaChain(UniversalWalletRegistry.nexus)
        val signer = FakeIrohaTransferSigner()
        val toriiClient = FakeIrohaToriiClient()
        val sourceAddress = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.nexus.chainDiscriminant
        ).i105
        val recipientAddress = IrohaAddressCodec.encode(
            publicKeyHex = "22".repeat(32),
            chainDiscriminant = UniversalWalletRegistry.nexus.chainDiscriminant
        )
        val service = provider(
            accountRepository = accountRepository(
                metaAccount = irohaMetaAccount(chain),
                mnemonic = MNEMONIC
            ),
            irohaToriiClient = toriiClient,
            irohaTransferSigner = signer
        ).provide(chain)
        val transfer = Transfer(sourceAddress, recipientAddress, BigDecimal("1.25"), chain.assets.single())

        val fee = runBlocking {
            service.getTransferFee(transfer)
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { service.transfer(transfer.copy(estimateFee = BigDecimal("0.02"))) }
        }
        assertNull(signer.lastRequest)
        val hash = runBlocking {
            service.transfer(transfer.copy(estimateFee = fee))
        }

        assertEquals(BigDecimal("0.01"), fee)
        assertEquals("0.01", signer.lastRequest?.approvedMaxFee)
        assertEquals(SIGNED_TRANSACTION_HASH, hash)
        assertEquals(SIGNED_TRANSACTION_BYTES.toList(), toriiClient.lastSubmittedNorito?.toList())
        assertEquals(UniversalWalletRegistry.nexus.toriiBaseUrl, toriiClient.lastSubmitBaseUrl)
        assertEquals("1.25", signer.lastRequest?.amount)
        assertEquals(UniversalWalletRegistry.nexus.nativeAsset.id, signer.lastRequest?.assetDefinitionId)
        assertEquals(UniversalWalletRegistry.nexus.networkId, signer.lastRequest?.networkId)
        assertEquals(sourceAddress, signer.lastRequest?.authority)
        assertEquals(UniversalWalletRegistry.nexus.chainId, signer.lastRequest?.chainId)
        assertEquals("m/44'/617'/0'/0'", signer.lastRequest?.derivationPath)
        assertEquals(recipientAddress, signer.lastRequest?.destinationAccountId)
        assertEquals(MNEMONIC, signer.lastRequest?.mnemonicOrSeed)
        assertEquals("nexus", signer.lastRequest?.network)
        assertEquals(IrohaAddressCodec.parse(sourceAddress, UniversalWalletRegistry.nexus.chainDiscriminant).publicKeyHex, signer.lastRequest?.signingPublicKeyHex)
        assertEquals(sourceAddress, signer.lastRequest?.sourceAccountId)
        assertEquals(UniversalWalletRegistry.nexus.nativeAsset.id + "#$sourceAddress", signer.lastRequest?.sourceAssetId)
        assertTrue(signer.lastRequest?.transactionMetadata?.isEmpty() == true)
    }

    @Test
    fun `nexus wallet smoke evidence uses exact immutable metadata and canonical minamoto`() {
        val chain = irohaChain(UniversalWalletRegistry.nexus)
        val signer = FakeIrohaTransferSigner()
        val toriiClient = FakeIrohaToriiClient()
        val sourceAddress = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.nexus.chainDiscriminant
        ).i105
        val recipientAddress = IrohaAddressCodec.encode(
            publicKeyHex = "22".repeat(32),
            chainDiscriminant = UniversalWalletRegistry.nexus.chainDiscriminant
        )
        val service = provider(
            accountRepository = accountRepository(
                metaAccount = irohaMetaAccount(chain),
                mnemonic = MNEMONIC
            ),
            irohaToriiClient = toriiClient,
            irohaTransferSigner = signer
        ).provide(chain) as IrohaTransferService
        val transfer = Transfer(sourceAddress, recipientAddress, BigDecimal("1.25"), chain.assets.single())
        val supplied = walletSmokeMetadata()

        val hash = runBlocking {
            service.transferWalletSmokeEvidence(transfer, supplied)
        }
        supplied.clear()
        supplied["attacker"] = "injected"

        assertEquals(SIGNED_TRANSACTION_HASH, hash)
        assertEquals(
            linkedMapOf(
                "evidence_role" to "wallet-smoke",
                "route_governance_action_hash" to WALLET_SMOKE_ROUTE_HASH,
                "wallet_platform" to "android",
                "wallet_commit" to WALLET_SMOKE_COMMIT
            ),
            signer.lastRequest?.transactionMetadata?.asStringMap()
        )
        assertEquals("nexus", signer.lastRequest?.network)
        assertEquals("sora:nexus:global", signer.lastRequest?.chainId)
        assertEquals(UniversalWalletRegistry.nexus.toriiBaseUrl, toriiClient.lastSubmitBaseUrl)
        assertEquals(SIGNED_TRANSACTION_BYTES.toList(), toriiClient.lastSubmittedNorito?.toList())
    }

    @Test
    fun `wallet smoke evidence rejects taira and noncanonical minamoto before signer or torii`() {
        val taira = irohaChain()
        val tairaSigner = FakeIrohaTransferSigner()
        val tairaTorii = FakeIrohaToriiClient()
        val tairaAccountRepository = accountRepository(irohaMetaAccount(taira), MNEMONIC)
        val tairaSource = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val tairaRecipient = IrohaAddressCodec.encode(
            publicKeyHex = "11".repeat(32),
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        )
        val tairaService = provider(
            accountRepository = tairaAccountRepository,
            irohaToriiClient = tairaTorii,
            irohaTransferSigner = tairaSigner
        ).provide(taira) as IrohaTransferService

        val tairaError = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                tairaService.transferWalletSmokeEvidence(
                    Transfer(tairaSource, tairaRecipient, BigDecimal.ONE, taira.assets.single()),
                    walletSmokeMetadata()
                )
            }
        }
        assertTrue(tairaError.message.orEmpty().contains("requires SORA Nexus"))
        verifyNoInteractions(tairaAccountRepository)
        assertEquals(null, tairaSigner.lastRequest)
        assertEquals(null, tairaTorii.lastSubmittedNorito)

        val nexus = irohaChain(UniversalWalletRegistry.nexus)
        val noncanonicalNexus = nexus.copy(
            externalApi = nexus.externalApi!!.copy(
                history = Chain.ExternalApi.Section(
                    Chain.ExternalApi.Section.Type.IROHA,
                    "https://attacker.invalid"
                )
            )
        )
        val nexusSigner = FakeIrohaTransferSigner()
        val nexusTorii = FakeIrohaToriiClient()
        val nexusAccountRepository = accountRepository(irohaMetaAccount(noncanonicalNexus), MNEMONIC)
        val nexusSource = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.nexus.chainDiscriminant
        ).i105
        val nexusRecipient = IrohaAddressCodec.encode(
            publicKeyHex = "22".repeat(32),
            chainDiscriminant = UniversalWalletRegistry.nexus.chainDiscriminant
        )
        val nexusService = provider(
            accountRepository = nexusAccountRepository,
            irohaToriiClient = nexusTorii,
            irohaTransferSigner = nexusSigner
        ).provide(noncanonicalNexus) as IrohaTransferService

        val endpointError = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                nexusService.transferWalletSmokeEvidence(
                    Transfer(
                        nexusSource,
                        nexusRecipient,
                        BigDecimal.ONE,
                        noncanonicalNexus.assets.single()
                    ),
                    walletSmokeMetadata()
                )
            }
        }
        assertTrue(endpointError.message.orEmpty().contains("canonical SORA Nexus Minamoto"))
        verifyNoInteractions(nexusAccountRepository)
        assertEquals(null, nexusSigner.lastRequest)
        assertEquals(null, nexusTorii.lastSubmittedNorito)
    }

    @Test
    fun `wallet smoke evidence rejects malformed and aliasing metadata before signer or torii`() {
        val chain = irohaChain(UniversalWalletRegistry.nexus)
        val accountRepository = mock(AccountRepository::class.java)
        val signer = FakeIrohaTransferSigner()
        val toriiClient = FakeIrohaToriiClient()
        val service = provider(
            accountRepository = accountRepository,
            irohaToriiClient = toriiClient,
            irohaTransferSigner = signer
        ).provide(chain) as IrohaTransferService
        val transfer = Transfer("invalid sender", "invalid recipient", BigDecimal.ONE, chain.assets.single())
        val invalid = listOf<Map<*, *>>(
            walletSmokeMetadata().apply { remove("evidence_role") },
            walletSmokeMetadata().apply { put("unexpected", "value") },
            walletSmokeMetadata().apply {
                remove("evidence_role")
                put("Evidence_role", "wallet-smoke")
            },
            walletSmokeMetadata().apply { put("evidence_role", "Wallet-Smoke") },
            walletSmokeMetadata().apply { put("route_governance_action_hash", "SHA256:${"a".repeat(64)}") },
            walletSmokeMetadata().apply { put("route_governance_action_hash", "sha256:${"0".repeat(64)}") },
            walletSmokeMetadata().apply { put("wallet_platform", "Android") },
            walletSmokeMetadata().apply { put("wallet_commit", "A".repeat(40)) },
            LinkedHashMap<Any?, Any?>().apply {
                putAll(walletSmokeMetadata())
                put("wallet_commit", 7)
            },
            LinkedHashMap<Any?, Any?>().apply {
                putAll(walletSmokeMetadata())
                put("wallet_commit", null)
            },
            LinkedHashMap<Any?, Any?>().apply {
                putAll(walletSmokeMetadata())
                put(null, "value")
            }
        )

        invalid.forEach { metadata ->
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { service.transferWalletSmokeEvidence(transfer, metadata) }
            }
        }

        verifyNoInteractions(accountRepository)
        assertEquals(null, signer.lastRequest)
        assertEquals(null, toriiClient.lastSubmittedNorito)
    }

    @Test
    fun `iroha transfer rejects mnemonic mismatch before signer or torii calls`() {
        val chain = irohaChain()
        val signer = FakeIrohaTransferSigner()
        val toriiClient = FakeIrohaToriiClient()
        val sourceAddress = IrohaKeyDerivation.deriveAddress(
            mnemonic = MNEMONIC,
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        ).i105
        val recipientAddress = IrohaAddressCodec.encode(
            publicKeyHex = "11".repeat(32),
            chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant
        )
        val service = provider(
            accountRepository = accountRepository(
                metaAccount = irohaMetaAccount(chain),
                mnemonic = OTHER_MNEMONIC
            ),
            irohaToriiClient = toriiClient,
            irohaTransferSigner = signer
        ).provide(chain)
        val transfer = Transfer(sourceAddress, recipientAddress, BigDecimal.ONE, chain.assets.single(), estimateFee = BigDecimal("0.01"))

        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                service.transfer(transfer)
            }
        }

        assertTrue(error.message!!.contains("does not match selected wallet"))
        assertEquals(null, signer.lastRequest)
        assertEquals(null, toriiClient.lastSubmittedNorito)
    }

    @Test
    fun `password wallet's old bitcoin address keeps signing without the password`() = runBlocking {
        val chain = bitcoinChain(); val client = FakeBitcoinIndexerClient()
        // Every address an earlier version showed was derived without the wallet password.
        val service = provider(accountRepository(bitcoinMetaAccount(chain), MNEMONIC, "///$WALLET_PASSWORD"), bitcoinIndexerClient = client)
            .provide(chain)
        val intent = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal("0.0005"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        val fee = service.getTransferFee(intent)
        assertEquals(64, service.transfer(intent.copy(estimateFee = fee)).length)
        assertEquals(1, client.broadcastCalls)
    }

    @Test
    fun `password wallet's bitcoin account signs from its password-protected first receive address`() = runBlocking {
        val protected = BitcoinKeyDerivation.deriveAccount(MNEMONIC, WALLET_PASSWORD)
        val chain = bitcoinChain(); val client = FakeBitcoinIndexerClient(funded = mapOf(protected.firstReceiveAddress to 100_000))
        val service = provider(
            accountRepository(bitcoinMetaAccount(chain, WALLET_PASSWORD), MNEMONIC, "///$WALLET_PASSWORD"), bitcoinIndexerClient = client
        ).provide(chain)
        val intent = Transfer(protected.firstReceiveAddress, MAINNET_RECIPIENT, BigDecimal("0.0005"), chain.assets.single(),
            quoteId = UUID.randomUUID().toString())

        val fee = service.getTransferFee(intent)
        assertEquals(64, service.transfer(intent.copy(estimateFee = fee)).length)

        // The witness carries the password key; the no-password key never signs.
        val payload = requireNotNull(client.lastBroadcastTxHex)
        assertTrue(payload.contains(protected.publicKey.toHexString()))
        assertFalse(payload.contains(BitcoinKeyDerivation.deriveAccount(MNEMONIC).publicKey.toHexString()))
    }

    @Test
    fun `password wallet's bitcoin account spends discovered receive and change addresses with the password keys`() = runBlocking {
        val protected = BitcoinKeyDerivation.deriveAccount(MNEMONIC, WALLET_PASSWORD)
        val receive = BitcoinKeyDerivation.deriveKey(MNEMONIC, WALLET_PASSWORD, BitcoinKeyDerivation.getReceivePath(index = 1))
        val change = BitcoinKeyDerivation.deriveKey(MNEMONIC, WALLET_PASSWORD, BitcoinKeyDerivation.getReceivePath(index = 0, change = 1))
        val chain = bitcoinChain()
        val client = FakeBitcoinIndexerClient(funded = mapOf(receive.address to 60_000, change.address to 60_000))
        val service = provider(
            accountRepository(bitcoinMetaAccount(chain, WALLET_PASSWORD), MNEMONIC, "///$WALLET_PASSWORD"), bitcoinIndexerClient = client
        ).provide(chain)
        // More than either address holds, so both are spent.
        val intent = Transfer(protected.firstReceiveAddress, MAINNET_RECIPIENT, BigDecimal("0.001"), chain.assets.single(),
            quoteId = UUID.randomUUID().toString())

        val fee = service.getTransferFee(intent)
        assertEquals(64, service.transfer(intent.copy(estimateFee = fee)).length)

        val payload = requireNotNull(client.lastBroadcastTxHex)
        assertTrue(payload.contains(receive.publicKey.toHexString()))
        assertTrue(payload.contains(change.publicKey.toHexString()))
    }

    @Test
    fun `password wallet's solana account signs native and SPL sends with the password key`() = runBlocking {
        val protected = SolanaKeyDerivation.deriveAccount(MNEMONIC, WALLET_PASSWORD)
        val asset = solanaTokenAsset(UniversalWalletRegistry.solanaMainnet.id)
        val chain = solanaChain(assets = listOf(solanaAsset(asset.chainId), asset))
        for ((sent, amount) in listOf(chain.assets.first() to BigDecimal("0.001"), asset to BigDecimal("1.25"))) {
            val rpc = FakeSolanaRpcClient(owner = protected.address)
            val service = provider(
                accountRepository(solanaMetaAccount(chain, WALLET_PASSWORD), MNEMONIC, "///$WALLET_PASSWORD"), solanaRpcClient = rpc
            ).provide(chain)
            val intent = Transfer(protected.address, SOLANA_RECIPIENT, amount, sent, quoteId = UUID.randomUUID().toString())

            val fee = service.getTransferFee(intent)
            val signature = service.transfer(intent.copy(estimateFee = fee))
            assertEquals(rpc.lastExpectedSignature, signature)

            // One signature, by the password key, over the broadcast message.
            val transaction = Base64.getDecoder().decode(requireNotNull(rpc.broadcasted))
            assertEquals(1, transaction[0].toInt())
            assertTrue(SolanaSigner.verifyMessage(
                protected.publicKey, transaction.copyOfRange(65, transaction.size), transaction.copyOfRange(1, 65)
            ))
        }
    }

    @Test
    fun `password wallet's iroha accounts sign with the passphrase that derives them`() {
        val chain = irohaChain()
        val recipientAddress = IrohaAddressCodec.encode("11".repeat(32), UniversalWalletRegistry.taira.chainDiscriminant)
        for (passphrase in listOf("", WALLET_PASSWORD)) {
            val signer = FakeIrohaTransferSigner()
            val key = IrohaKeyDerivation.deriveAccount(MNEMONIC, passphrase).publicKey
            val wallet = irohaMetaAccount(chain).let { wallet ->
                wallet.copy(chainAccounts = mapOf(chain.id to MetaAccount.ChainAccount(
                    metaId = wallet.id, chain = chain, publicKey = key, accountId = key, cryptoType = CryptoType.ED25519, accountName = "Iroha"
                )))
            }
            val sourceAddress = IrohaKeyDerivation.deriveAddress(MNEMONIC, passphrase, chainDiscriminant = UniversalWalletRegistry.taira.chainDiscriminant).i105
            val service = provider(
                accountRepository = accountRepository(wallet, MNEMONIC, "//polkadot///$WALLET_PASSWORD"),
                irohaToriiClient = FakeIrohaToriiClient(),
                irohaTransferSigner = signer
            ).provide(chain)

            runBlocking { service.transfer(Transfer(sourceAddress, recipientAddress, BigDecimal("1.25"), chain.assets.single(), estimateFee = BigDecimal("0.01"))) }

            assertEquals(passphrase, signer.lastRequest?.passphrase)
            assertEquals(MNEMONIC, signer.lastRequest?.mnemonicOrSeed)
            assertEquals(sourceAddress, signer.lastRequest?.authority)
        }
    }

    @Test
    fun `provider routes ton chains to ton transfer service`() {
        val service = provider().provide(tonChain())

        assertTrue(service is TonTransferService)
    }

    @Test
    fun `ton mainnet transfer signs and sends blockchain message`() = checkTonTransfer(tonChain())

    @Test
    fun `ton testnet transfer signs and sends only on testnet`() {
        checkTonTransfer(tonChain().copy(id = "-3", isTestNet = true, assets = listOf(tonAsset("-3").copy(isTestNet = true))))
    }

    private fun checkTonTransfer(chain: Chain) {
        val ton = TonKeyDerivation.deriveAccount(MNEMONIC)
        val tonRemoteSource = mock(TonRemoteSource::class.java)
        val service = provider(
            accountRepository = accountRepository(
                metaAccount = tonMetaAccount(chain),
                mnemonic = MNEMONIC
            ),
            keyPairProvider = SingleKeypairProvider(
                keypair = BaseKeypair(ton.privateKey, ton.publicKey),
                cryptoType = CryptoType.ED25519
            ),
            tonRemoteSource = tonRemoteSource
        ).provide(chain)
        val address = ton.publicKey.v4r2tonAddress(chain.isTestNet)
        val transfer = Transfer(address, address, BigDecimal("0.05"), chain.assets.single())
        var sentRequest: SendBlockchainMessageRequest? = null

        runBlocking {
            whenever(tonRemoteSource.getSeqno(chain, ton.accountId)).thenReturn(7)
            whenever(tonRemoteSource.getRawTime(chain, ton.accountId)).thenReturn(1_700_000_000)
            whenever(tonRemoteSource.loadAccountData(chain, address)).thenReturn(tonActiveAccount(ton.accountId))
            whenever(tonRemoteSource.sendBlockchainMessage(eq(chain), any())).thenAnswer { invocation ->
                sentRequest = invocation.getArgument(1)
                "{\"ok\":true}"
            }
        }

        val hash = runBlocking {
            service.transfer(transfer)
        }

        assertTrue(hash.matches(Regex("[0-9a-fA-F]{64}")))
        assertTrue(sentRequest?.boc?.isNotBlank() == true)
        assertEquals(null, sentRequest?.batch)
    }

    @Test
    fun `ton mainnet transfer rejects testnet recipient and stale testnet asset before remote calls`() {
        val chain = tonChain()
        val ton = TonKeyDerivation.deriveAccount(MNEMONIC)
        val remote = mock(TonRemoteSource::class.java)
        val service = provider(
            accountRepository = accountRepository(metaAccount = tonMetaAccount(chain), mnemonic = MNEMONIC),
            tonRemoteSource = remote
        ).provide(chain)
        val transfer = Transfer(ton.addressNonBounceable, ton.publicKey.v4r2tonAddress(true), BigDecimal("0.05"), chain.assets.single())
        assertThrows(IllegalArgumentException::class.java) { runBlocking { service.transfer(transfer) } }
        val stale = transfer.copy(recipient = ton.addressNonBounceable, chainAsset = tonAsset("-3").copy(isTestNet = true))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { service.transfer(stale) } }
        verifyNoInteractions(remote)
    }

    @Test
    fun `ton transfer rejects missing ton key before remote calls`() {
        val chain = tonChain()
        val tonRemoteSource = mock(TonRemoteSource::class.java)
        val service = provider(
            accountRepository = accountRepository(
                metaAccount = bitcoinMetaAccount(bitcoinChain()),
                mnemonic = MNEMONIC
            ),
            tonRemoteSource = tonRemoteSource
        ).provide(chain)
        val transfer = Transfer(TON_ADDRESS, TON_RECIPIENT, BigDecimal("0.05"), chain.assets.single())

        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                service.getTransferFee(transfer)
            }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                service.transfer(transfer)
            }
        }
        verifyNoInteractions(tonRemoteSource)
    }

    @Test
    fun `ton transfer rejects sender mismatch before remote calls`() {
        val chain = tonChain()
        val ton = TonKeyDerivation.deriveAccount(MNEMONIC)
        val tonRemoteSource = mock(TonRemoteSource::class.java)
        val service = provider(
            accountRepository = accountRepository(
                metaAccount = tonMetaAccount(chain),
                mnemonic = MNEMONIC
            ),
            keyPairProvider = SingleKeypairProvider(
                keypair = BaseKeypair(ton.privateKey, ton.publicKey),
                cryptoType = CryptoType.ED25519
            ),
            tonRemoteSource = tonRemoteSource
        ).provide(chain)
        val transfer = Transfer(MAINNET_ADDRESS, ton.addressNonBounceable, BigDecimal("0.05"), chain.assets.single())

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                service.getTransferFee(transfer)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                service.transfer(transfer)
            }
        }
        verifyNoInteractions(tonRemoteSource)
    }

    @Test fun `Solana current registry identity prevents stale service and cross network quote reuse`() = kotlinx.coroutines.test.runTest {
        val alias = solanaChain().let { it.copy(id = "audit-solana", assets = it.assets.map { asset -> asset.copy(chainId = "audit-solana") }) }
        var current = alias; val rpc = FakeSolanaRpcClient(); val quotes = NativeSendQuoteStore()
        val provider = provider(accountRepository(solanaMetaAccount(alias), MNEMONIC), solanaRpcClient = rpc,
            currentChain = { current }, quoteStore = quotes)
        val service = provider.provide(alias)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), alias.assets.single(), quoteId = UUID.randomUUID().toString())
        service.getTransferFee(intent)
        val original = quotes.reviews.value[intent.quoteId]
        current = alias.copy(isTestNet = true)
        assertTrue(runCatching { service.getTransferFee(intent) }.exceptionOrNull() is NativeSendException)
        assertTrue(runCatching { provider.provide(current).getTransferFee(intent) }.exceptionOrNull() is NativeSendException)
        assertEquals(original, quotes.reviews.value[intent.quoteId]); assertEquals(null, rpc.broadcasted)
    }

    @Test fun `Solana registry replacement during suspended quote cannot publish review`() = kotlinx.coroutines.test.runTest {
        val alias = solanaChain().let { it.copy(id = "audit-solana", assets = it.assets.map { asset -> asset.copy(chainId = "audit-solana") }) }
        var current = alias; val rpc = FakeSolanaRpcClient(); val quotes = NativeSendQuoteStore()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>(); val reply = kotlinx.coroutines.CompletableDeferred<Unit>()
        rpc.beforeFee = { entered.complete(Unit); reply.await() }
        val service = provider(accountRepository(solanaMetaAccount(alias), MNEMONIC), solanaRpcClient = rpc,
            currentChain = { current }, quoteStore = quotes).provide(alias)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), alias.assets.single(), quoteId = UUID.randomUUID().toString())
        val work = async { runCatching { service.getTransferFee(intent) } }
        entered.await(); current = alias.copy(isTestNet = true); reply.complete(Unit)
        assertTrue(work.await().exceptionOrNull() is NativeSendException)
        assertTrue(quotes.reviews.value.isEmpty()); assertEquals(null, rpc.broadcasted)
    }

    @Test fun `Solana delayed confirmation cannot settle or return success after registry replacement`() = kotlinx.coroutines.test.runTest {
        val alias = solanaChain().let { it.copy(id = "audit-solana", assets = it.assets.map { asset -> asset.copy(chainId = "audit-solana") }) }
        var current = alias; val rpc = FakeSolanaRpcClient(); val journal = testJournal()
        val service = provider(accountRepository(solanaMetaAccount(alias), MNEMONIC), solanaRpcClient = rpc,
            currentChain = { current }, journal = journal).provide(alias)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), alias.assets.single(), quoteId = UUID.randomUUID().toString())
        val fee = service.getTransferFee(intent)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>(); val reply = kotlinx.coroutines.CompletableDeferred<Unit>()
        rpc.beforeStatus = { entered.complete(Unit); reply.await() }
        val work = async { runCatching { service.transfer(intent.copy(estimateFee = fee)) } }
        entered.await(); val scope = "1:${alias.id.length}:${alias.id}"; val retained = requireNotNull(journal.read(scope))
        current = alias.copy(isTestNet = true); reply.complete(Unit)
        assertTrue(work.await().exceptionOrNull() is NativeSendException)
        assertEquals(retained, journal.read(scope)); assertEquals(jp.co.soramitsu.common.data.network.send.PendingWalletSend.State.Pending, retained.state)
    }

    @Test fun `explicit private validator execution keeps original public registry binding in durable payment`() = kotlinx.coroutines.test.runTest {
        val chain = solanaChain(UniversalWalletRegistry.solanaDevnet); val rpc = FakeSolanaRpcClient(); val journal = testJournal()
        val privateNetwork = UniversalWalletRegistry.solanaDevnet.copy(genesisHash = "EdP1HZdRNKaMDpiNM4suXQb4RsGZK5sCeZoPQYoJvRTL")
        val service = SolanaTransferService(chain, accountRepository(solanaMetaAccount(chain), MNEMONIC), rpc, NativeSendQuoteStore(),
            NativeSendExecutor(journal), jp.co.soramitsu.wallet.impl.domain.SendPausePolicy.Unrestricted, network = privateNetwork)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        service.transfer(intent.copy(estimateFee = service.getTransferFee(intent)))
        val network = requireNotNull(journal.read("1:${chain.id.length}:${chain.id}")?.solanaNetwork)
        assertEquals(UniversalWalletRegistry.SOLANA_DEVNET_GENESIS_HASH, network.registryGenesisHash)
        assertEquals(privateNetwork.genesisHash, network.executionGenesisHash); assertEquals(privateNetwork.genesisHash, rpc.genesisHash)
    }

    @Test fun `public service cannot query or resubmit a pending private cluster payment`() = kotlinx.coroutines.test.runTest {
        val chain = solanaChain(UniversalWalletRegistry.solanaDevnet); val journal = testJournal()
        val accounts = accountRepository(solanaMetaAccount(chain), MNEMONIC)
        val privateRpc = FakeSolanaRpcClient().also { it.beforeStatus = { throw java.io.IOException("Unknown fixture outcome") } }
        val privateNetwork = UniversalWalletRegistry.solanaDevnet.copy(genesisHash = "EdP1HZdRNKaMDpiNM4suXQb4RsGZK5sCeZoPQYoJvRTL")
        val original = SolanaTransferService(chain, accounts, privateRpc, NativeSendQuoteStore(), NativeSendExecutor(journal),
            jp.co.soramitsu.wallet.impl.domain.SendPausePolicy.Unrestricted, network = privateNetwork)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        val fee = original.getTransferFee(intent); original.transfer(intent.copy(estimateFee = fee))
        val scope = "1:${chain.id.length}:${chain.id}"; val pending = journal.read(scope)
        val publicRpc = FakeSolanaRpcClient(); var queries = 0; publicRpc.beforeStatus = { queries++ }
        val restarted = SolanaTransferService(chain, accounts, publicRpc, NativeSendQuoteStore(), NativeSendExecutor(journal),
            jp.co.soramitsu.wallet.impl.domain.SendPausePolicy.Unrestricted)
        assertTrue(runCatching { restarted.transfer(intent.copy(estimateFee = fee)) }.exceptionOrNull() is NativeSendException)
        assertEquals(0, queries); assertEquals(null, publicRpc.broadcasted); assertEquals(pending, journal.read(scope))
    }

    @Test fun newSolanaQuoteReadsCurrentSelectedEndpoint() = runBlocking {
        val chain = solanaChain()
        val selected = "https://selected.invalid/rpc//?key=public-fixture"
        val current = chain.copy(nodes = listOf(jp.co.soramitsu.core.models.ChainNode(selected, "New", true, false)))
        val rpc = FakeSolanaRpcClient()
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc,
            currentChain = { current }).provide(chain)
        service.getTransferFee(Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), chain.assets.single()))
        // The current selection is asked first; the public mainnet nodes follow under the same genesis binding.
        assertEquals(listOf(selected) + PUBLIC_SOLANA_MAINNET, rpc.endpoints)
        assertEquals(UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH, rpc.genesisHash)
    }

    @Test fun newSolanaQuoteRejectsMissingAndAmbiguousCurrentSelection() = runBlocking {
        val chain = solanaChain()
        for (nodes in listOf(emptyList(), chain.nodes.map { it.copy(isActive = false) }, chain.nodes + chain.nodes)) {
            val rpc = FakeSolanaRpcClient(); val quotes = NativeSendQuoteStore()
            val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc,
                currentChain = { chain.copy(nodes = nodes) }, quoteStore = quotes).provide(chain)
            val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), chain.assets.single(),
                quoteId = UUID.randomUUID().toString())
            assertTrue(runCatching { service.getTransferFee(intent) }.isFailure)
            assertTrue(rpc.endpoints.isEmpty()); assertTrue(quotes.reviews.value.isEmpty()); assertEquals(null, rpc.broadcasted)
        }
    }

    @Test fun reviewedSolanaQuoteKeepsItsEndpointsAfterSelectionChanges() = runBlocking {
        val chain = solanaChain(); var current = chain
        val rpc = FakeSolanaRpcClient(); val quotes = NativeSendQuoteStore()
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc,
            currentChain = { current }, quoteStore = quotes).provide(chain)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), chain.assets.single(),
            quoteId = UUID.randomUUID().toString())
        val fee = service.getTransferFee(intent); val reviewed = rpc.endpoints
        current = chain.copy(nodes = listOf(jp.co.soramitsu.core.models.ChainNode("https://new.invalid", "New", true, false)))
        assertEquals(fee, service.getTransferFee(intent))
        service.transfer(intent.copy(estimateFee = fee))
        assertEquals(reviewed, rpc.endpoints)
        assertEquals(rpc.simulated, rpc.broadcasted)
    }

    @Test fun restartedSolanaRetryUsesCurrentSelectionAndRetainsExactSignedBytes() = runBlocking {
        val chain = solanaChain(); val accounts = accountRepository(solanaMetaAccount(chain), MNEMONIC)
        val journal = testJournal(); val first = FakeSolanaRpcClient()
        first.beforeStatus = { throw java.io.IOException("Public fixture pending outcome") }
        val original = provider(accounts, solanaRpcClient = first, journal = journal).provide(chain)
        val intent = Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal("0.001"), chain.assets.single(),
            quoteId = UUID.randomUUID().toString())
        val reviewed = intent.copy(estimateFee = original.getTransferFee(intent)); original.transfer(reviewed)
        val retained = requireNotNull(journal.read("1:${chain.id.length}:${chain.id}"))
        val selected = "https://new.invalid/rpc//?key=public-fixture"
        val current = chain.copy(nodes = listOf(jp.co.soramitsu.core.models.ChainNode(selected, "New", true, false)))
        val retry = FakeSolanaRpcClient()
        val restarted = provider(accounts, solanaRpcClient = retry, journal = journal, currentChain = { current }).provide(chain)
        restarted.transfer(reviewed)
        assertEquals(listOf(selected) + PUBLIC_SOLANA_MAINNET, retry.endpoints)
        assertEquals(retained.signedPayload, retry.broadcasted)
        assertEquals(retained.transactionId, journal.read("1:${chain.id.length}:${chain.id}")?.transactionId)
    }

    @Test fun `solana broadcast verdicts release a first submission only when nothing can have been relayed`() = kotlinx.coroutines.test.runTest {
        val chain = solanaChain(); val scope = "1:${chain.id.length}:${chain.id}"
        for ((outcome, code) in listOf(SolanaBroadcastException.Outcome.NOT_SENT to NativeSendException.Code.PAYMENT_NOT_SENT,
            SolanaBroadcastException.Outcome.REFUSED to NativeSendException.Code.PAYMENT_REFUSED)) {
            val rpc = FakeSolanaRpcClient().apply { broadcastFailure = SolanaBroadcastException(outcome) }; val journal = testJournal()
            val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc, journal = journal).provide(chain)
            val intent = solanaIntent(chain)
            val error = runCatching { service.transfer(intent.copy(estimateFee = service.getTransferFee(intent))) }.exceptionOrNull()
            assertEquals(code, (error as NativeSendException).code)
            assertNull(journal.read(scope))
        }
        // A broadcast that may have been relayed keeps the exact payment, and a different payment waits for it.
        val rpc = FakeSolanaRpcClient().apply { broadcastFailure = SolanaBroadcastException(SolanaBroadcastException.Outcome.AMBIGUOUS) }
        val journal = testJournal()
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc, journal = journal).provide(chain)
        val intent = solanaIntent(chain)
        val signature = service.transfer(intent.copy(estimateFee = service.getTransferFee(intent)))
        val retained = requireNotNull(journal.read(scope))
        assertEquals(PendingWalletSend.State.Pending, retained.state); assertEquals(signature, retained.transactionId)
        val other = solanaIntent(chain, "0.002")
        val blocked = runCatching { service.transfer(other.copy(estimateFee = service.getTransferFee(other))) }.exceptionOrNull()
        assertEquals(NativeSendException.Code.PAYMENT_PENDING, (blocked as NativeSendException).code)
        assertEquals(retained, journal.read(scope))
    }

    @Test fun `solana expiry proven after a broadcast releases the payment only when two hosts prove it`() = kotlinx.coroutines.test.runTest {
        for (proving in 1..2) {
            val chain = solanaChain(); val scope = "1:${chain.id.length}:${chain.id}"; val journal = testJournal()
            val rpc = FakeSolanaRpcClient().apply { outcome = { SolanaSignatureOutcome.Expired(proving) } }
            val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc, journal = journal).provide(chain)
            val intent = solanaIntent(chain)
            val result = runCatching { service.transfer(intent.copy(estimateFee = service.getTransferFee(intent))) }
            if (proving == 2) {
                assertEquals(NativeSendException.Code.PAYMENT_EXPIRED, (result.exceptionOrNull() as NativeSendException).code)
                assertNull(journal.read(scope))
            } else {
                // One host alone cannot show that nothing left the wallet: the payment stays, and another one waits.
                assertEquals(result.getOrThrow(), journal.read(scope)?.transactionId)
                assertEquals(PendingWalletSend.State.Pending, journal.read(scope)?.state)
                val other = solanaIntent(chain, "0.002")
                val blocked = runCatching { service.transfer(other.copy(estimateFee = service.getTransferFee(other))) }.exceptionOrNull()
                assertEquals(NativeSendException.Code.PAYMENT_PENDING, (blocked as? NativeSendException)?.code)
            }
            assertEquals(1, rpc.broadcasts)
        }
    }

    @Test fun `solana payment of the same key in another wallet is not paid again`() = kotlinx.coroutines.test.runTest {
        val chain = solanaChain(); val journal = WalletSendJournal(jp.co.soramitsu.testshared.InMemoryKeyringPreferences())
        val rpc = FakeSolanaRpcClient().apply { broadcastFailure = SolanaBroadcastException(SolanaBroadcastException.Outcome.AMBIGUOUS) }
        suspend fun pay(walletId: Long): Result<String> {
            val service = provider(accountRepository(solanaMetaAccount(chain).copy(id = walletId), MNEMONIC), solanaRpcClient = rpc,
                journal = journal).provide(chain)
            val intent = solanaIntent(chain)
            return runCatching { service.transfer(intent.copy(estimateFee = service.getTransferFee(intent))) }
        }
        val first = pay(1).getOrThrow()
        rpc.broadcastFailure = null
        val second = pay(2).exceptionOrNull()
        assertEquals(NativeSendException.Code.PAYMENT_PENDING, (second as? NativeSendException)?.code)
        assertEquals(first, (second as NativeSendException).transactionId)
        assertNull(rpc.broadcasted)
    }

    @Test fun `bitcoin payment of the same key in another wallet is not paid again`() = kotlinx.coroutines.test.runTest {
        val chain = bitcoinChain(); val journal = WalletSendJournal(jp.co.soramitsu.testshared.InMemoryKeyringPreferences())
        val client = FakeBitcoinIndexerClient()
        suspend fun pay(walletId: Long): Result<String> {
            val service = provider(accountRepository(bitcoinMetaAccount(chain).copy(id = walletId), MNEMONIC), bitcoinIndexerClient = client,
                journal = journal).provide(chain)
            val intent = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal("0.0005"), chain.assets.single(), quoteId = UUID.randomUUID().toString())
            return runCatching { service.transfer(intent.copy(estimateFee = service.getTransferFee(intent))) }
        }
        val first = pay(1).getOrThrow()
        val second = pay(2).exceptionOrNull()
        assertEquals(NativeSendException.Code.PAYMENT_PENDING, (second as? NativeSendException)?.code)
        assertEquals(first, (second as NativeSendException).transactionId)
        assertEquals(1, client.broadcastCalls)
    }

    /** Quotes with the canned client, while broadcast and status go through the production client to [services]. */
    private inner class BitcoinSender(
        val services: EsploraServices,
        val journal: WalletSendJournal = WalletSendJournal(jp.co.soramitsu.testshared.InMemoryKeyringPreferences()),
        walletId: Long = 1
    ) {
        private val chain = bitcoinChain()
        val scope = "$walletId:${chain.id.length}:${chain.id}"

        /** The payments whose history rows were closed, and whether as failed. */
        val closed = mutableListOf<Pair<String, Boolean>>()
        private val service = provider(accountRepository(bitcoinMetaAccount(chain).copy(id = walletId), MNEMONIC),
            bitcoinIndexerClient = object : BitcoinIndexerClient by services.client {
                private val quotes = FakeBitcoinIndexerClient()
                override suspend fun address(address: String, network: BitcoinIndexerRoutes.Network, baseUrl: String?) = quotes.address(address, network, baseUrl)
                override suspend fun utxos(address: String, network: BitcoinIndexerRoutes.Network, baseUrl: String?) = quotes.utxos(address, network, baseUrl)
                override suspend fun feeEstimates(network: BitcoinIndexerRoutes.Network, baseUrl: String?) = quotes.feeEstimates(network, baseUrl)
            }, journal = journal, onPaymentReleased = { payment, failed -> closed += payment.transactionId to failed }).provide(chain)
        fun review(amount: String = "0.0005") =
            Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal(amount), chain.assets.single(), quoteId = UUID.randomUUID().toString())
        suspend fun send(intent: Transfer = review()) = runCatching { service.transfer(intent.copy(estimateFee = service.getTransferFee(intent))) }
        val record get() = journal.read(scope)
    }

    private val Result<String>.sendError get() = exceptionOrNull() as? NativeSendException

    @Test fun `bitcoin payment that every service refused is released and the next one goes out`() = kotlinx.coroutines.test.runTest {
        // Its coin was spent on another device: no service takes it, and no block or mempool has it.
        val wallet = BitcoinSender(EsploraServices())
        val refused = wallet.send()
        assertEquals(NativeSendException.Code.PAYMENT_REFUSED, refused.sendError?.code)
        assertNull(wallet.record)
        assertEquals(listOf("blockstream.info", "mempool.space"), wallet.services.broadcasts.map { it.first })
        wallet.services.onBroadcast = { 200 to requireNotNull(wallet.record).transactionId }
        val sent = wallet.send(wallet.review("0.0004")).getOrThrow()
        assertEquals(sent, wallet.record?.transactionId); assertNotEquals(refused.sendError?.transactionId, sent)
        assertEquals(3, wallet.services.broadcasts.size)

        // No service could be reached at all.
        val offline = BitcoinSender(EsploraServices().apply { onBroadcast = { throw java.net.UnknownHostException(it) } })
        assertEquals(NativeSendException.Code.PAYMENT_NOT_SENT, offline.send().sendError?.code)
        assertNull(offline.record)
    }

    @Test fun `bitcoin payment that one service may have taken stays pending whatever the other one says`() = kotlinx.coroutines.test.runTest {
        val answers = listOf<(String) -> Pair<Int, String>>(
            { if (it == "blockstream.info") throw java.net.SocketTimeoutException("timeout") else EsploraServices.REFUSED },
            { if (it == "blockstream.info") EsploraServices.REFUSED else throw java.net.SocketTimeoutException("timeout") },
            { if (it == "blockstream.info") EsploraServices.REFUSED else 503 to "" },
            { if (it == "blockstream.info") EsploraServices.REFUSED else 400 to "txn-already-in-mempool" })
        for (answer in answers) {
            val wallet = BitcoinSender(EsploraServices().apply { onBroadcast = answer })
            val first = wallet.review()
            val sent = wallet.send(first).getOrThrow()
            assertEquals(PendingWalletSend.State.Pending, wallet.record?.state); assertEquals(sent, wallet.record?.transactionId)
            // Now every service refuses it, which says nothing about the first time, and a different payment has to wait.
            wallet.services.onBroadcast = { EsploraServices.REFUSED }
            assertEquals(sent, wallet.send(first).getOrThrow())
            val before = wallet.services.broadcasts.size
            assertEquals(NativeSendException.Code.PAYMENT_PENDING, wallet.send(wallet.review("0.0004")).sendError?.code)
            assertEquals(before, wallet.services.broadcasts.size); assertEquals(sent, wallet.record?.transactionId)
            assertEquals(1, wallet.services.broadcasts.map { it.second }.distinct().size)
        }
        // Every service refused it, but one lists it: it is out.
        val seen = BitcoinSender(EsploraServices())
        seen.services.onBroadcast = { seen.services.list(seen.record!!.transactionId, confirmed = false); EsploraServices.REFUSED }
        val listed = seen.send().getOrThrow()
        assertEquals(listed, seen.record?.transactionId); assertEquals(PendingWalletSend.State.Pending, seen.record?.state)
    }

    @Test fun `bitcoin payment whose answer was lost is held and not sent twice by the http client`() = kotlinx.coroutines.test.runTest {
        for (second in listOf(429 to "slow down", EsploraServices.REFUSED)) {
            DroppingServer { DroppingServer.Reply(second.first, second.second) }.use { blockstream ->
                val wallet = BitcoinSender(EsploraServices().apply { servers = mapOf("blockstream.info" to blockstream) })
                val first = wallet.send()
                assertEquals(1, blockstream.submissions.size)
                val held = requireNotNull(wallet.record); assertEquals(PendingWalletSend.State.Pending, held.state)
                assertEquals(held.transactionId, first.getOrNull() ?: first.sendError?.transactionId)
                assertEquals(NativeSendException.Code.PAYMENT_PENDING, wallet.send(wallet.review("0.0004")).sendError?.code)
                assertEquals(held, wallet.record); assertEquals(1, blockstream.submissions.size)
            }
        }
    }

    @Test fun `solana payment whose answer was lost is held and not sent twice by the http client`() = kotlinx.coroutines.test.runTest {
        val chain = solanaChain()
        val account = accountRepository(solanaMetaAccount(chain), MNEMONIC)
        for (status in listOf(429, 400)) {
            val journal = testJournal(); val scope = "1:${chain.id.length}:${chain.id}"
            DroppingServer({ _, body -> "sendTransaction" in body },
                { _, body -> DroppingServer.Reply(200, solanaRead(JsonParser.parseString(body).asJsonObject).toString()) }
            ) { DroppingServer.Reply(status, "refused") }.use { node ->
                val api = NetworkModule().provideSolanaRpcApi(NetworkApiCreator(OkHttpClient(), "https://placeholder.com"))
                val rpc = rpcBacked(FakeSolanaRpcClient(), RetrofitSolanaRpcClient(api, node.url, emptyList()))
                val service = provider(account, solanaRpcClient = rpc, journal = journal).provide(chain)
                suspend fun send(amount: String) = solanaIntent(chain, amount).let { runCatching { service.transfer(it.copy(estimateFee = service.getTransferFee(it))) } }
                val first = send("0.001")
                assertEquals(1, node.submissions.size)
                val held = requireNotNull(journal.read(scope)); assertEquals(PendingWalletSend.State.Pending, held.state)
                assertEquals(held.transactionId, first.getOrNull() ?: first.sendError?.transactionId)
                assertEquals(NativeSendException.Code.PAYMENT_PENDING, send("0.002").sendError?.code)
                assertEquals(held, journal.read(scope)); assertEquals(1, node.submissions.size)
            }
        }
    }

    @Test fun `bitcoin payment whose coin a confirmed transaction spent is released once in every wallet with the key`() = kotlinx.coroutines.test.runTest {
        for (walletId in listOf(1L, 2L)) {
            val services = EsploraServices().apply { onBroadcast = { throw java.net.SocketTimeoutException("timeout") } }
            val recorded = BitcoinSender(services); val wallet = BitcoinSender(services, recorded.journal, walletId)
            val lost = recorded.send().getOrThrow()
            // The other transaction is only in the mempool: a miner can still take either of them.
            services.spend(TXID, 1, by = "33".repeat(32), confirmed = false)
            assertEquals(NativeSendException.Code.PAYMENT_PENDING, wallet.send(wallet.review("0.0004")).sendError?.code)
            assertEquals(lost, recorded.record?.transactionId)
            services.spend(TXID, 1, by = "33".repeat(32), confirmed = true)
            val before = services.broadcasts.size
            val released = wallet.send(wallet.review("0.0004")).sendError
            assertEquals("PRIOR_PAYMENT_REPLACED", released?.code?.name); assertEquals(lost, released?.transactionId)
            assertNull(recorded.record); assertEquals(before, services.broadcasts.size); assertEquals(listOf(lost to true), wallet.closed)
            services.found.clear()
            services.onBroadcast = { 200 to requireNotNull(wallet.record).transactionId }
            assertEquals(wallet.send(wallet.review("0.0004")).getOrThrow(), wallet.record?.transactionId)
            assertEquals(before + 1, services.broadcasts.size)
        }
    }

    @Test fun `bitcoin payment that spent its own coin was sent and is never called replaced`() = kotlinx.coroutines.test.runTest {
        val wallet = BitcoinSender(EsploraServices().apply { onBroadcast = { throw java.net.SocketTimeoutException("timeout") } })
        val first = wallet.review(); val sent = wallet.send(first).getOrThrow()
        wallet.services.spend(TXID, 1, by = sent, confirmed = false)
        assertEquals(sent, wallet.send(first).getOrThrow()); assertEquals(PendingWalletSend.State.Pending, wallet.record?.state)
        wallet.services.spend(TXID, 1, by = sent, confirmed = true)
        assertEquals(sent, wallet.send(first).getOrThrow()); assertEquals(PendingWalletSend.State.Confirmed, wallet.record?.state)
        // The same review again when another transaction took the coin: that payment is over and nothing is sent.
        val replaced = BitcoinSender(EsploraServices().apply { onBroadcast = { throw java.net.SocketTimeoutException("timeout") } })
        val lost = replaced.review(); replaced.send(lost).getOrThrow()
        replaced.services.spend(TXID, 1, by = "33".repeat(32), confirmed = true)
        assertEquals("PAYMENT_REPLACED", replaced.send(lost).sendError?.code?.name); assertNull(replaced.record)
    }

    @Test fun `solana payment found expired before a new one stops that call and the next confirmation sends`() = kotlinx.coroutines.test.runTest {
        val chain = solanaChain(); val scope = "1:${chain.id.length}:${chain.id}"; val journal = testJournal()
        val rpc = FakeSolanaRpcClient().apply { broadcastFailure = SolanaBroadcastException(SolanaBroadcastException.Outcome.AMBIGUOUS) }
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc, journal = journal).provide(chain)
        val first = solanaIntent(chain)
        val lost = service.transfer(first.copy(estimateFee = service.getTransferFee(first)))
        rpc.broadcastFailure = null; rpc.outcome = { SolanaSignatureOutcome.Expired(2) }
        val next = solanaIntent(chain, "0.002"); val fee = service.getTransferFee(next); val broadcasts = rpc.broadcasts
        val stopped = runCatching { service.transfer(next.copy(estimateFee = fee)) }.exceptionOrNull()
        assertEquals(NativeSendException.Code.PRIOR_PAYMENT_EXPIRED, (stopped as NativeSendException).code)
        assertEquals(lost, stopped.transactionId); assertEquals(broadcasts, rpc.broadcasts); assertNull(journal.read(scope))
        rpc.outcome = null
        val sent = service.transfer(next.copy(estimateFee = fee))
        assertEquals(broadcasts + 1, rpc.broadcasts); assertEquals(sent, journal.read(scope)?.transactionId)
    }

    @Test fun `solana never broadcasts a retained payment once its blockhash height has passed`() = kotlinx.coroutines.test.runTest {
        val chain = solanaChain(); val scope = "1:${chain.id.length}:${chain.id}"; val journal = testJournal()
        // The quote's last valid height is 99: still valid while signing, past it by the time of the broadcast.
        val rpc = FakeSolanaRpcClient().apply { heightProvider = { if (journal.read(scope) == null) 1L else 100L } }
        val service = provider(accountRepository(solanaMetaAccount(chain), MNEMONIC), solanaRpcClient = rpc, journal = journal).provide(chain)
        val intent = solanaIntent(chain)
        val signature = service.transfer(intent.copy(estimateFee = service.getTransferFee(intent)))
        assertEquals(0, rpc.broadcasts); assertEquals(null, rpc.broadcasted)
        // It stays pending until the network proves the expiry.
        assertEquals(signature, journal.read(scope)?.transactionId)
        assertEquals(PendingWalletSend.State.Pending, journal.read(scope)?.state)
    }

    @Test fun `solana refusal and ambiguity reach the wallet through the production RPC client`() = kotlinx.coroutines.test.runTest {
        val chain = solanaChain(); val scope = "1:${chain.id.length}:${chain.id}"
        val accounts = accountRepository(solanaMetaAccount(chain), MNEMONIC)
        // Every endpoint refuses the request before a node sees it: nothing was sent.
        var journal = testJournal()
        var service = provider(accounts, solanaRpcClient = rpcBacked { _, method, _ ->
            if (method == "sendTransaction") throw HttpException(Response.error<JsonObject>(403, "".toResponseBody(null))) else null
        }, journal = journal).provide(chain)
        var intent = solanaIntent(chain)
        val notSent = runCatching { service.transfer(intent.copy(estimateFee = service.getTransferFee(intent))) }.exceptionOrNull()
        assertEquals(NativeSendException.Code.PAYMENT_NOT_SENT, (notSent as NativeSendException).code)
        assertNull(journal.read(scope))

        // A node's preflight verdict refuses the transaction before relaying it: released, and no other node is asked.
        val refusals = mutableListOf<String>()
        journal = testJournal()
        service = provider(accounts, solanaRpcClient = rpcBacked { url, method, body ->
            if (method == "sendTransaction") rpcError(body, -32002, "Transaction simulation failed").also { refusals += url } else null
        }, journal = journal).provide(chain)
        intent = solanaIntent(chain)
        val refused = runCatching { service.transfer(intent.copy(estimateFee = service.getTransferFee(intent))) }.exceptionOrNull()
        assertEquals(NativeSendException.Code.PAYMENT_REFUSED, (refused as NativeSendException).code)
        assertNull(journal.read(scope)); assertEquals(listOf(UniversalWalletRegistry.SOLANA_MAINNET_RPC_URL), refusals)

        // A gateway error after the request may have been relayed, then timeouts: the payment stays retained and
        // every later endpoint is asked only to relay the same bytes.
        val relays = mutableListOf<JsonObject>()
        journal = testJournal()
        service = provider(accounts, solanaRpcClient = rpcBacked { url, method, body ->
            when {
                method != "sendTransaction" -> null
                url == UniversalWalletRegistry.SOLANA_MAINNET_RPC_URL -> rpcError(body, -32603, "Internal error")
                else -> { relays += body; throw java.net.SocketTimeoutException("timeout") }
            }
        }, journal = journal).provide(chain)
        intent = solanaIntent(chain)
        val signature = service.transfer(intent.copy(estimateFee = service.getTransferFee(intent)))
        val retained = requireNotNull(journal.read(scope))
        assertEquals(PendingWalletSend.State.Pending, retained.state); assertEquals(signature, retained.transactionId)
        assertEquals(2, relays.size)
        assertTrue(relays.all { it["params"].asJsonArray[1].asJsonObject["skipPreflight"].asBoolean })
    }

    @Test
    fun malformedIrohaChainDoesNotFallThroughToAnotherTransferService() {
        val chain = irohaChain()
        assertThrows(IllegalArgumentException::class.java) { provider().provide(chain.copy(id = "unknown-ledger")) }
        val variant = chain.copy(id = chain.id.uppercase(), externalApi = null)
        assertThrows(IllegalArgumentException::class.java) { provider().provide(variant) }
    }

    private fun provider(
        accountRepository: AccountRepository = mock(AccountRepository::class.java),
        keyPairProvider: KeypairProvider = mock(KeypairProvider::class.java),
        bitcoinIndexerClient: BitcoinIndexerClient = FakeBitcoinIndexerClient(),
        solanaRpcClient: SolanaRpcClient = FakeSolanaRpcClient(),
        solanaBalanceSync: SolanaBalanceSync = SolanaBalanceSync(FakeSolanaIndexerClient()),
        irohaToriiClient: IrohaToriiClient = FakeIrohaToriiClient(),
        irohaTransferSigner: IrohaTransferSigner = UnavailableIrohaTransferSigner,
        tonRemoteSource: TonRemoteSource = mock(TonRemoteSource::class.java),
        currentChain: (suspend (String) -> Chain)? = null,
        quoteStore: NativeSendQuoteStore = NativeSendQuoteStore(),
        journal: WalletSendJournal = testJournal(),
        wrappedAccounts: jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts? = null,
        onPaymentReleased: suspend (PendingWalletSend, Boolean) -> Unit = { _, _ -> }
    ): TransferServiceProvider {
        return TransferServiceProvider(
            substrateSource = mock(SubstrateRemoteSource::class.java),
            ethereumRemoteSource = mock(EthereumRemoteSource::class.java),
            keyPairRepository = keyPairProvider,
            accountRepository = accountRepository,
            tonRemoteSource = tonRemoteSource,
            assetDao = mock(AssetDao::class.java),
            bitcoinIndexerClient = bitcoinIndexerClient,
            solanaRpcClient = solanaRpcClient,
            solanaBalanceSync = solanaBalanceSync,
            irohaToriiClient = irohaToriiClient,
            irohaTransferSigner = irohaTransferSigner,
            sendJournal = journal,
            currentChain = currentChain,
            wrappedAccounts = wrappedAccounts,
            quoteStore = quoteStore,
            onPaymentReleased = onPaymentReleased
        )
    }

    private fun solanaIntent(chain: Chain, amount: String = "0.001") =
        Transfer(SOLANA_ADDRESS, SOLANA_RECIPIENT, BigDecimal(amount), chain.assets.single(), quoteId = UUID.randomUUID().toString())

    /**
     * Quotes, signs and simulates with the canned client, while broadcast and status go through the production
     * JSON-RPC client over [answer]; a null answer uses the default: mainnet genesis, finalized progress not yet
     * past the payment's last valid height (99), and no trace of the signature.
     */
    private fun rpcBacked(quotes: FakeSolanaRpcClient = FakeSolanaRpcClient(),
        answer: suspend (url: String, method: String, body: JsonObject) -> JsonObject?): SolanaRpcClient {
        val api = object : SolanaRpcApi {
            override suspend fun postJsonRpc(url: String, body: JsonObject): JsonObject =
                answer(url, body["method"].asString, body) ?: solanaRead(body)
        }
        return rpcBacked(quotes, RetrofitSolanaRpcClient(api, providers = WalletProviderPool { 0L }))
    }

    private fun solanaRead(body: JsonObject): JsonObject {
        val id = body["id"].asLong
        return when (val method = body["method"].asString) {
            "getGenesisHash" -> rpcResult(id, "\"${UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH}\"")
            "getEpochInfo" -> rpcResult(id, """{"absoluteSlot":1000,"blockHeight":50,"epoch":1,"slotIndex":5,"slotsInEpoch":432000}""")
            "getSignatureStatuses" -> rpcResult(id, """{"context":{"slot":1000},"value":[null]}""")
            else -> error("Unexpected JSON-RPC method $method")
        }
    }

    private fun rpcBacked(quotes: FakeSolanaRpcClient, production: SolanaRpcClient): SolanaRpcClient {
        return object : SolanaRpcClient by quotes {
            override fun withGenesisHash(expectedGenesisHash: String): SolanaRpcClient = this
            override fun withEndpoints(rpcUrls: List<String>): SolanaRpcClient = this
            override suspend fun sendRawTransaction(transactionBase64: String, options: SolanaBroadcastOptions, rpcUrl: String?): String =
                production.sendRawTransaction(transactionBase64, options, rpcUrl)
            override suspend fun signatureOutcome(signature: String, lastValidBlockHeight: Long, rpcUrl: String?): SolanaSignatureOutcome =
                production.signatureOutcome(signature, lastValidBlockHeight, rpcUrl)
        }
    }

    private fun rpcResult(id: Long, json: String): JsonObject =
        JsonParser.parseString("""{"jsonrpc":"2.0","id":$id,"result":$json}""").asJsonObject

    private fun rpcError(body: JsonObject, code: Int, message: String): JsonObject =
        JsonParser.parseString("""{"jsonrpc":"2.0","id":${body["id"]},"error":{"code":$code,"message":"$message"}}""").asJsonObject

    private fun testJournal() = WalletSendJournal(testPreferences())

    private fun testPreferences(values: MutableMap<String, String> = mutableMapOf()): Preferences {
        val preferences = mock(Preferences::class.java)
        `when`(preferences.getString(anyString())).thenAnswer { values[it.getArgument<String>(0)] }
        `when`(preferences.replaceStringsDurably(anyMap(), anySet())).thenAnswer {
            values.putAll(it.getArgument<Map<String, String>>(0)); it.getArgument<Set<String>>(1).forEach(values::remove); true
        }
        return preferences
    }

    private fun accountRepository(
        metaAccount: MetaAccount,
        mnemonic: String?,
        substrateDerivationPath: String? = null
    ): AccountRepository {
        val accountRepository = mock(AccountRepository::class.java)

        runBlocking {
            `when`(accountRepository.getSelectedMetaAccount()).thenReturn(metaAccount)
            `when`(accountRepository.getSubstrateSecrets(metaAccount.id)).thenReturn(
                mnemonic?.let {
                    SubstrateSecrets(
                        substrateKeyPair = BaseKeypair(ByteArray(32), ByteArray(32)),
                        entropy = MnemonicCreator.fromWords(it).entropy,
                        substrateDerivationPath = substrateDerivationPath
                    )
                }
            )
            `when`(accountRepository.getEthereumSecrets(metaAccount.id)).thenReturn(null)
            `when`(accountRepository.getTonSecrets(metaAccount.id)).thenReturn(null)
        }

        return accountRepository
    }

    private class FakeBitcoinIndexerClient(
        private val broadcastResponse: String = EXPECTED_TXID,
        /** Confirmed sats per address; each funded address holds one output of [TXID]. */
        private val funded: Map<String, Long> = mapOf(MAINNET_ADDRESS to 100_000)
    ) : BitcoinIndexerClient {
        var wrappedReads = 0
        var lastBroadcastTxHex: String? = null
            private set
        var lastBroadcastNetwork: BitcoinIndexerRoutes.Network? = null
            private set
        var lastBroadcastBaseUrl: String? = null
            private set
        var broadcastCalls = 0
        var spent = false
        var feeEstimateCalls = 0
            private set
        var utxoCalls = 0
            private set

        override suspend fun address(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): BitcoinEsploraAddress {
            if (address.startsWith("3")) wrappedReads++
            return BitcoinEsploraAddress(
                address = address,
                chainStats = funded[address]?.let { BitcoinEsploraStats(1, it, 0, 0, 1) } ?: BitcoinEsploraStats(0, 0, 0, 0, 0),
                mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
            )
        }

        override suspend fun utxos(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): List<BitcoinEsploraUtxo> {
            utxoCalls += 1
            val value = funded[address]
            if (spent || value == null) return emptyList()
            return listOf(
                BitcoinEsploraUtxo(
                    txid = TXID,
                    vout = 1L + funded.keys.indexOf(address),
                    value = value,
                    status = BitcoinEsploraTxStatus(confirmed = true)
                )
            )
        }

        override suspend fun transactions(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?,
            lastSeenTxid: String?,
            mempool: Boolean
        ): List<BitcoinEsploraTransaction> = emptyList()

        override suspend fun feeEstimates(
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): Map<String, Double> {
            feeEstimateCalls += 1
            return mapOf("2" to 2.0)
        }

        override suspend fun broadcastTransaction(
            txHex: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): String {
            broadcastCalls++
            lastBroadcastTxHex = txHex
            lastBroadcastNetwork = network
            lastBroadcastBaseUrl = baseUrl

            return broadcastResponse
        }
    }

    private class FakeSolanaRpcClient(
        private val fee: Long? = 5_000L,
        private val simulationError: String? = null,
        private val existingAccounts: Set<String> = emptySet(),
        /** The sender: it holds the SOL and owns the token account. */
        private val owner: String = SOLANA_ADDRESS
    ) : SolanaRpcClient {
        val urls = mutableListOf<String?>()
        var endpoints = emptyList<String>()
        var height = 1L
        var tokenProgram = SPL_TOKEN_PROGRAM_ID
        var lastSimulationOptions: SolanaSimulationOptions? = null
        var simulated: String? = null
        var broadcasted: String? = null
        var genesisHash: String? = null
        var beforeFee: suspend () -> Unit = {}
        var beforeStatus: suspend () -> Unit = {}
        /** Thrown by every broadcast once set, before anything is recorded as broadcast. */
        var broadcastFailure: Throwable? = null
        var broadcasts = 0
        /** Replaces the status-derived outcome, for example to prove an expiry. */
        var outcome: (suspend () -> SolanaSignatureOutcome)? = null
        var heightProvider: (() -> Long)? = null
        override fun withGenesisHash(expectedGenesisHash: String): SolanaRpcClient { genesisHash = expectedGenesisHash; return this }
        override fun withEndpoints(rpcUrls: List<String>): SolanaRpcClient { endpoints = rpcUrls; return this }
        override suspend fun balance(address: String, commitment: SolanaRpcCommitment, rpcUrl: String?) = 10_000_000_000L
        override suspend fun blockHeight(commitment: SolanaRpcCommitment, rpcUrl: String?) = heightProvider?.invoke() ?: height
        override suspend fun signatureOutcome(signature: String, lastValidBlockHeight: Long, rpcUrl: String?): SolanaSignatureOutcome =
            outcome?.invoke() ?: super.signatureOutcome(signature, lastValidBlockHeight, rpcUrl)
        override suspend fun recentPrioritizationFees(rpcUrl: String?) = listOf(1000L)
        override suspend fun signatureStatus(signature: String, rpcUrl: String?): SolanaRpcSignatureStatus? {
            beforeStatus()
            return if (broadcasted == null) null else SolanaRpcSignatureStatus(10, "confirmed", 1, null)
        }
        override suspend fun accountInfo(address: String, commitment: SolanaRpcCommitment, rpcUrl: String?): SolanaRpcAccountInfo? {
            if (address == SPL_TOKEN_MINT) {
                val bytes = ByteArray(82); bytes[44] = 6; bytes[45] = 1
                return SolanaRpcAccountInfo(tokenProgram, 2_039_280, false, Base64.getEncoder().encodeToString(bytes))
            }
            if (address == SPL_TOKEN_SOURCE_ACCOUNT) {
                val bytes = ByteArray(165)
                SolanaPublicKeyCodec.decode(SPL_TOKEN_MINT).copyInto(bytes, 0)
                SolanaPublicKeyCodec.decode(owner).copyInto(bytes, 32)
                java.nio.ByteBuffer.wrap(bytes, 64, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(5_000_000L)
                bytes[108] = 1
                return SolanaRpcAccountInfo(tokenProgram, 2_039_280, false, Base64.getEncoder().encodeToString(bytes))
            }
            return if (address == owner || address == SOLANA_RECIPIENT) SolanaRpcAccountInfo("11111111111111111111111111111111", 10_000_000_000, false, "") else null
        }
        override suspend fun tokenAccounts(address: String, programAddress: String, commitment: SolanaRpcCommitment, rpcUrl: String?) =
            listOf(SolanaRpcTokenAccount(SPL_TOKEN_SOURCE_ACCOUNT, owner, SPL_TOKEN_MINT, tokenProgram, BigInteger.valueOf(5_000_000), 6, false))
        val accountExistenceChecks = mutableListOf<String>()
        var lastExpectedSignature: String? = null
            private set

        override suspend fun latestBlockhash(
            commitment: SolanaRpcCommitment,
            rpcUrl: String?
        ): SolanaLatestBlockhashResponse {
            urls += rpcUrl
            return SolanaLatestBlockhashResponse(
                context = SolanaRpcContext(slot = 1),
                value = SolanaLatestBlockhash(blockhash = SOLANA_BLOCKHASH, lastValidBlockHeight = 99)
            )
        }

        override suspend fun feeForMessage(
            messageBase64: String,
            commitment: SolanaRpcCommitment,
            rpcUrl: String?
        ): SolanaFeeForMessageResponse {
            urls += rpcUrl
            beforeFee()
            return SolanaFeeForMessageResponse(SolanaRpcContext(slot = 2), fee)
        }

        override suspend fun minimumBalanceForRentExemption(
            dataLength: Int,
            commitment: SolanaRpcCommitment,
            rpcUrl: String?
        ): Long {
            urls += rpcUrl
            return if (dataLength == 170) 2_074_080L else 2_039_280L
        }

        override suspend fun accountExists(
            address: String,
            commitment: SolanaRpcCommitment,
            rpcUrl: String?
        ): Boolean {
            urls += rpcUrl
            accountExistenceChecks += address
            return address in existingAccounts
        }

        override suspend fun simulateTransaction(
            transactionBase64: String,
            options: SolanaSimulationOptions,
            rpcUrl: String?
        ): SolanaSimulationResponse {
            urls += rpcUrl
            simulated = transactionBase64
            lastSimulationOptions = options
            return SolanaSimulationResponse(
                context = SolanaRpcContext(slot = 3),
                value = SolanaSimulationValue(
                    errorJson = simulationError,
                    logs = listOf("Program log: ok"),
                    replacementBlockhash = null,
                    unitsConsumed = 42
                )
            )
        }

        override suspend fun sendRawTransaction(
            transactionBase64: String,
            options: SolanaBroadcastOptions,
            rpcUrl: String?
        ): String {
            urls += rpcUrl
            broadcasts++
            broadcastFailure?.let { throw it }
            broadcasted = transactionBase64
            lastExpectedSignature = firstSignature(transactionBase64)
            return lastExpectedSignature!!
        }
    }

    private class FakeSolanaIndexerClient(
        private val tokens: List<SolanaTokenBalance> = emptyList()
    ) : SolanaIndexerClient {
        var lastBalancesWallet: String? = null
            private set
        var lastBalancesBaseUrl: String? = null
            private set

        override suspend fun serviceInfo(baseUrl: String?): SolanaIndexerServiceInfo {
            return SolanaIndexerServiceInfo(
                schemaVersion = 1,
                serviceId = "si.soramitsu.io",
                serviceName = "Soramitsu Solana Indexer",
                ecosystem = "solana",
                chainId = "solana:mainnet",
                network = "mainnet-beta",
                publicBaseUrl = UniversalWalletRegistry.SOLANA_INDEXER_BASE_URL,
                readOnly = true
            )
        }

        override suspend fun verifyServiceInfo(baseUrl: String?): SolanaIndexerServiceInfo {
            return serviceInfo(baseUrl)
        }

        override suspend fun balances(wallet: String, baseUrl: String?): SolanaWalletBalancesResponse {
            lastBalancesWallet = wallet
            lastBalancesBaseUrl = baseUrl
            return SolanaWalletBalancesResponse(
                wallet = wallet,
                native = SolanaNativeBalance(
                    lamports = "10000000000",
                    uiAmountString = "10"
                ),
                tokens = tokens,
                total = 1 + tokens.size,
                syncedAt = 1L
            )
        }

        override suspend fun assets(wallet: String, baseUrl: String?): SolanaWalletAssetsResponse {
            return SolanaWalletAssetsResponse(wallet = wallet, total = 0, syncedAt = 1L)
        }

        override suspend fun state(wallet: String, baseUrl: String?): SolanaWalletStateResponse {
            return SolanaWalletStateResponse(
                wallet = wallet,
                exists = true,
                lamports = "10000000000",
                executable = false,
                dataLength = 0,
                syncedAt = 1L
            )
        }

        override suspend fun transactions(
            wallet: String,
            baseUrl: String?,
            before: String?,
            limit: Int
        ): SolanaWalletTransactionsResponse {
            return SolanaWalletTransactionsResponse(
                wallet = wallet,
                limit = limit,
                total = 0,
                syncedAt = 1L
            )
        }

        override suspend fun tokenMetadata(mint: String, baseUrl: String?): SolanaTokenMetadata {
            return SolanaTokenMetadata(
                mint = mint,
                exists = false,
                program = "spl-token",
                syncedAt = 1L
            )
        }

        override suspend fun tokenMetadataBatch(
            mints: List<String>,
            baseUrl: String?
        ): SolanaTokenMetadataBatchResponse {
            return SolanaTokenMetadataBatchResponse(total = 0, syncedAt = 1L)
        }
    }

    private class FakeIrohaTransferSigner : IrohaTransferSigner {
        override suspend fun quoteNativeFee(request: IrohaTransferFeeRequest) = BigDecimal("0.01")

        var lastRequest: IrohaTransferSigningRequest? = null
            private set

        override suspend fun buildAndSignTransfer(request: IrohaTransferSigningRequest): IrohaSignedTransfer {
            lastRequest = request

            return IrohaSignedTransfer(
                signedTransaction = SIGNED_TRANSACTION_BYTES,
                transactionHashHex = SIGNED_TRANSACTION_HASH
            )
        }
    }

    private class FakeIrohaToriiClient : IrohaToriiClient {
        var spendable: String? = null
        var postCount = 0
        var lastSubmittedNorito: ByteArray? = null
            private set
        var lastSubmitBaseUrl: String? = null
            private set

        override suspend fun health(baseUrl: String?): String = "ok"

        override suspend fun accounts(
            baseUrl: String?,
            limit: Int?,
            cursor: String?
        ): IrohaAccountListResponse = error("Unexpected Iroha accounts call")

        override suspend fun account(
            accountId: String,
            baseUrl: String?,
            network: UniversalWalletRegistry.IrohaNetwork
        ): IrohaAccountListItem = error("Unexpected Iroha account call")

        override suspend fun accountAssets(
            accountId: String,
            baseUrl: String?,
            limit: Int?,
            cursor: String?,
            network: UniversalWalletRegistry.IrohaNetwork
        ): IrohaAccountAssetListResponse {
            assertEquals(network.toriiBaseUrl, baseUrl)
            return IrohaAccountAssetListResponse(listOf(IrohaAccountAssetListItem(
                accountId = accountId, asset = network.nativeAsset.id, scope = "global", quantity = requireNotNull(spendable)
            )))
        }

        override suspend fun assetDefinitions(baseUrl: String?): IrohaAssetDefinitionListResponse {
            error("Unexpected Iroha asset-definitions call")
        }

        override suspend fun submitTransaction(
            noritoBytes: ByteArray,
            baseUrl: String?
        ): IrohaTransactionSubmissionReceipt {
            postCount++
            lastSubmittedNorito = noritoBytes
            lastSubmitBaseUrl = baseUrl

            return IrohaTransactionSubmissionReceipt(
                payload = IrohaTransactionSubmissionPayload(
                    txHash = SIGNED_TRANSACTION_HASH,
                    entrypointHash = SIGNED_TRANSACTION_HASH,
                    signedTransactionHash = SIGNED_TRANSACTION_HASH,
                    submittedAtMs = 1L,
                    submittedAtHeight = 2L
                )
            )
        }

        override suspend fun transactionStatus(
            hash: String,
            baseUrl: String?,
            scope: IrohaToriiRoutes.TransactionStatusScope
        ): IrohaPipelineTransactionStatusResponse {
            assertEquals(lastSubmitBaseUrl, baseUrl)
            assertEquals(SIGNED_TRANSACTION_HASH, hash)
            assertEquals(IrohaToriiRoutes.TransactionStatusScope.Global, scope)
            return IrohaPipelineTransactionStatusResponse(hash, IrohaPipelineTransactionStatus("Applied", 3), "global", "state")
        }

        override suspend fun accountHistory(
            accountId: String,
            baseUrl: String?,
            limit: Int?,
            cursor: String?,
            filter: String?,
            network: UniversalWalletRegistry.IrohaNetwork
        ): IrohaAccountHistoryPage = error("Unexpected Iroha account-history call")
    }

    companion object {
        val PUBLIC_SOLANA_MAINNET = listOf(UniversalWalletRegistry.SOLANA_MAINNET_RPC_URL, "https://solana-rpc.publicnode.com",
            "https://public.rpc.solanavibestation.com")
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val OTHER_MNEMONIC = "legal winner thank year wave sausage worth useful legal winner thank yellow"
        const val MAINNET_ADDRESS = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
        const val WALLET_PASSWORD = "TREZOR"
        const val MAINNET_RECIPIENT = "bc1qslk39wvggqa0vl8nd6jckaz54dw3vk45c5w60m"
        const val SOLANA_ADDRESS = "HAgk14JpMQLgt6rVgv7cBQFJWFto5Dqxi472uT3DKpqk"
        val SOLANA_RECIPIENT = SolanaKeyDerivation.deriveAccount(OTHER_MNEMONIC).address
        const val TON_ADDRESS = "UQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAJKZ"
        const val TON_RECIPIENT = "UQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAJKZ"
        const val SOLANA_BLOCKHASH = "7GjNiPun3AzEazTZoFEjZgcBMeuaXdpjHq2raZTmTrfs"
        const val SPL_TOKEN_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        const val SPL_TOKEN_SOURCE_ACCOUNT = "9xQeWvG816bUx9EPfFny7R5AySPGaWWSLS9eSg9wAYjr"
        const val SPL_TOKEN_PROGRAM_ID = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
        const val LOOKALIKE_TOKEN_PROGRAM_ID = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBMeiDFFbmqS"
        const val IROHA_ADDRESS = "test-i105-address"
        val TXID = "11".repeat(32)
        val SIGNED_TRANSACTION_BYTES = byteArrayOf(1, 2, 3, 4)
        const val SIGNED_TRANSACTION_HASH = "0d13b33099738791e497d16c64d90115d3ddab50abffff887821ffd3c6d4ccd5"
        const val WALLET_SMOKE_ROUTE_HASH =
            "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val WALLET_SMOKE_COMMIT = "0123456789abcdef0123456789abcdef01234567"
        const val EXPECTED_TXID = "7225dc14e8176719d5f9024fd22f596dcbf5f23c1804576f605686558425d012"
        const val EXPECTED_TX_HEX = "0200000000010111111111111111111111111111111111111111111111111111111111111111110100000000fdffffff0250c300000000000016001487ed12b988403af67cf36ea58b7454ab5d165ab436c2000000000000160014c0cebcd6c3d3ca8c75dc5ec62ebe55330ef910e2024830450221008dc992770d2b510992af76230c1328f13aa750a2c846d580c87f7bdbbb8d979b0220379a44c472c8c85ea32e9345db0251a03d08fb5e1d34bc868faa78c836956ff001210330d54fd0dd420a6e5f8d3624f5f3482cae350f79d5f0753bf5beef9c2d91af3c00000000"
        private val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".toCharArray()

        fun bitcoinMetaAccount(chain: Chain, passphrase: String = ""): MetaAccount {
            val bitcoin = BitcoinKeyDerivation.deriveAccount(MNEMONIC, passphrase)

            return MetaAccount(
                id = 1L,
                chainAccounts = mapOf(
                    chain.id to MetaAccount.ChainAccount(
                        metaId = 1L,
                        chain = chain,
                        publicKey = bitcoin.publicKey,
                        accountId = bitcoin.publicKey,
                        cryptoType = CryptoType.ECDSA,
                        accountName = "Bitcoin"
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

        fun solanaMetaAccount(chain: Chain, passphrase: String = ""): MetaAccount {
            val solana = SolanaKeyDerivation.deriveAccount(MNEMONIC, passphrase)

            return MetaAccount(
                id = 1L,
                chainAccounts = mapOf(
                    chain.id to MetaAccount.ChainAccount(
                        metaId = 1L,
                        chain = chain,
                        publicKey = solana.publicKey,
                        accountId = solana.publicKey,
                        cryptoType = CryptoType.ED25519,
                        accountName = "Solana"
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

        fun irohaMetaAccount(chain: Chain): MetaAccount {
            val iroha = IrohaKeyDerivation.deriveAccount(MNEMONIC)

            return MetaAccount(
                id = 1L,
                chainAccounts = mapOf(
                    chain.id to MetaAccount.ChainAccount(
                        metaId = 1L,
                        chain = chain,
                        publicKey = iroha.publicKey,
                        accountId = iroha.publicKey,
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

        fun tonMetaAccount(chain: Chain): MetaAccount {
            val ton = TonKeyDerivation.deriveAccount(MNEMONIC)

            return MetaAccount(
                id = 1L,
                chainAccounts = mapOf(
                    chain.id to MetaAccount.ChainAccount(
                        metaId = 1L,
                        chain = chain,
                        publicKey = ton.publicKey,
                        accountId = ton.publicKey,
                        cryptoType = CryptoType.ED25519,
                        accountName = "TON"
                    )
                ),
                favoriteChains = emptyMap(),
                substratePublicKey = ByteArray(32),
                substrateCryptoType = CryptoType.SR25519,
                substrateAccountId = ByteArray(32),
                ethereumAddress = null,
                ethereumPublicKey = null,
                tonPublicKey = ton.publicKey,
                isSelected = true,
                isBackedUp = true,
                googleBackupAddress = null,
                name = "Wallet",
                initialized = true
            )
        }

        fun tonActiveAccount(rawAddress: String): TonAccountData {
            return TonAccountData(
                address = rawAddress,
                balance = 1_000_000_000L,
                lastActivity = 1_700_000_000L,
                status = AccountStatus.active,
                getMethods = listOf("seqno"),
                isWallet = true
            )
        }

        fun firstSignature(transactionBase64: String): String {
            val decoded = Base64.getDecoder().decode(transactionBase64)
            return base58Encode(decoded.copyOfRange(1, 65))
        }

        fun base58Encode(bytes: ByteArray): String {
            var zeros = 0
            while (zeros < bytes.size && bytes[zeros].toInt() == 0) {
                zeros += 1
            }

            val encoded = ArrayList<Char>()
            val digits = bytes.copyOf()
            var start = zeros
            while (start < digits.size) {
                var remainder = 0
                for (i in start until digits.size) {
                    val value = (remainder shl 8) + (digits[i].toInt() and 0xff)
                    digits[i] = (value / 58).toByte()
                    remainder = value % 58
                }
                encoded.add(BASE58_ALPHABET[remainder])
                while (start < digits.size && digits[start].toInt() == 0) {
                    start += 1
                }
            }

            repeat(zeros) { encoded.add(BASE58_ALPHABET[0]) }
            return encoded.asReversed().joinToString("")
        }

        fun bitcoinChain(): Chain {
            val network = UniversalWalletRegistry.bitcoinMainnet

            return Chain(
                id = network.id,
                paraId = null,
                rank = null,
                name = network.name,
                minSupportedVersion = null,
                assets = listOf(bitcoinAsset(network.id)),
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
                isTestNet = false,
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

        fun bitcoinAsset(chainId: String): Asset {
            return Asset(
                id = "BTC",
                name = "Bitcoin",
                symbol = "BTC",
                iconUrl = "",
                chainId = chainId,
                chainName = "Bitcoin",
                chainIcon = null,
                isTestNet = false,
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

        fun solanaChain(
            network: UniversalWalletRegistry.SolanaNetwork = UniversalWalletRegistry.solanaMainnet,
            assets: List<Asset> = listOf(solanaAsset(network.id))
        ): Chain {
            return Chain(
                id = network.id,
                paraId = null,
                rank = null,
                name = network.name,
                minSupportedVersion = null,
                assets = assets,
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
                isTestNet = network == UniversalWalletRegistry.solanaDevnet,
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

        fun solanaAsset(chainId: String): Asset {
            return Asset(
                id = "SOL",
                name = "Solana",
                symbol = "SOL",
                iconUrl = "",
                chainId = chainId,
                chainName = "Solana",
                chainIcon = null,
                isTestNet = false,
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

        fun solanaTokenAsset(chainId: String): Asset {
            return Asset(
                id = "USDC",
                name = "USD Coin",
                symbol = "USDC",
                iconUrl = "",
                chainId = chainId,
                chainName = "Solana",
                chainIcon = null,
                isTestNet = false,
                priceId = null,
                precision = 6,
                staking = Asset.StakingType.UNSUPPORTED,
                purchaseProviders = null,
                supportStakingPool = false,
                isUtility = false,
                type = ChainAssetType.Normal,
                currencyId = SPL_TOKEN_MINT,
                existentialDeposit = null,
                color = null,
                isNative = false
            )
        }

        fun solanaTokenBalance(
            program: String = "spl-token",
            programId: String = SPL_TOKEN_PROGRAM_ID
        ): SolanaTokenBalance {
            return SolanaTokenBalance(
                accountAddress = SPL_TOKEN_SOURCE_ACCOUNT,
                mint = SPL_TOKEN_MINT,
                owner = SOLANA_ADDRESS,
                program = program,
                programId = programId,
                amount = "5000000",
                decimals = 6,
                uiAmountString = "5"
            )
        }

        fun tonChain(): Chain {
            return Chain(
                id = "ton-mainnet",
                paraId = null,
                rank = null,
                name = "TON",
                minSupportedVersion = null,
                assets = listOf(tonAsset("ton-mainnet")),
                nodes = emptyList(),
                explorers = emptyList(),
                externalApi = Chain.ExternalApi(
                    staking = null,
                    history = Chain.ExternalApi.Section(
                        Chain.ExternalApi.Section.Type.TON,
                        UniversalWalletRegistry.TON_INDEXER_BASE_URL
                    ),
                    crowdloans = null
                ),
                icon = "",
                addressPrefix = 0,
                isEthereumBased = false,
                isTestNet = false,
                hasCrowdloans = false,
                parentId = null,
                supportStakingPool = false,
                isEthereumChain = false,
                chainlinkProvider = false,
                supportNft = false,
                isUsesAppId = false,
                identityChain = null,
                ecosystem = Ecosystem.Ton,
                remoteAssetsSource = null
            )
        }

        fun tonAsset(chainId: String): Asset {
            return Asset(
                id = "TON",
                name = "Toncoin",
                symbol = "TON",
                iconUrl = "",
                chainId = chainId,
                chainName = "TON",
                chainIcon = null,
                isTestNet = false,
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

        fun irohaChain(
            network: UniversalWalletRegistry.IrohaNetwork = UniversalWalletRegistry.taira
        ): Chain {
            val displayName = if (network == UniversalWalletRegistry.nexus) "SORA Nexus" else "Taira Testnet"

            return Chain(
                id = network.id,
                paraId = null,
                rank = null,
                name = displayName,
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
                isTestNet = network == UniversalWalletRegistry.taira,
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

        fun walletSmokeMetadata(): LinkedHashMap<String, String> {
            return linkedMapOf(
                "evidence_role" to "wallet-smoke",
                "route_governance_action_hash" to WALLET_SMOKE_ROUTE_HASH,
                "wallet_platform" to "android",
                "wallet_commit" to WALLET_SMOKE_COMMIT
            )
        }

        fun irohaAsset(chainId: String): Asset {
            return Asset(
                id = if (chainId == UniversalWalletRegistry.nexus.id) UniversalWalletRegistry.nexus.nativeAsset.id else UniversalWalletRegistry.taira.nativeAsset.id,
                name = "XOR",
                symbol = "XOR",
                iconUrl = "",
                chainId = chainId,
                chainName = if (chainId == UniversalWalletRegistry.nexus.id) "SORA Nexus" else "Taira Testnet",
                chainIcon = null,
                isTestNet = chainId != UniversalWalletRegistry.nexus.id,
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
    }
}
