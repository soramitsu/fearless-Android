package jp.co.soramitsu.common.wallet

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraOutspend
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraStats
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransaction
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTxStatus
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraUtxo
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerApi
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinTransactionLook
import jp.co.soramitsu.common.data.network.bitcoin.RetrofitBitcoinIndexerClient
import kotlinx.coroutines.runBlocking
import okhttp3.RequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class BitcoinIndexerClientTest {
    @Test
    fun `status is exact txid and custom endpoint and invalid confirmed proof is rejected`() = runBlocking {
        val api = FakeBitcoinIndexerApi()
        val client = RetrofitBitcoinIndexerClient(api)
        assertEquals(true, client.lookUpTransaction(TXID, baseUrl = "http://localhost:18300").status?.confirmed)
        assertEquals("http://localhost:18300/tx/$TXID", api.lastUrl)
        assertEquals(false, client.outspend(TXID, 1, baseUrl = "http://localhost:18300").spent)
        assertEquals("http://localhost:18300/tx/$TXID/outspend/1", api.lastUrl)
        // A block that is not named proves nothing, and neither does what a service says about another transaction.
        for (malformed in listOf(BitcoinEsploraTransaction(TXID, BitcoinEsploraTxStatus(true)),
            BitcoinEsploraTransaction("22".repeat(32), BitcoinEsploraTxStatus(false)))) {
            val service = object : BitcoinIndexerApi by api { override suspend fun getTransaction(url: String) = malformed }
            assertEquals(BitcoinTransactionLook(null, absent = 0, unanswered = 2), RetrofitBitcoinIndexerClient(service).lookUpTransaction(TXID))
        }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { client.lookUpTransaction("../other") } }
        Unit
    }

    @Test
    fun `every service is asked for a transaction until one has it and only the answer that names it as not found is an absence`() = runBlocking {
        val asked = mutableListOf<String>()
        suspend fun look(vararg replies: () -> BitcoinEsploraTransaction): BitcoinTransactionLook {
            asked.clear()
            val remaining = replies.iterator()
            val service = object : BitcoinIndexerApi by FakeBitcoinIndexerApi() {
                override suspend fun getTransaction(url: String) = remaining.next()().also { asked += url }
            }
            return RetrofitBitcoinIndexerClient(service).lookUpTransaction(TXID)
        }
        fun http(code: Int, text: String): () -> BitcoinEsploraTransaction = { throw HttpException(Response.error<String>(code, text.toResponseBody(null))) }
        val absent = http(404, "Transaction not found")
        val listed = { BitcoinEsploraTransaction(TXID, BitcoinEsploraTxStatus(false)) }

        assertEquals(BitcoinTransactionLook(null, absent = 2), look(absent, absent))
        assertEquals(BitcoinTransactionLook(BitcoinEsploraTxStatus(false), absent = 1), look(absent, listed))
        assertEquals(BitcoinTransactionLook(BitcoinEsploraTxStatus(false)), look(listed))
        assertEquals(listOf("https://blockstream.info/api/tx/$TXID"), asked)
        for (silence in listOf(http(404, ""), http(404, "<html>Not Found</html>"), http(400, "Transaction not found"), http(500, "Transaction not found"),
            http(429, ""), { throw java.net.SocketTimeoutException("timeout") }, { throw IllegalStateException("unreadable") })) {
            assertEquals(BitcoinTransactionLook(null, absent = 1, unanswered = 1), look(absent, silence))
            assertEquals(BitcoinTransactionLook(null, absent = 1, unanswered = 1), look(silence, absent))
            assertEquals(BitcoinTransactionLook(BitcoinEsploraTxStatus(false), unanswered = 1), look(silence, listed))
        }
        val left = { throw kotlinx.coroutines.CancellationException("left") }
        assertTrue(runCatching { look(left) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun `default providers fail over once then stay on the healthy endpoint`() = runBlocking {
        val calls = mutableListOf<String>()
        val api = object : BitcoinIndexerApi by FakeBitcoinIndexerApi() {
            override suspend fun getFeeEstimates(url: String): Map<String, Double> {
                calls += url
                if (url.contains("blockstream")) throw java.io.IOException("unavailable")
                return mapOf("1" to 2.0)
            }
        }
        val client = RetrofitBitcoinIndexerClient(api)
        assertEquals(2.0, client.feeEstimates()["1"])
        client.feeEstimates()
        assertEquals(listOf("https://blockstream.info/api/fee-estimates", "https://mempool.space/api/fee-estimates",
            "https://mempool.space/api/fee-estimates"), calls)
    }

    @Test
    fun `a service that refuses a read or answers nonsense leaves it to the next one`() = runBlocking {
        fun http(code: Int): Exception = HttpException(Response.error<String>(code, "refused".toResponseBody(null)))
        val address = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        for (failure in listOf(http(400), http(403), http(404), http(429), http(503), com.google.gson.JsonSyntaxException("<html>"))) {
            val calls = mutableListOf<String>()
            val api = object : BitcoinIndexerApi by FakeBitcoinIndexerApi() {
                override suspend fun getUtxos(url: String): List<BitcoinEsploraUtxo> {
                    calls += url
                    if ("blockstream" in url) throw failure
                    return emptyList()
                }
            }

            assertEquals(emptyList<BitcoinEsploraUtxo>(), RetrofitBitcoinIndexerClient(api).utxos(address))

            assertEquals(listOf("https://blockstream.info/api/address/$address/utxo", "https://mempool.space/api/address/$address/utxo"), calls)
        }
        // With both refusing, the refusal is reported and never an empty answer.
        val refusing = object : BitcoinIndexerApi by FakeBitcoinIndexerApi() {
            override suspend fun getUtxos(url: String): List<BitcoinEsploraUtxo> = throw http(403)
        }
        val refused = assertThrows(HttpException::class.java) { runBlocking { RetrofitBitcoinIndexerClient(refusing).utxos(address) } }
        assertEquals(403, refused.code())
    }

    @Test
    fun `ambiguous broadcast fallback preserves bytes and private validator never reaches a public endpoint`() = runBlocking {
        val payloads = mutableListOf<String>()
        val calls = mutableListOf<String>()
        val api = object : BitcoinIndexerApi by FakeBitcoinIndexerApi() {
            override suspend fun broadcastTransaction(url: String, body: RequestBody): String {
                calls += url
                val buffer = Buffer()
                body.writeTo(buffer)
                payloads += buffer.readUtf8()
                if (calls.size == 1) throw java.io.IOException("response lost")
                return TXID
            }
        }
        assertEquals(TXID, RetrofitBitcoinIndexerClient(api).broadcastTransaction("00aa"))
        assertEquals(listOf("00aa", "00aa"), payloads)
        calls.clear()
        val localApi = object : BitcoinIndexerApi by FakeBitcoinIndexerApi() {
            override suspend fun getFeeEstimates(url: String): Map<String, Double> {
                calls += url
                throw java.io.IOException("local stopped")
            }
        }
        try { RetrofitBitcoinIndexerClient(localApi).feeEstimates(baseUrl = "http://127.0.0.1:4321") }
        catch (_: java.io.IOException) { }
        assertEquals(listOf("http://127.0.0.1:4321/fee-estimates"), calls)
    }

    @Test
    fun `explicit emulator custom and wrong network endpoints never fall back to public chains`() = runBlocking {
        for (endpoint in listOf("https://10.0.2.2:4321", "https://[::1]:4321", "https://regtest.example/api",
            "https://192.168.0.9:4321", "https://blockstream.info/api")) {
            val calls = mutableListOf<String>()
            val api = object : BitcoinIndexerApi by FakeBitcoinIndexerApi() {
                override suspend fun getFeeEstimates(url: String): Map<String, Double> {
                    calls += url
                    throw java.io.IOException("isolated provider stopped")
                }
            }
            assertThrows(java.io.IOException::class.java) {
                runBlocking { RetrofitBitcoinIndexerClient(api).feeEstimates(BitcoinIndexerRoutes.Network.Testnet, endpoint) }
            }
            assertEquals(listOf("$endpoint/fee-estimates"), calls)
        }
    }

    @Test
    fun `delegates esplora read endpoints through validated routes`() = runBlocking {
        val api = FakeBitcoinIndexerApi()
        val client = RetrofitBitcoinIndexerClient(api)

        client.address(MAINNET_ADDRESS)
        assertEquals("https://blockstream.info/api/address/$MAINNET_ADDRESS", api.lastUrl)

        client.utxos(TESTNET_ADDRESS, BitcoinIndexerRoutes.Network.Testnet)
        assertEquals("https://blockstream.info/testnet/api/address/$TESTNET_ADDRESS/utxo", api.lastUrl)

        client.transactions(MAINNET_ADDRESS, lastSeenTxid = TXID.uppercase())
        assertEquals("https://blockstream.info/api/address/$MAINNET_ADDRESS/txs/chain/$TXID", api.lastUrl)

        client.transactions(MAINNET_ADDRESS, mempool = true)
        assertEquals("https://blockstream.info/api/address/$MAINNET_ADDRESS/txs/mempool", api.lastUrl)

        client.confirmedTransactions(MAINNET_ADDRESS)
        assertEquals("https://blockstream.info/api/address/$MAINNET_ADDRESS/txs/chain", api.lastUrl)
    }

    @Test
    fun `delegates broadcast with normalized text transaction body`() {
        runBlocking {
            val api = FakeBitcoinIndexerApi()
            val client = RetrofitBitcoinIndexerClient(api)

            client.broadcastTransaction("  00AA  ", BitcoinIndexerRoutes.Network.Testnet)

            assertEquals("https://blockstream.info/testnet/api/tx", api.lastUrl)
            assertEquals("text/plain", api.lastRequestBody?.contentType().toString())
            assertEquals("00aa", api.lastRequestBody?.readUtf8())

            assertThrows(BitcoinIndexerRoutes.BitcoinIndexerRouteException::class.java) {
                runBlocking {
                    client.broadcastTransaction("00gg")
                }
            }
        }
    }

    private class FakeBitcoinIndexerApi : BitcoinIndexerApi {
        var lastUrl: String? = null
            private set
        var lastRequestBody: RequestBody? = null
            private set

        override suspend fun getTransaction(url: String): BitcoinEsploraTransaction {
            lastUrl = url
            return BitcoinEsploraTransaction(TXID, BitcoinEsploraTxStatus(true, TXID, 1, 1234))
        }

        override suspend fun getOutspend(url: String): BitcoinEsploraOutspend {
            lastUrl = url
            return BitcoinEsploraOutspend(false)
        }

        override suspend fun getAddress(url: String): BitcoinEsploraAddress {
            lastUrl = url
            return BitcoinEsploraAddress(
                address = MAINNET_ADDRESS,
                chainStats = BitcoinEsploraStats(0, 0, 0, 0, 0),
                mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
            )
        }

        override suspend fun getUtxos(url: String): List<BitcoinEsploraUtxo> {
            lastUrl = url
            return listOf(
                BitcoinEsploraUtxo(
                    txid = TXID,
                    vout = 0,
                    value = 1,
                    status = BitcoinEsploraTxStatus(confirmed = true)
                )
            )
        }

        override suspend fun getTransactions(url: String): List<BitcoinEsploraTransaction> {
            lastUrl = url
            return listOf(
                BitcoinEsploraTransaction(
                    txid = TXID,
                    status = BitcoinEsploraTxStatus(confirmed = true)
                )
            )
        }

        override suspend fun getFeeEstimates(url: String): Map<String, Double> {
            lastUrl = url
            return mapOf("1" to 1.0)
        }

        override suspend fun broadcastTransaction(
            url: String,
            body: RequestBody
        ): String {
            lastUrl = url
            lastRequestBody = body
            return TXID
        }
    }

    private fun RequestBody.readUtf8(): String {
        val buffer = Buffer()
        writeTo(buffer)
        return buffer.readUtf8()
    }

    private companion object {
        const val MAINNET_ADDRESS = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
        const val TESTNET_ADDRESS = "tb1q6rz28mcfaxtmd6v789l9rrlrusdprr9pqcpvkl"
        val TXID = "11".repeat(32)
    }
}
