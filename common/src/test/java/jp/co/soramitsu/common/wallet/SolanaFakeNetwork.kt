package jp.co.soramitsu.common.wallet

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import jp.co.soramitsu.common.data.network.solana.JupiterTokenAccountListing
import jp.co.soramitsu.common.data.network.solana.MoltNodeTokenAccountListing
import jp.co.soramitsu.common.data.network.solana.SolanaHoldingsApi
import jp.co.soramitsu.common.data.network.solana.SolanaRpcApi
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import retrofit2.Response

/**
 * Solana mainnet as the app meets it at the HTTP layer: nodes that serve account reads and may refuse to list token
 * accounts, and the two listing services. [accounts] is what is on chain. Every request is recorded.
 */
internal class SolanaFakeNetwork : SolanaRpcApi, SolanaHoldingsApi {
    data class Account(val address: String, val wallet: String, val mint: String, val amount: String, val program: String, val decimals: Int = 6)

    val accounts = LinkedHashMap<String, Account>()

    /** Host to method. */
    val requests = mutableListOf<Pair<String, String>>()
    val batches = mutableListOf<Pair<String, Int>>()

    /** What a host does instead of answering a method: throws, or returns its own text as the whole response. */
    val failures = mutableMapOf<Pair<String, String>, () -> String?>()
    var genesis = mutableMapOf<String, String>()
    var lamports = 2_500_000_000L

    /** Replace what a listing service names; null means the truth. */
    var moltNodeList: List<String>? = null
    var jupiterList: List<String>? = null

    fun put(account: Account) { accounts[account.address] = account }

    /** Makes [hosts] fail on [method]; every method when it is null. */
    fun fail(vararg hosts: String, method: String? = null, with: () -> String?) =
        hosts.forEach { host -> (method?.let(::listOf) ?: METHODS).forEach { failures[host to it] = with } }

    fun asked(host: String) = requests.count { it.first == host }

    fun requestsTo(vararg hosts: String) = requests.filter { it.first in hosts }

    override suspend fun postJsonRpc(url: String, body: JsonObject): JsonObject {
        val host = java.net.URI(url).host
        val method = body["method"].asString
        requests += host to method
        failures[host to method]?.invoke()?.let { return JsonParser.parseString(it.replace("\$id", body["id"].toString())).asJsonObject }
        val params = body["params"]?.asJsonArray ?: JsonArray()
        val result = when (method) {
            "getGenesisHash" -> "\"${genesis[host] ?: UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH}\""
            "getBalance" -> """{"context":{"slot":1},"value":$lamports}"""
            "getTokenAccountsByOwner" -> list(host, params)
            "getMultipleAccounts" -> read(host, params[0].asJsonArray.map { it.asString })
            else -> error("Unexpected method $method")
        }
        return JsonParser.parseString("""{"jsonrpc":"2.0","id":${body["id"]},"result":$result}""").asJsonObject
    }

    override suspend fun holdings(url: String): JsonObject {
        requests += JUPITER to "holdings"
        failures[JUPITER to "holdings"]?.invoke()?.let { return JsonParser.parseString(it).asJsonObject }
        val wallet = url.removePrefix(JupiterTokenAccountListing.URL)
        val named = jupiterList ?: accounts.values.filter { it.wallet == wallet }.map { it.address }
        val tokens = named.withIndex().joinToString(",") { (index, address) ->
            val account = accounts[address]
            """"${account?.mint ?: "unknown$index"}#$index":[{"account":"$address","amount":"999","programId":"${account?.program}"}]"""
        }
        return JsonParser.parseString("""{"amount":"1","tokens":{$tokens}}""").asJsonObject
    }

    private fun list(host: String, params: JsonArray): String {
        val wallet = params[0].asString
        val program = params[1].asJsonObject["programId"].asString
        val own = accounts.values.filter { it.wallet == wallet && it.program == program }
        val rows = if (host == MOLTNODE) {
            check(params[2].asJsonObject["dataSlice"].asJsonObject["length"].asInt == 0)
            (moltNodeList?.filter { (accounts[it]?.program ?: SPL) == program } ?: own.map { it.address }).map { """{"pubkey":"$it"}""" }
        } else {
            own.map { """{"pubkey":"${it.address}","account":${parsed(it)}}""" }
        }
        return """{"context":{"slot":1},"value":[${rows.joinToString(",")}]}"""
    }

    private fun read(host: String, addresses: List<String>): String {
        batches += host to addresses.size
        if (host == PUBLICNODE && addresses.size > 10) throw http(403, "A maximum of 10 accounts is allowed")
        return """{"context":{"slot":1},"value":[${addresses.joinToString(",") { accounts[it]?.let(::parsed) ?: "null" }}]}"""
    }

    private fun parsed(account: Account): String = if (account.program == SYSTEM) {
        """{"owner":"$SYSTEM","lamports":5,"executable":false,"data":["","base64"],"space":0}"""
    } else {
        """{"owner":"${account.program}","lamports":2039280,"executable":false,"data":{"program":"spl-token","parsed":{"type":"account",
            "info":{"mint":"${account.mint}","owner":"${account.wallet}","state":"initialized",
            "tokenAmount":{"amount":"${account.amount}","decimals":${account.decimals}}}}}}"""
    }

    fun listings() = listOf(MoltNodeTokenAccountListing(this), JupiterTokenAccountListing(this))

    companion object {
        const val MAINNET_BETA = "api.mainnet-beta.solana.com"
        const val PUBLICNODE = "solana-rpc.publicnode.com"
        const val VIBESTATION = "public.rpc.solanavibestation.com"
        const val MOLTNODE = "moltnode.ag"
        const val JUPITER = "api.jup.ag"
        const val SYSTEM = "11111111111111111111111111111111"
        const val SPL = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
        const val TOKEN_2022 = "TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb"
        val NODES = arrayOf(MAINNET_BETA, PUBLICNODE, VIBESTATION)
        private val METHODS = listOf("getGenesisHash", "getBalance", "getTokenAccountsByOwner", "getMultipleAccounts", "holdings")

        fun refused(): String? = throw IOException("Connection refused")

        fun timedOut(): String? = throw java.net.SocketTimeoutException("timeout")

        fun http(code: Int, message: String = "refused", retryAfter: String? = null): HttpException {
            val raw = okhttp3.Response.Builder().code(code).message(message).protocol(okhttp3.Protocol.HTTP_1_1)
                .request(okhttp3.Request.Builder().url("https://fixture.invalid/").build())
                .headers(retryAfter?.let { Headers.headersOf("Retry-After", it) } ?: Headers.headersOf()).build()
            return HttpException(Response.error<Any>(message.toResponseBody("text/plain".toMediaType()), raw))
        }
    }
}
