package jp.co.soramitsu.wallet.impl.data.historySource

import com.google.gson.JsonObject
import java.math.BigDecimal
import java.math.BigInteger
import java.time.LocalDateTime
import java.time.ZoneOffset
import jp.co.soramitsu.common.data.model.CursorPage
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.fearless_utils.runtime.AccountId
import jp.co.soramitsu.fearless_utils.ss58.SS58Encoder
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.data.network.subquery.HistoryNotSupportedException
import jp.co.soramitsu.wallet.impl.data.network.subquery.NativeTransferHistoryApi
import jp.co.soramitsu.wallet.impl.domain.interfaces.TransactionFilter
import jp.co.soramitsu.wallet.impl.domain.model.Operation

private const val ACALA = "fc41b9bd8ef8fe53d58c7ea67c794c7ec9a73daf05e6d54b14ff6342c99ba64c"
private const val KARURA = "baf5aabe40646d11f0ee8abbdc64f4a4b7674925cba08e4a05ff9ebed6e2126b"
private const val HEIMA = "2fc8bb6ed7c0051bdcf4866c322ed32b6276572713607e3297ccf411b8f14aa9"
internal const val NEUROWEB_GENESIS = "e7e0962324a3b86c83404dbea483f25fb5dab4c224791c81b756cfc948006174"
private val HASH = Regex("0x[0-9a-fA-F]{64}")
private val CURSOR = Regex("[a-zA-Z0-9+/=]{1,512}")
private val RAW_AMOUNT = Regex("""[0-9]{1,39}(?:\.[0-9]{1,38})?(?:[Ee][+-]?[0-9]{1,2})?""")

private const val TRANSFERS = """
    query(${'$'}address:String!, ${'$'}token:String!, ${'$'}first:Int!, ${'$'}after:Cursor) {
        _metadata { genesisHash }
        transfers(first:${'$'}first, after:${'$'}after, orderBy:[BLOCK_NUMBER_DESC,EVENT_INDEX_DESC],
            filter:{tokenId:{equalTo:${'$'}token},or:[{fromId:{equalTo:${'$'}address}},{toId:{equalTo:${'$'}address}}]}) {
            pageInfo { endCursor hasNextPage }
            nodes { id fromId toId tokenId amount blockNumber extrinsic timestamp eventIndex }
        }
    }
"""

/** Native event history only. Never send a wallet address to a catalog-provided fallback URL. */
internal class NativeTransferHistorySource(private val api: NativeTransferHistoryApi) : HistorySource {
    override suspend fun getOperations(
        pageSize: Int,
        cursor: String?,
        filters: Set<TransactionFilter>,
        accountId: AccountId,
        chain: Chain,
        chainAsset: Asset,
        accountAddress: String
    ): CursorPage<Operation> {
        val network = when (chain.id) {
            ACALA -> Network("ACA", 10, 12, "https://api.polkawallet.io/acala-history-subql")
            KARURA -> Network("KAR", 8, 12, "https://api.polkawallet.io/karura-history-subql")
            HEIMA -> Network("HEI", 31, 18, "https://litentry-api.statescan.io")
            NEUROWEB_GENESIS -> Network("NEURO", 101, 12, "https://neuroweb.ai/api/explorer")
            else -> throw HistoryNotSupportedException()
        }
        if (TransactionFilter.TRANSFER !in filters || !network.supports(chain, chainAsset)) {
            throw HistoryNotSupportedException()
        }
        require(pageSize in 1..100)
        require(accountId.size == 32 && SS58Encoder.encode(accountId, network.prefix) == accountAddress)
        val account = Account(network, chainAsset, accountAddress)
        return when (chain.id) {
            HEIMA -> account.statescan(pageSize, cursor)
            NEUROWEB_GENESIS -> account.neuroWeb(pageSize, cursor)
            else -> account.polkawallet(pageSize, cursor)
        }
    }

    private data class Network(val token: String, val prefix: Short, val decimals: Int, val url: String) {
        fun supports(chain: Chain, asset: Asset) =
            chain.externalApi?.history == null && chain.ecosystem == Ecosystem.Substrate && !chain.isTestNet &&
                chain.addressPrefix == prefix.toInt() && asset.chainId == chain.id && asset.isUtility &&
                asset.type == ChainAssetType.Normal && asset.symbol.equals(token, ignoreCase = true) && asset.precision == decimals
    }

    private inner class Account(val network: Network, val asset: Asset, val address: String) {
        suspend fun polkawallet(size: Int, cursor: String?): CursorPage<Operation> {
            require(cursor == null || CURSOR.matches(cursor))
            val variables = JsonObject().apply {
                addProperty("address", address)
                addProperty("token", network.token)
                addProperty("first", size)
                addProperty("after", cursor)
            }
            val request = JsonObject().apply {
                addProperty("query", TRANSFERS)
                add("variables", variables)
            }
            val response = api.getPolkawalletTransfers(network.url, request)
            require(!response.has("errors"))
            val data = response.getAsJsonObject("data")
            require(data.getAsJsonObject("_metadata").text("genesisHash") == "0x" + asset.chainId)
            val transfers = data.getAsJsonObject("transfers")
            val nodes = transfers.getAsJsonArray("nodes")
            require(nodes.size() <= size)
            val pageInfo = transfers.getAsJsonObject("pageInfo")
            val next = if (pageInfo.flag("hasNextPage")) {
                pageInfo.text("endCursor").also { require(nodes.size() > 0 && it != cursor && CURSOR.matches(it)) }
            } else null
            val operations = nodes.map {
                val node = it.asJsonObject
                require(node.text("tokenId") == network.token)
                val block = node.text("blockNumber").toLong()
                val event = node.number("eventIndex")
                val id = node.text("id")
                require(block > 0 && id == "$block-$event")
                val hash = node.get("extrinsic")?.takeUnless { it.isJsonNull }?.let { node.text("extrinsic") }
                require(hash == null || HASH.matches(hash))
                val time = LocalDateTime.parse(node.text("timestamp")).toInstant(ZoneOffset.UTC).toEpochMilli()
                transfer(id, node.text("fromId"), node.text("toId"), node.text("amount"), time, hash)
            }
            require(operations.distinctBy { it.id }.size == operations.size)
            return CursorPage(next, operations)
        }

        suspend fun statescan(size: Int, cursor: String?): CursorPage<Operation> {
            var page = cursor?.toIntOrNull() ?: 0
            require(cursor == null || (page >= 0 && cursor == page.toString()))
            // Statescan can also return non-native assets. Skip empty pages without an unbounded fetch.
            repeat(5) {
                val response = api.getStatescanTransfers(network.url + "/accounts/$address/transfers", page, size)
                require(response.number("page") == page.toLong() && response.number("pageSize") == size.toLong())
                val rows = response.getAsJsonArray("items")
                val remaining = response.number("total") - page.toLong() * size
                require(rows.size().toLong() == remaining.coerceIn(0L, size.toLong()))
                val hasMore = remaining > size
                val operations = rows.mapNotNull {
                    val row = it.asJsonObject
                    if (!row.flag("isNativeAsset")) return@mapNotNull null
                    require(!row.has("isFinalized") || row.flag("isFinalized"))
                    val index = row.getAsJsonObject("indexer")
                    val block = index.number("blockHeight")
                    require(block > 0 && HASH.matches(index.text("blockHash")))
                    val id = "$block-" + index.number("eventIndex")
                    transfer(id, row.text("from"), row.text("to"), row.text("balance"), index.number("blockTime"), null)
                }
                require(operations.distinctBy { it.id }.size == operations.size)
                if (!hasMore) return CursorPage(null, operations)
                require(page < Int.MAX_VALUE)
                page++
                if (operations.isNotEmpty()) return CursorPage(page.toString(), operations)
            }
            error("No native transfers in Statescan pages")
        }

        suspend fun neuroWeb(size: Int, cursor: String?): CursorPage<Operation> {
            require(cursor == null)
            val response = api.getNeuroWebAccount(network.url + "/$address")
            require(response.flag("cached") && response.text("address") == address)
            val operations = response.getAsJsonArray("transactions").flatMap { transaction ->
                val tx = transaction.asJsonObject
                if (tx.text("status") == "success") nativeMovements(tx) else emptyList()
            }
            // This explorer only exposes its recent cache and cannot establish an empty history.
            check(operations.isNotEmpty() && operations.distinctBy { it.id }.size == operations.size)
            return CursorPage(null, operations.sortedByDescending { it.time }.take(size))
        }

        private fun nativeMovements(tx: JsonObject): List<Operation> {
            val hash = tx.text("extrinsicHash")
            require(HASH.matches(hash) && tx.number("blockNumber") > 0)
            val time = tx.number("timestampMs")
            val matches = tx.getAsJsonArray("transfers").mapNotNull {
                val movement = it.asJsonObject
                if (movement.text("kind") != "native") return@mapNotNull null
                require(movement.text("asset") == network.token && movement.number("decimals") == network.decimals.toLong())
                movement.takeIf { row -> row.text("from") == address || row.text("to") == address }
            }
            return matches.mapIndexed { index, row ->
                // Match the locally recorded send by its hash. Batch calls may have more than one movement.
                val id = if (index == 0) hash else "$hash-$index"
                transfer(id, row.text("from"), row.text("to"), row.text("amount"), time, hash)
            }
        }

        private fun transfer(id: String, from: String, to: String, raw: String, time: Long, hash: String?): Operation {
            require(time > 0 && (address == from || address == to))
            val other = if (address == from) to else from
            require(other.length in 47..49 && SS58Encoder.encode(SS58Encoder.decode(other), network.prefix) == other)
            // Statescan sometimes returns plancks in scientific notation. Bound the exponent before expanding.
            require(RAW_AMOUNT.matches(raw))
            val amount: BigInteger = BigDecimal(raw).toBigIntegerExact()
            require(amount.bitLength() <= 128)
            // The event confirms the balance movement. A block hash is not the extrinsic hash.
            val type = Operation.Type.Transfer(hash, address, amount, to, from, Operation.Status.COMPLETED, fee = null)
            return Operation(id, address, type, time, asset)
        }
    }
}

private fun JsonObject.text(key: String): String = getAsJsonPrimitive(key).also { require(it.isString) }.asString

private fun JsonObject.flag(key: String): Boolean = getAsJsonPrimitive(key).also { require(it.isBoolean) }.asBoolean

private fun JsonObject.number(key: String): Long =
    getAsJsonPrimitive(key).also { require(it.isNumber) }.asString.toLong().also { require(it >= 0) }
