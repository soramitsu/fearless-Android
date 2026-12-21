package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import jp.co.soramitsu.common.data.network.NetworkApiCreator
import jp.co.soramitsu.common.data.network.WalletProviderPool
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerApi
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.RetrofitBitcoinIndexerClient
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

/** The two public Bitcoin services as the production client reaches them over HTTP. */
class EsploraServices {
    /** Host and signed bytes of every broadcast, in order. */
    val broadcasts = mutableListOf<Pair<String, String>>()

    /** The status and text of a service's reply to a broadcast, or a connection failure. */
    var onBroadcast: (host: String) -> Pair<Int, String> = { REFUSED }

    /** JSON by path below the API's root; everything else is 404. */
    val found = mutableMapOf<String, String>()

    val client: BitcoinIndexerClient = RetrofitBitcoinIndexerClient(
        NetworkApiCreator(OkHttpClient.Builder().addInterceptor { answer(it.request()) }.build(), "https://blockstream.info/")
            .create(BitcoinIndexerApi::class.java),
        // Time moves on between two requests, so that no service stays excluded after a failure.
        WalletProviderPool { now.also { now += 60_000 } }
    )

    private var now = 0L

    private fun answer(request: Request): Response {
        val path = request.url.encodedPath.removePrefix("/api")
        val (code, body) = if (request.method == "POST" && path == "/tx") {
            broadcasts += request.url.host to Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
            onBroadcast(request.url.host)
        } else {
            found[path]?.let { 200 to it } ?: (404 to "Transaction not found")
        }
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("reply").body(body.toResponseBody()).build()
    }

    fun confirm(txid: String) { found["/tx/$txid/status"] = CONFIRMED }

    fun spend(coin: String, vout: Long, by: String, confirmed: Boolean) {
        found["/tx/$coin/outspend/$vout"] = """{"spent":true,"txid":"$by","vin":0,"status":${if (confirmed) CONFIRMED else """{"confirmed":false}"""}}"""
    }

    companion object {
        val REFUSED = 400 to """sendrawtransaction RPC error: {"code":-25,"message":"bad-txns-inputs-missingorspent"}"""
        private val CONFIRMED = """{"confirmed":true,"block_height":800000,"block_hash":"${"00".repeat(32)}","block_time":1700000000}"""
    }
}
