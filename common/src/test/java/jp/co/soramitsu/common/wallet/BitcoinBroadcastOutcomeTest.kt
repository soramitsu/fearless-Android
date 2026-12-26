package jp.co.soramitsu.common.wallet

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import jp.co.soramitsu.common.data.network.WalletProviderPool
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinBroadcastFailure
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinBroadcastFailure.Outcome
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinCoin
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraOutspend
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransaction
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTxStatus
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraUtxo
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerApi
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes.Network
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinPaymentState
import jp.co.soramitsu.common.data.network.bitcoin.RetrofitBitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.paymentState
import jp.co.soramitsu.common.data.network.bitcoin.signedInputs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import okhttp3.RequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/** What the services' answers prove about a payment decides whether its record may be released. */
class BitcoinBroadcastOutcomeTest {
    private val asked = mutableListOf<String>()

    private suspend fun offer(vararg answers: () -> String, pool: WalletProviderPool = WalletProviderPool { 0L }): Result<String> {
        asked.clear()
        val remaining = answers.iterator()
        val api = object : BitcoinIndexerApi by Unused {
            override suspend fun broadcastTransaction(url: String, body: RequestBody): String { asked += url; return remaining.next()() }
        }
        return runCatching { RetrofitBitcoinIndexerClient(api, pool).broadcastTransaction(SEGWIT) }
    }

    private suspend fun outcome(vararg answers: () -> String) = (offer(*answers).exceptionOrNull() as BitcoinBroadcastFailure).outcome

    @Test
    fun `a payment is not sent only when no service can have received it`() = runTest {
        for (failure in listOf<() -> String>({ throw UnknownHostException("dns") }, { throw ConnectException("refused") },
            { throw NoRouteToHostException("route") }, { throw SSLHandshakeException("certificate") }, { throw http(429) })) {
            assertEquals(Outcome.NOT_SENT, outcome(failure, failure))
            assertEquals(BOTH, asked)
        }
        // A connection that dropped was tried again and did not connect: the first request may have arrived.
        val retried = ConnectException("refused").apply { addSuppressed(IOException("unexpected end of stream")) }
        assertEquals(Outcome.AMBIGUOUS, outcome({ throw retried }, { throw UnknownHostException("dns") }))
    }

    @Test
    fun `a refusal asks the next service and counts only when none can have taken the payment`() = runTest {
        val refusal = { throw http(400, "sendrawtransaction RPC error: {\"code\":-25,\"message\":\"bad-txns-inputs-missingorspent\"}") }
        assertEquals(Outcome.REFUSED, outcome(refusal, refusal)); assertEquals(BOTH, asked)
        assertEquals(Outcome.REFUSED, outcome(refusal, { throw UnknownHostException("dns") }))
        assertEquals(Outcome.REFUSED, outcome({ throw ConnectException("refused") }, refusal))
        // One service's refusal does not stop another one from taking it.
        assertEquals(TXID, offer(refusal, { TXID }).getOrThrow())
        // Whatever the other one says, a service that may have taken it leaves the payment in doubt.
        for (doubt in listOf<() -> String>({ throw SocketTimeoutException("timeout") }, { throw IOException("reset") }, { throw http(408) },
            { throw http(500) }, { throw http(503) }, { throw http(302) })) {
            assertEquals(Outcome.AMBIGUOUS, outcome(refusal, doubt))
            assertEquals(Outcome.AMBIGUOUS, outcome(doubt, refusal))
        }
        assertEquals(Outcome.AMBIGUOUS, outcome({ throw IllegalStateException("unreadable reply") }))
    }

    @Test
    fun `a service that already has the payment did not refuse it`() = runTest {
        for (reason in listOf("Transaction already in block chain", "txn-already-in-mempool", "txn-already-known",
            "txn-same-nonwitness-data-in-mempool", "Transaction outputs ALREADY in utxo set")) {
            assertEquals(reason, Outcome.AMBIGUOUS, outcome({ throw http(400, reason) }, { throw http(400, "bad-txns-inputs-missingorspent") }))
        }
    }

    @Test
    fun `a service that refused stays available and one that failed is not asked again at once`() = runTest {
        val pool = WalletProviderPool { 0L }
        val refusal = { throw http(400, "min relay fee not met") }
        offer({ throw SocketTimeoutException("timeout") }, refusal, pool = pool); assertEquals(BOTH, asked)
        val second = offer(refusal, pool = pool).exceptionOrNull() as BitcoinBroadcastFailure
        assertEquals(BOTH.drop(1), asked); assertEquals(Outcome.REFUSED, second.outcome)
        assertTrue(offer({ throw CancellationException("left") }, pool = pool).exceptionOrNull() is CancellationException)
    }

    @Test
    fun `the signed bytes name the coins they spend`() {
        val coins = listOf(BitcoinCoin(COIN, 1), BitcoinCoin("22".repeat(32), 0xFFFF_FFFEL))
        assertEquals(coins, signedInputs(transaction(coins)))
        assertEquals(coins, signedInputs(transaction(coins, script = "aa".repeat(0xFD), length = "fdfd00")))
        assertEquals(coins.take(1), signedInputs(SEGWIT))
        // Bytes that are cut short, or are no transaction, name none: nothing can be proven from them.
        for (bytes in listOf("", "00aa", "02000000", "0200000000010", SEGWIT.take(80), "02000000" + "ff".repeat(60), "0200000003" + "zz")) {
            assertEquals(bytes, emptyList<BitcoinCoin>(), signedInputs(bytes))
        }
    }

    @Test
    fun `only a confirmed transaction that spent one of its coins proves that a payment never confirms`() = runTest {
        val other = "33".repeat(32)
        suspend fun state(status: BitcoinEsploraTxStatus?, vararg spends: BitcoinEsploraOutspend?): BitcoinPaymentState {
            val coins = spends.indices.map { BitcoinCoin("%02x".format(it + 1).repeat(32), it.toLong()) }
            val api = object : BitcoinIndexerApi by Unused {
                override suspend fun getTransaction(url: String) = BitcoinEsploraTransaction(TXID, status ?: throw http(404, "Transaction not found"))
                override suspend fun getOutspend(url: String): BitcoinEsploraOutspend {
                    val coin = coins.single { url == "https://node.example/tx/${it.txid}/outspend/${it.vout}" }
                    return spends[coins.indexOf(coin)] ?: throw http(400)
                }
            }
            return RetrofitBitcoinIndexerClient(api).paymentState(TXID, signedInputs(transaction(coins)), Network.Mainnet, "https://node.example")
        }
        val unspent = BitcoinEsploraOutspend(false)
        fun spentBy(txid: String, confirmed: Boolean) = BitcoinEsploraOutspend(true, txid, if (confirmed) CONFIRMED else BitcoinEsploraTxStatus(false))
        assertEquals(BitcoinPaymentState.CONFIRMED, state(CONFIRMED, spentBy(other, true)))
        // It is in a mempool, so no block holds a transaction that competes with it.
        assertEquals(BitcoinPaymentState.UNDECIDED, state(BitcoinEsploraTxStatus(false), spentBy(other, true)))
        assertEquals(BitcoinPaymentState.REPLACED, state(null, spentBy(other, true)))
        assertEquals(BitcoinPaymentState.REPLACED, state(null, unspent, null, spentBy(other, true)))
        // Nobody has it. That proves nothing either, but it is told apart, once every coin was read.
        assertEquals(BitcoinPaymentState.UNLISTED, state(null, spentBy(other, false)))
        assertEquals(BitcoinPaymentState.UNLISTED, state(null, unspent, unspent))
        assertEquals(BitcoinPaymentState.UNDECIDED, state(null, unspent, null))
        assertEquals(BitcoinPaymentState.UNDECIDED, state(null, null))
        assertEquals(BitcoinPaymentState.CONFIRMED, state(null, spentBy(TXID, true)))
        assertEquals(BitcoinPaymentState.UNDECIDED, state(null, spentBy(TXID, false)))
        // A reply that names no spender or no block proves nothing.
        assertEquals(BitcoinPaymentState.UNDECIDED, state(null, BitcoinEsploraOutspend(true, null, CONFIRMED)))
        assertEquals(BitcoinPaymentState.UNDECIDED, state(null, BitcoinEsploraOutspend(true, other, BitcoinEsploraTxStatus(true))))
    }

    private fun http(code: Int, reason: String = "") = HttpException(
        if (code >= 400) Response.error<String>(code, reason.toResponseBody(null))
        else Response.error("".toResponseBody(null), okhttp3.Response.Builder().code(code).message("Found")
            .protocol(okhttp3.Protocol.HTTP_1_1).request(okhttp3.Request.Builder().url("https://node.example/").build()).build())
    )

    private object Unused : BitcoinIndexerApi {
        override suspend fun getAddress(url: String): BitcoinEsploraAddress = error(url)
        override suspend fun getUtxos(url: String): List<BitcoinEsploraUtxo> = error(url)
        override suspend fun getTransactions(url: String): List<BitcoinEsploraTransaction> = error(url)
        override suspend fun getTransaction(url: String): BitcoinEsploraTransaction = error(url)
        override suspend fun getFeeEstimates(url: String): Map<String, Double> = error(url)
        override suspend fun getOutspend(url: String): BitcoinEsploraOutspend = error(url)
        override suspend fun broadcastTransaction(url: String, body: RequestBody): String = error(url)
    }

    private companion object {
        val BOTH = listOf("https://blockstream.info/api/tx", "https://mempool.space/api/tx")
        val TXID = "11".repeat(32)
        const val COIN = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        val CONFIRMED = BitcoinEsploraTxStatus(true, "44".repeat(32), 800_000)
        val SEGWIT = transaction(listOf(BitcoinCoin(COIN, 1)), marker = "0001")

        fun transaction(coins: List<BitcoinCoin>, marker: String = "", script: String = "", length: String = "00") =
            "02000000" + marker + "%02x".format(coins.size) + coins.joinToString("") { coin ->
                coin.txid.chunked(2).reversed().joinToString("") +
                    "%08x".format(coin.vout).chunked(2).reversed().joinToString("") + length + script + "fdffffff"
            } + "01" + "8813000000000000" + "00" + "00000000"
    }
}
