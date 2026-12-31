package jp.co.soramitsu.runtime.multiNetwork.chain.remote

import com.google.gson.Gson
import java.math.BigDecimal
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import jp.co.soramitsu.common.data.network.coingecko.CoingeckoApi
import jp.co.soramitsu.common.data.network.coingecko.FiatCurrency
import jp.co.soramitsu.common.data.network.ton.TonApi
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.converter.scalars.ScalarsConverterFactory

/** TI and TonAPI as a test sets them up. Anything not set up answers like TI's router: 404 "Route not found". */
internal class FakeTonNetwork : Interceptor {
    data class Call(val method: String, val url: String, val body: String?)

    val calls: MutableList<Call> = Collections.synchronizedList(mutableListOf())

    /** How long the network takes to answer, for tests in which requests must overlap. */
    @Volatile
    var latencyMillis = 0L

    private val answers = ConcurrentHashMap<String, Pair<Int, String>>()
    private val refusals = ConcurrentHashMap<String, AtomicInteger>()

    /** The app's TonApi exactly as NetworkModule.provideTonApi builds it, on this network. */
    fun tonApi(): TonApi = Retrofit.Builder()
        .client(OkHttpClient.Builder().addInterceptor(this).build())
        .baseUrl("https://tonapi.io/")
        .addConverterFactory(ScalarsConverterFactory.create())
        .addConverterFactory(GsonConverterFactory.create(Gson()))
        .build()
        .create(TonApi::class.java)

    fun get(url: String, status: Int = 200, body: Any) {
        answers["GET $url"] = status to body.toString()
    }

    fun post(url: String, status: Int = 200, body: String) {
        answers["POST $url"] = status to body
    }

    /** The next [times] requests to [url] are over the anonymous rate limit, worded as TonAPI words it. */
    fun refuse(url: String, times: Int) {
        refusals[url] = AtomicInteger(times)
    }

    fun urlsAt(baseUrl: String): List<String> = calls.filter { it.url.startsWith("$baseUrl/") }.map { it.url }

    fun bodiesTo(url: String): List<String> = calls.filter { it.url == url }.mapNotNull { it.body }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.newBuilder().query(null).build().toString()
        val body = request.body?.let { Buffer().also(it::writeTo).readUtf8() }
        calls += Call(request.method, url, body)
        if (latencyMillis > 0) Thread.sleep(latencyMillis)

        val refused = refusals[url]?.let { it.getAndDecrement() > 0 } == true
        val (status, answer) = if (refused) {
            429 to """{"error":"rate limit: anonymous tier"}"""
        } else {
            answers["${request.method} $url"] ?: (
                404 to """{"message":"Route ${request.method}:${request.url.encodedPath} not found",""" +
                    """"error":"Not Found","statusCode":404}"""
                )
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message(if (status == 200) "OK" else "Not Found")
            .body(answer.toResponseBody("application/json".toMediaType()))
            .build()
    }
}

internal class EmptyCoingeckoApi : CoingeckoApi {
    override suspend fun getAssetPrice(
        priceIds: String,
        currency: String,
        includeRateChange: Boolean
    ): Map<String, Map<String, BigDecimal>> = emptyMap()

    override suspend fun getSingleAssetPrice(priceIds: String, currency: String): Map<String, Map<String, Double>> =
        emptyMap()

    override suspend fun getSupportedCurrencies(): List<String> = emptyList()

    override suspend fun getFiatConfig(): List<FiatCurrency> = emptyList()
}
