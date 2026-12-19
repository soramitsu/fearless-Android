package jp.co.soramitsu.wallet.impl.data.network.blockchain.balance

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import jp.co.soramitsu.account.api.domain.UniversalWalletFundsProbe.Funds
import jp.co.soramitsu.account.api.domain.UniversalWalletSlot
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraStats
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountAssetListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountAssetListResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSource
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSyncResult
import jp.co.soramitsu.common.data.network.ton.AccountStatus
import jp.co.soramitsu.common.data.network.ton.JettonsBalances
import jp.co.soramitsu.common.data.network.ton.TonAccountData
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.model.UniversalWalletEcosystem
import jp.co.soramitsu.common.model.UniversalWalletIndexedAssetBalance
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkUniversalWalletFundsProbeTest {

    private val chains = mockk<ChainsRepository> {
        coEvery { getChains() } returns listOf(
            BitcoinTransferServiceProviderTest.bitcoinChain(),
            BitcoinTransferServiceProviderTest.tonChain(),
            BitcoinTransferServiceProviderTest.irohaChain()
        )
    }
    private val bitcoin = mockk<BitcoinIndexerClient>()
    private val solana = mockk<SolanaBalanceSource>()
    private val ton = mockk<TonRemoteSource>()
    private val iroha = mockk<IrohaToriiClient>()
    private val probe = NetworkUniversalWalletFundsProbe(chains, bitcoin, solana, ton, iroha, timeoutMillis = 20_000, bitcoinTimeoutMillis = 20_000)

    @Test
    fun `a password switch checks wrapped funds only with consent for the exact primary wallet and chain`() = runBlocking {
        val values = mutableMapOf<String, String>()
        val preferences = mockk<Preferences>()
        every { preferences.getString(any()) } answers { values[firstArg<String>()] }
        every { preferences.replaceStringsDurably(any(), any()) } answers {
            values.putAll(firstArg<Map<String, String>>())
            true
        }
        val settings = BitcoinWrappedAccounts(preferences)
        val scoped = NetworkUniversalWalletFundsProbe(chains, bitcoin, solana, ton, iroha, wrappedAccounts = settings)
        val slot = UniversalWalletSlot.BITCOIN_MAINNET
        val chainId = UniversalWalletRegistry.bitcoinMainnet.id
        val key = slot.publicKey(MNEMONIC, "")
        val primary = slot.address(key)
        val wrapped = "37VucYSaXLCAsxYyAPfbSi9eh4iEcbShgf"
        val seen = mutableListOf<String>()
        var revoke = false
        coEvery { bitcoin.address(any(), any(), any()) } answers {
            val address = firstArg<String>()
            seen += address
            if (revoke && address == wrapped) settings.toggle(settings.read(1L, chainId, primary))
            stats(address, if (address == wrapped) 125_000 else 0)
        }
        val wasLocked = WalletSessionLock.isLocked()
        try {
            WalletSessionLock.unlock()
            settings.toggle(settings.read(1L, chainId, primary))
            assertEquals(Funds.UNKNOWN, scoped.probe(slot, MNEMONIC, "", key))
            assertEquals(Funds.UNKNOWN, scoped.readScoped(1L, "bitcoin-testnet", slot, MNEMONIC, "", key).funds)
            assertEquals(Funds.UNKNOWN, scoped.readScoped(1L, chainId, slot, MNEMONIC, PASSWORD, key).funds)
            assertEquals(emptyList<String>(), seen)
            assertEquals(Funds.EMPTY, scoped.readScoped(2L, chainId, slot, MNEMONIC, "", key).funds)
            val protectedKey = slot.publicKey(MNEMONIC, PASSWORD)
            assertEquals(Funds.EMPTY, scoped.readScoped(1L, chainId, slot, MNEMONIC, PASSWORD, protectedKey).funds)
            assertEquals(0, seen.count { it.startsWith("3") })
            val funded = scoped.readScoped(1L, chainId, slot, MNEMONIC, "", key)
            assertEquals(Funds.FUNDED, funded.funds)
            assertEquals("0.00125 BTC", funded.balance)
            seen.clear()
            revoke = true
            assertEquals(Funds.UNKNOWN, scoped.readScoped(1L, chainId, slot, MNEMONIC, "", key).funds)
            assertEquals(listOf(wrapped), seen.filter { it.startsWith("3") })
            seen.clear()
            WalletSessionLock.lock()
            assertEquals(Funds.UNKNOWN, scoped.readScoped(1L, chainId, slot, MNEMONIC, "", key).funds)
            assertEquals(emptyList<String>(), seen)
        } finally {
            if (wasLocked) WalletSessionLock.lock() else WalletSessionLock.unlock()
        }
    }

    @Test
    fun `bitcoin is empty only when every discovered address holds nothing`() = runBlocking {
        val funded = UniversalWalletSlot.BITCOIN_MAINNET.address(UniversalWalletSlot.BITCOIN_MAINNET.publicKey(MNEMONIC, ""))
        coEvery { bitcoin.address(any(), any(), any()) } answers { stats(firstArg(), 0) }
        assertEquals(Funds.EMPTY, bitcoinProbe())

        coEvery { bitcoin.address(any(), any(), any()) } answers { stats(firstArg(), if (firstArg<String>() == funded) 5_000 else 0) }
        assertEquals(Funds.FUNDED, bitcoinProbe())

        coEvery { bitcoin.address(any(), any(), any()) } throws IllegalStateException("offline")
        assertEquals(Funds.UNKNOWN, bitcoinProbe())

        // A probe that does not answer in time keeps the old account.
        coEvery { bitcoin.address(any(), any(), any()) } coAnswers {
            delay(60_000)
            stats(firstArg(), 0)
        }
        val impatient = NetworkUniversalWalletFundsProbe(chains, bitcoin, solana, ton, iroha, timeoutMillis = 100, bitcoinTimeoutMillis = 100)
        assertEquals(
            Funds.UNKNOWN,
            impatient.probe(UniversalWalletSlot.BITCOIN_MAINNET, MNEMONIC, "", UniversalWalletSlot.BITCOIN_MAINNET.publicKey(MNEMONIC, ""))
        )
    }

    @Test
    fun `solana counts coin and every listed token and needs the token list to call it empty`() = runBlocking {
        val key = UniversalWalletSlot.SOLANA.publicKey(MNEMONIC, "")
        coEvery { solana.balances(any(), any(), any(), any(), any()) } returns solanaResult("0", emptyList(), tokensAvailable = true)
        assertEquals(Funds.EMPTY, probe.probe(UniversalWalletSlot.SOLANA, MNEMONIC, "", key))

        coEvery { solana.balances(any(), any(), any(), any(), any()) } returns solanaResult("1", emptyList(), tokensAvailable = true)
        assertEquals(Funds.FUNDED, probe.probe(UniversalWalletSlot.SOLANA, MNEMONIC, "", key))

        coEvery { solana.balances(any(), any(), any(), any(), any()) } returns solanaResult("0", listOf("250"), tokensAvailable = true)
        assertEquals(Funds.FUNDED, probe.probe(UniversalWalletSlot.SOLANA, MNEMONIC, "", key))

        coEvery { solana.balances(any(), any(), any(), any(), any()) } returns solanaResult("0", emptyList(), tokensAvailable = false)
        assertEquals(Funds.UNKNOWN, probe.probe(UniversalWalletSlot.SOLANA, MNEMONIC, "", key))
    }

    @Test
    fun `ton reads the coin and jettons live and a partial jetton list is unknown`() = runBlocking {
        val key = UniversalWalletSlot.TON.publicKey(MNEMONIC, "")
        coEvery { ton.loadAccountData(any(), any()) } returns tonAccount(0)
        coEvery { ton.loadJettonBalances(any(), any()) } returns JettonsBalances(emptyList())
        assertEquals(Funds.EMPTY, probe.probe(UniversalWalletSlot.TON, MNEMONIC, "", key))

        coEvery { ton.loadJettonBalances(any(), any()) } returns JettonsBalances(emptyList(), partial = true)
        assertEquals(Funds.UNKNOWN, probe.probe(UniversalWalletSlot.TON, MNEMONIC, "", key))

        coEvery { ton.loadAccountData(any(), any()) } returns tonAccount(7)
        assertEquals(Funds.FUNDED, probe.probe(UniversalWalletSlot.TON, MNEMONIC, "", key))
    }

    @Test
    fun `Minamoto checks the production address on its own ledger and refuses mismatched account replies`() = runBlocking {
        val network = UniversalWalletRegistry.nexus
        val slot = UniversalWalletSlot.MINAMOTO
        val key = slot.publicKey(MNEMONIC, "")
        val address = slot.address(key)
        coEvery { iroha.accountAssets(address, network.toriiBaseUrl, any(), null, network) } returns
            IrohaAccountAssetListResponse(listOf(asset("1").copy(accountId = address))) andThen
            IrohaAccountAssetListResponse(listOf(asset("0").copy(accountId = UniversalWalletSlot.TAIRA.address(key))))
        assertEquals(Funds.FUNDED, probe.probe(slot, MNEMONIC, "", key))
        assertEquals(Funds.UNKNOWN, probe.probe(slot, MNEMONIC, "", key))
    }

    @Test
    fun `taira is empty only when every asset quantity is zero`() = runBlocking {
        val key = UniversalWalletSlot.TAIRA.publicKey(MNEMONIC, "")
        coEvery { iroha.accountAssets(any(), any(), any(), any(), any()) } returns IrohaAccountAssetListResponse(listOf(asset("0")))
        assertEquals(Funds.EMPTY, probe.probe(UniversalWalletSlot.TAIRA, MNEMONIC, "", key))

        coEvery { iroha.accountAssets(any(), any(), any(), any(), any()) } returns IrohaAccountAssetListResponse(listOf(asset("0"), asset("1.5")))
        assertEquals(Funds.FUNDED, probe.probe(UniversalWalletSlot.TAIRA, MNEMONIC, "", key))

        coEvery { iroha.accountAssets(any(), any(), any(), any(), any()) } throws IllegalStateException("404")
        assertEquals(Funds.UNKNOWN, probe.probe(UniversalWalletSlot.TAIRA, MNEMONIC, "", key))
    }

    @Test
    fun `a read reports the native balance and discovers a password account with its passphrase`() = runBlocking {
        // Only the password account's first receive address holds coins.
        val protected = UniversalWalletSlot.BITCOIN_MAINNET.publicKey(MNEMONIC, PASSWORD)
        val funded = UniversalWalletSlot.BITCOIN_MAINNET.address(protected)
        coEvery { bitcoin.address(any(), any(), any()) } answers { stats(firstArg(), if (firstArg<String>() == funded) 125_000 else 0) }
        val bitcoinReading = probe.read(UniversalWalletSlot.BITCOIN_MAINNET, MNEMONIC, PASSWORD, protected)
        assertEquals(Funds.FUNDED, bitcoinReading.funds)
        assertEquals("0.00125 BTC", bitcoinReading.balance)
        assertEquals(Funds.EMPTY, bitcoinProbe())

        val solanaKey = UniversalWalletSlot.SOLANA.publicKey(MNEMONIC, "")
        coEvery { solana.balances(any(), any(), any(), any(), any()) } returns solanaResult("1500000000", emptyList(), tokensAvailable = true)
        assertEquals("1.5 SOL", probe.read(UniversalWalletSlot.SOLANA, MNEMONIC, "", solanaKey).balance)
        // Tokens only: funded, but no native amount to show.
        coEvery { solana.balances(any(), any(), any(), any(), any()) } returns solanaResult("0", listOf("250"), tokensAvailable = true)
        val tokens = probe.read(UniversalWalletSlot.SOLANA, MNEMONIC, "", solanaKey)
        assertEquals(Funds.FUNDED, tokens.funds)
        assertEquals(null, tokens.balance)

        coEvery { ton.loadAccountData(any(), any()) } returns tonAccount(2_500_000_000)
        assertEquals("2.5 TON", probe.read(UniversalWalletSlot.TON, MNEMONIC, "", UniversalWalletSlot.TON.publicKey(MNEMONIC, "")).balance)
    }

    private suspend fun bitcoinProbe() = probe.probe(
        UniversalWalletSlot.BITCOIN_MAINNET, MNEMONIC, "", UniversalWalletSlot.BITCOIN_MAINNET.publicKey(MNEMONIC, "")
    )

    private fun stats(address: String, funded: Long) = BitcoinEsploraAddress(
        address = address,
        chainStats = BitcoinEsploraStats(if (funded > 0) 1 else 0, funded, 0, 0, if (funded > 0) 1 else 0),
        mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
    )

    private fun solanaResult(lamports: String, tokens: List<String>, tokensAvailable: Boolean): SolanaBalanceSyncResult {
        val network = UniversalWalletRegistry.solanaMainnet
        fun balance(assetId: String, amount: String, native: Boolean) = UniversalWalletIndexedAssetBalance(
            accountId = network.id, ecosystem = UniversalWalletEcosystem.Solana, chainId = network.chainId,
            assetId = assetId, amount = amount, decimals = 9, isNative = native, symbol = "SOL", name = "Solana",
            uiAmountString = amount, syncedAtMillis = 1
        )
        val native = balance(network.nativeAsset.id, lamports, true)
        val tokenBalances = tokens.mapIndexed { index, amount -> balance("mint$index", amount, false) }
        return SolanaBalanceSyncResult("wallet", network.id, network.chainId, 1, native, tokenBalances, listOf(native) + tokenBalances,
            tokensAvailable = tokensAvailable)
    }

    private fun tonAccount(balance: Long) = TonAccountData(
        address = "account", balance = balance, lastActivity = 0, status = AccountStatus.uninit, getMethods = emptyList(), isWallet = true
    )

    private fun asset(quantity: String) = IrohaAccountAssetListItem(asset = "xor#sora", quantity = quantity)

    private companion object {
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val PASSWORD = "TREZOR"
    }
}
