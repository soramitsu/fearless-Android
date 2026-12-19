package jp.co.soramitsu.common.wallet

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraStats
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTxStatus
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraUtxo
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinPaymentOutput
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinReceiveDiscovery
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendPlanner
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendPlannerException
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendRequest
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendService
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendServiceException
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSpendableAccountScanner
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSpendableUtxo
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinTransactionBuilder
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinTransactionException
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinUtxoSelector
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinUtxoSource
import jp.co.soramitsu.common.utils.BitcoinKeyDerivation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import java.security.MessageDigest

class BitcoinWrappedRecoveryTest {
    @Test
    fun `derives the BIP49 test vector only for the correct network and canonical recovery paths`() {
        assertEquals(WRAPPED_PATH, BitcoinKeyDerivation.getReceivePath(KEY_NETWORK, wrapped = true))
        assertEquals(WRAPPED, derive(WRAPPED_PATH))
        assertEquals("37VucYSaXLCAsxYyAPfbSi9eh4iEcbShgf", BitcoinKeyDerivation.deriveKey(
            WORDS, derivationPath = "m/49'/0'/0'/0/0", includeWrapped = true
        ).address)
        assertThrows(IllegalArgumentException::class.java) {
            BitcoinKeyDerivation.deriveKey(WORDS, derivationPath = WRAPPED_PATH, network = KEY_NETWORK)
        }
        for (path in listOf("m/49'/0'/0'/0/0", "m/49'/1'/1'/0/0", "m/49'/1'/0'/2/0", "m/49'/1'/0'/0/00", "m/49'/1'/0'/0/2147483648")) {
            assertThrows(IllegalArgumentException::class.java) { derive(path) }
        }
    }

    @Test
    fun `indexer preserves checked Base58 case for all recovery routes but change stays native`() {
        val url = "https://blockstream.info/testnet/api/address/$WRAPPED"
        assertEquals(url, BitcoinIndexerRoutes.addressUrl(WRAPPED, NETWORK))
        assertEquals("$url/utxo", BitcoinIndexerRoutes.utxosUrl(WRAPPED, NETWORK))
        assertEquals("$url/txs", BitcoinIndexerRoutes.transactionsUrl(WRAPPED, NETWORK))
        for (bad in listOf(WRAPPED.lowercase(), WRAPPED.dropLast(1) + "3", "37VucYSaXLCAsxYyAPfbSi9eh4iEcbShgf")) {
            assertThrows(BitcoinIndexerRoutes.BitcoinIndexerRouteException::class.java) {
                BitcoinIndexerRoutes.normalizeSourceAddress(bad, NETWORK)
            }
        }
        assertThrows(BitcoinIndexerRoutes.BitcoinIndexerRouteException::class.java) {
            BitcoinIndexerRoutes.normalizeAddress(WRAPPED, NETWORK)
        }
    }

    @Test
    fun `receive and change have independent gaps and disabling recovery stops all P2SH queries`() = runBlocking {
        val wrappedChange = derive("m/49'/1'/0'/1/0")
        val laterChange = derive("m/49'/1'/0'/1/2")
        val client = Client(listOf(WRAPPED, wrappedChange, laterChange))
        val scanner = BitcoinSpendableAccountScanner(client)
        val account = scanner.scan(WORDS, NATIVE, KEY_NETWORK, gapLimit = 2, includeWrapped = true)
        assertEquals(30_000L, account.totalSats)
        assertEquals(30_000L, account.spendableSats)
        assertEquals(listOf(WRAPPED, wrappedChange, laterChange), account.sources.map { it.address })
        assertEquals(listOf(WRAPPED, wrappedChange, laterChange), account.discovery.usedAddresses.map { it.address })
        assertEquals(1, account.discovery.wrappedReceive?.nextReceiveIndex)
        assertEquals(3, account.discovery.wrappedChange?.nextReceiveIndex)
        assertEquals("m/84'/1'/0'/1/0", account.nextChangePath)
        assertEquals(derive(account.nextChangePath), account.nextChangeAddress)
        assertEquals(NATIVE, account.discovery.receive.nextReceiveAddress)
        client.queries.clear()
        val nativeOnly = scanner.scan(WORDS, NATIVE, KEY_NETWORK, gapLimit = 2)
        assertEquals(0L, nativeOnly.totalSats)
        assertNull(nativeOnly.discovery.wrappedReceive)
        assertNull(nativeOnly.discovery.wrappedChange)
        assertEquals(4, client.queries.size)
        assertTrue(client.queries.all { it.startsWith("tb1q") })
    }

    @Test
    fun `revocation during native discovery stops the transition to wrapped requests`() {
        val client = Client(emptyList())
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                BitcoinReceiveDiscovery(client).discoverAccount(WORDS, network = KEY_NETWORK, gapLimit = 1, includeWrapped = true) {
                    check(client.queries.size < 2)
                }
            }
        }
        assertEquals(2, client.queries.size)
        assertTrue(client.queries.none { it.startsWith("2") })
    }

    @Test
    fun `revocation after the first indexer response stops both quoting and input revalidation`() = runBlocking {
        val client = Client(listOf(NATIVE, WRAPPED))
        val planner = BitcoinSendPlanner(client)
        val plan = planner.plan(15_000, SOURCES, NATIVE, NATIVE, 2.0, network = NETWORK, includeWrapped = true)
        client.queries.clear()
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                planner.plan(15_000, SOURCES, NATIVE, NATIVE, 2.0, network = NETWORK, includeWrapped = true) {
                    check(client.queries.isEmpty())
                }
            }
        }
        assertEquals(listOf(NATIVE), client.queries)
        client.queries.clear()
        val request = BitcoinSendRequest(
            WORDS, 15_000, SOURCES, NATIVE, changeAddress = NATIVE, network = NETWORK, includeWrapped = true
        )
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                BitcoinSendService(client).prepareConfirmedPlan(request, plan) { check(client.queries.isEmpty()) }
            }
        }
        assertEquals(listOf(NATIVE), client.queries)
    }

    @Test
    fun `mixed signed bytes and vsize match independent bitcoinjs-lib BIP143 signatures`() = runBlocking {
        val client = Client(listOf(NATIVE, WRAPPED))
        val plan = BitcoinSendPlanner(client).plan(
            15_000, SOURCES, NATIVE, NATIVE, 2.0, network = NETWORK, includeWrapped = true
        )
        assertEquals(464L, plan.feeSats)
        assertEquals(4_536L, plan.changeSats)
        assertEquals(NATIVE, plan.changeAddress)
        assertEquals(WRAPPED_SCRIPT, plan.selectedUtxos.last().scriptPubKey)
        val request = BitcoinSendRequest(WORDS, 15_000, SOURCES, NATIVE, changeAddress = NATIVE, network = NETWORK)
        client.queries.clear()
        val service = BitcoinSendService(client)
        assertThrows(BitcoinSendServiceException::class.java) {
            runBlocking { service.prepareConfirmedPlan(request, plan) }
        }
        assertTrue(client.queries.isEmpty())
        val signed = service.prepareConfirmedPlan(request.copy(includeWrapped = true), plan).transaction
        assertEquals("47a08c78a5278f8ad22e5c04e675f24ca9348b5526b86c823d62d4ce389344e7", signed.txid)
        assertEquals(232, signed.vsize)
        val bytes = signed.txHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals("5c44c2ac883df684f820cf34375e3549f8cb7bc149aa6439afc104e8fd7e9d7e", hash)
        assertEquals(signed.txHex, build(plan.selectedUtxos).txHex)
    }

    @Test
    fun `wrapped funds pay the extra 23 vbytes per selected input including send max`() = runBlocking {
        val planner = BitcoinSendPlanner(Client(listOf(NATIVE, WRAPPED)))
        val all = planner.plan(1, SOURCES, NATIVE, feeRateSatPerVbyte = 2.0, network = NETWORK, sendMax = true, includeWrapped = true)
        assertEquals(402L, all.feeSats)
        assertEquals(19_598L, all.amountSats)
        val single = planner.plan(1, SOURCES.takeLast(1), NATIVE, feeRateSatPerVbyte = 2.0, network = NETWORK,
            sendMax = true, includeWrapped = true)
        assertEquals(266L, single.feeSats)
        assertEquals(9_734L, single.amountSats)
        val nativeOnly = planner.plan(2_500, SOURCES, NATIVE, NATIVE, 2.0, network = NETWORK, includeWrapped = true)
        assertEquals(282L, nativeOnly.feeSats)
        assertEquals(1, nativeOnly.selectedUtxos.size)
        assertEquals(255, BitcoinUtxoSelector().estimateP2wpkhTransactionVSize(2, 2, 2))
    }

    @Test
    fun `planner rejects unapproved or mismatched sources and wrapped change before querying the indexer`() {
        val client = Client(listOf(NATIVE, WRAPPED))
        val planner = BitcoinSendPlanner(client)
        for (bad in listOf(BitcoinUtxoSource(WRAPPED), BitcoinUtxoSource(NATIVE, WRAPPED_PATH),
            BitcoinUtxoSource(WRAPPED, NATIVE_PATH), BitcoinUtxoSource(WRAPPED, "m/49'/0'/0'/0/0"))) {
            assertThrows(BitcoinSendPlannerException::class.java) {
                runBlocking { planner.plan(1000, listOf(bad), NATIVE, NATIVE, network = NETWORK, includeWrapped = true) }
            }
        }
        assertThrows(BitcoinSendPlannerException::class.java) {
            runBlocking { planner.plan(1000, SOURCES, NATIVE, NATIVE, network = NETWORK) }
        }
        assertThrows(BitcoinSendPlannerException::class.java) {
            runBlocking { planner.plan(1000, SOURCES, NATIVE, WRAPPED, network = NETWORK, includeWrapped = true) }
        }
        assertTrue(client.queries.isEmpty())
    }

    @Test
    fun `signing rejects disabled recovery and wrong script address or derivation path`() {
        val native = BitcoinSpendableUtxo(NATIVE, NATIVE_PATH, txid = TXID, valueSats = 10_000, vout = 0)
        val wrapped = BitcoinSpendableUtxo(WRAPPED, WRAPPED_PATH, WRAPPED_SCRIPT, TXID, 10_000, 1)
        assertThrows(BitcoinTransactionException::class.java) { build(listOf(native, wrapped), includeWrapped = false) }
        for (bad in listOf(wrapped.copy(address = null), wrapped.copy(address = WRAPPED.lowercase()),
            wrapped.copy(scriptPubKey = "0014" + "00".repeat(20)), wrapped.copy(derivationPath = NATIVE_PATH),
            wrapped.copy(derivationPath = "m/49'/1'/0'/1/0"), wrapped.copy(derivationPath = "m/49'/1'/0'/2/0"))) {
            assertThrows(BitcoinTransactionException::class.java) { build(listOf(native, bad)) }
        }
    }

    private fun build(inputs: List<BitcoinSpendableUtxo>, includeWrapped: Boolean = true) =
        BitcoinTransactionBuilder.buildP2wpkhTransaction(
            WORDS, inputs = inputs, outputs = listOf(BitcoinPaymentOutput(NATIVE, 15_000)),
            changeAddress = NATIVE, feeRateSatPerVbyte = 2.0, network = KEY_NETWORK, includeWrapped = includeWrapped
        )

    private fun derive(path: String) = BitcoinKeyDerivation.deriveKey(
        WORDS, derivationPath = path, network = KEY_NETWORK, includeWrapped = true
    ).address

    private class Client(private val funded: List<String>) : BitcoinIndexerClient by mock(BitcoinIndexerClient::class.java) {
        val queries = mutableListOf<String>()

        override suspend fun address(address: String, network: BitcoinIndexerRoutes.Network, baseUrl: String?): BitcoinEsploraAddress {
            queries += address
            val stats = if (address in funded) BitcoinEsploraStats(1, 10_000, 0, 0, 1) else EMPTY
            return BitcoinEsploraAddress(address, stats, EMPTY)
        }

        override suspend fun utxos(address: String, network: BitcoinIndexerRoutes.Network, baseUrl: String?): List<BitcoinEsploraUtxo> {
            queries += address
            val index = funded.indexOf(address)
            return if (index < 0) emptyList() else listOf(BitcoinEsploraUtxo(TXID, index.toLong(), 10_000, BitcoinEsploraTxStatus(true)))
        }

        override suspend fun feeEstimates(network: BitcoinIndexerRoutes.Network, baseUrl: String?): Map<String, Double> {
            error("Unexpected fee request")
        }
    }

    private companion object {
        // Public test mnemonic and first testnet address from BIP49, with synthetic previous outpoints.
        val WORDS = "abandon ".repeat(11) + "about"
        val TXID = "11".repeat(32)
        val EMPTY = BitcoinEsploraStats(0, 0, 0, 0, 0)
        val NETWORK = BitcoinIndexerRoutes.Network.Testnet
        val KEY_NETWORK = BitcoinKeyDerivation.Network.Testnet
        const val WRAPPED_PATH = "m/49'/1'/0'/0/0"
        const val NATIVE_PATH = "m/84'/1'/0'/0/0"
        const val WRAPPED = "2Mww8dCYPUpKHofjgcXcBCEGmniw9CoaiD2"
        const val WRAPPED_SCRIPT = "a914336caa13e08b96080a32b5d818d59b4ab3b3674287"
        const val NATIVE = "tb1q6rz28mcfaxtmd6v789l9rrlrusdprr9pqcpvkl"
        val SOURCES = listOf(BitcoinUtxoSource(NATIVE, NATIVE_PATH), BitcoinUtxoSource(WRAPPED, WRAPPED_PATH))
    }
}
