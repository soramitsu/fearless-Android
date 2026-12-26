package jp.co.soramitsu.common.data.network

import com.google.gson.JsonParser
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinBroadcastFailure
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.solana.RetrofitSolanaRpcClient
import jp.co.soramitsu.common.data.network.solana.SolanaBroadcastException
import jp.co.soramitsu.common.data.network.ton.SendBlockchainMessageRequest
import jp.co.soramitsu.common.data.network.ton.TonIndexerJsonRpcRequest
import jp.co.soramitsu.common.di.modules.NetworkModule
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.testshared.network.DroppingServer
import jp.co.soramitsu.testshared.network.DroppingServer.Reply
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

/** The production clients against a server that takes a submission and whose answer is lost. */
class SubmittingOnceTest {
    private val module = NetworkModule()
    private val client = OkHttpClient.Builder().retryOnConnectionFailure(true).build()
    private val apis = NetworkApiCreator(client, "https://placeholder.com")
    private val refusals = listOf(Reply(429, "slow down"), Reply(400, "bad-txns-inputs-missingorspent"))

    @Test
    fun `a bitcoin payment whose answer was lost is in doubt and goes to that service once`() = refusals.forEach { refusal ->
        DroppingServer(onRead = { _, _ -> Reply(200, "{}") }) { refusal }.use { server ->
            val bitcoin = module.provideBitcoinIndexerClient(module.provideBitcoinIndexerApi(apis))
            runBlocking { bitcoin.feeEstimates(BitcoinIndexerRoutes.Network.Testnet, server.url) }

            val failure = assertThrows(BitcoinBroadcastFailure::class.java) {
                runBlocking { bitcoin.broadcastTransaction("00aa", BitcoinIndexerRoutes.Network.Testnet, server.url) }
            }

            assertEquals(listOf("00aa"), server.submissions)
            assertEquals(BitcoinBroadcastFailure.Outcome.AMBIGUOUS, failure.outcome)
        }
    }

    @Test
    fun `a solana payment whose answer was lost is in doubt and goes to that node once`() = refusals.forEach { refusal ->
        val genesis = { body: String ->
            Reply(200, """{"jsonrpc":"2.0","id":${JsonParser.parseString(body).asJsonObject["id"]},"result":"${UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH}"}""")
        }
        DroppingServer({ _, body -> "sendTransaction" in body }, { _, body -> genesis(body) }) { refusal }.use { server ->
            val solana = RetrofitSolanaRpcClient(module.provideSolanaRpcApi(apis), server.url, emptyList())

            val failure = assertThrows(SolanaBroadcastException::class.java) { runBlocking { solana.sendRawTransaction("AQIDBA==") } }

            assertEquals(1, server.submissions.size)
            assertEquals(SolanaBroadcastException.Outcome.AMBIGUOUS, failure.outcome)
        }
    }

    @Test
    fun `a ton message whose answer was lost goes to that node once`() = refusals.forEach { refusal ->
        val ton = module.provideTonApi(client)
        val ways = listOf<suspend (String) -> Any>(
            { ton.sendBlockchainMessage("$it/v2/blockchain/message", SendBlockchainMessageRequest("te6cc")) },
            { ton.callIndexerJsonRpc("$it/jsonRPC", TonIndexerJsonRpcRequest(method = "sendBoc", params = mapOf("boc" to "te6cc"))) }
        )
        ways.forEach { send ->
            DroppingServer { refusal }.use { server ->
                runBlocking { ton.getRequest(server.url) }
                assertThrows(IOException::class.java) { runBlocking { send(server.url) } }
                assertEquals(1, server.submissions.size)
            }
        }
    }

    @Test
    fun `an iroha payment whose answer was lost goes to that peer once`() = refusals.forEach { refusal ->
        DroppingServer { refusal }.use { server ->
            val api = module.provideIrohaToriiApi(apis)
            runBlocking { api.health("${server.url}/health") }
            assertThrows(IOException::class.java) {
                runBlocking { module.provideIrohaToriiClient(api).submitTransaction(byteArrayOf(1, 2), server.url) }
            }
            assertEquals(1, server.submissions.size)
        }
    }

    @Test
    fun `no answer of a server makes the client send a body again`() {
        val answers = listOf(
            Reply(307, "", "Location: /again"), Reply(308, "", "Location: /again"), Reply(302, "", "Location: /again"),
            Reply(503, "", "Retry-After: 0"), Reply(408, "")
        )
        answers.forEach { answer ->
            DroppingServer(onFirst = answer, onRead = { _, _ -> Reply(400, "refused") }) { Reply(400, "refused") }.use { server ->
                val status = client.bodiesSubmittedOnce().newCall(submission(server.url)).execute().use { it.code }
                assertEquals(1, server.submissions.size)
                assertEquals("The first answer is the one the app hears", answer.status, status)
                assertEquals(0, server.answered)
            }
        }
    }

    @Test
    fun `an address that takes no connection does not stop a submission`() {
        DroppingServer(onFirst = Reply(200, "taken")) { Reply(400, "refused") }.use { server ->
            // Nothing listens on the first address: the bytes never left, so the second one gets them.
            val dns = object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("::1"), InetAddress.getByName("127.0.0.1"))
            }
            val calls = client.newBuilder().dns(dns).build().bodiesSubmittedOnce()
            val answer = calls.newCall(submission("http://wallet.test:${server.port}")).execute().use { it.body?.string() }
            assertEquals("taken", answer)
            assertEquals(listOf("00aa"), server.submissions)
        }
    }

    private fun submission(url: String) = Request.Builder().url("$url/tx").post("00aa".toRequestBody("text/plain".toMediaType())).build()
}
