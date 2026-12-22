package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import jp.co.soramitsu.common.data.network.NetworkApiCreator
import jp.co.soramitsu.common.data.network.WalletProviderPool
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.RetrofitBitcoinIndexerClient
import jp.co.soramitsu.common.di.modules.NetworkModule
import jp.co.soramitsu.testshared.network.DroppingServer
import okhttp3.Interceptor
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

    /** Takes the broadcasts to its host in place of [onBroadcast], over a real connection. */
    var servers: Map<String, DroppingServer> = emptyMap()

    /** JSON by path below the API's root. What is not here gets [unknown]'s answer. */
    val found = mutableMapOf<String, String>()

    val client: BitcoinIndexerClient = RetrofitBitcoinIndexerClient(
        NetworkModule().provideBitcoinIndexerApi(NetworkApiCreator(OkHttpClient.Builder().addInterceptor(::reply).build(), "https://blockstream.info/")),
        // Time moves on between two requests, so that no service stays excluded after a failure.
        WalletProviderPool { now.also { now += 60_000 } }
    )

    private var now = 0L

    private fun reply(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val server = servers[request.url.host]?.takeIf { request.method == "POST" } ?: return answer(request)
        // A read first, so that the broadcast finds an open connection.
        chain.proceed(Request.Builder().url(server.url).build()).close()
        return chain.proceed(request.newBuilder().url("${server.url}/tx").build())
    }

    private fun answer(request: Request): Response {
        val path = request.url.encodedPath.removePrefix("/api")
        val (code, body) = if (request.method == "POST" && path == "/tx") {
            broadcasts += request.url.host to Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
            onBroadcast(request.url.host)
        } else {
            found[path]?.let { 200 to it } ?: unknown(path)
        }
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("reply").body(body.toResponseBody()).build()
    }

    /** blockstream.info and mempool.space, asked on 23 December 2026 for a transaction that does not exist: only its own path says so. */
    private fun unknown(path: String): Pair<Int, String> = when {
        path.endsWith("/status") -> 200 to UNCONFIRMED
        "/outspend/" in path -> 200 to """{"spent":false}"""
        else -> 404 to "Transaction not found"
    }

    /** Every service has [txid] now, in its mempool or in a block. */
    fun list(txid: String, confirmed: Boolean) {
        val status = if (confirmed) CONFIRMED else UNCONFIRMED
        found["/tx/$txid"] = """{"txid":"$txid","version":2,"locktime":0,"vin":[],"vout":[],"size":222,"weight":561,"fee":282,"status":$status}"""
        found["/tx/$txid/status"] = status
    }

    fun spend(coin: String, vout: Long, by: String, confirmed: Boolean) {
        found["/tx/$coin/outspend/$vout"] = """{"spent":true,"txid":"$by","vin":0,"status":${if (confirmed) CONFIRMED else UNCONFIRMED}}"""
    }

    companion object {
        val REFUSED = 400 to """sendrawtransaction RPC error: {"code":-25,"message":"bad-txns-inputs-missingorspent"}"""
        private const val UNCONFIRMED = """{"confirmed":false}"""
        private val CONFIRMED = """{"confirmed":true,"block_height":800000,"block_hash":"${"00".repeat(32)}","block_time":1700000000}"""
    }
}
