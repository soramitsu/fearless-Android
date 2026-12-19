package jp.co.soramitsu.wallet.impl.data.historySource

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.math.BigInteger
import java.time.Instant
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.fearless_utils.ss58.SS58Encoder
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.testshared.any
import jp.co.soramitsu.testshared.whenever
import jp.co.soramitsu.wallet.impl.data.network.subquery.HistoryNotSupportedException
import jp.co.soramitsu.wallet.impl.data.network.subquery.NativeTransferHistoryApi
import jp.co.soramitsu.wallet.impl.data.repository.HistoryRepository
import jp.co.soramitsu.wallet.impl.data.storage.TransferCursorStorage
import jp.co.soramitsu.wallet.impl.domain.CurrentAccountAddressUseCase
import jp.co.soramitsu.wallet.impl.domain.interfaces.TransactionFilter
import jp.co.soramitsu.wallet.impl.domain.model.Operation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.stubbing.Answer

class NativeTransferHistorySourceTest {
    @Test
    fun `read only fallback uses its own client without redirects logging or disk cache`() {
        val client = NativeTransferHistoryApi.client
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertNull(client.cache)
        assertTrue(client.interceptors.isEmpty())
        assertTrue(client.networkInterceptors.isEmpty())
        assertTrue(NativeTransferHistoryApi::class.java.isInstance(NativeTransferHistoryApi.instance))
    }

    @Test
    fun `acala uses bound account token and cursor and preserves exact amounts and UTC`() = runBlocking {
        val f = Fixture(ACALA, "ACA", 10)
        f.reply = { f.polkawallet() }
        val result = f.load(cursor = "previous")
        val call = f.requests.single()
        assertEquals("https://api.polkawallet.io/acala-history-subql", call[0])
        val body = call[1] as JsonObject
        val variables = body.getAsJsonObject("variables")
        assertEquals(f.address, variables["address"].asString)
        assertEquals("ACA", variables["token"].asString)
        assertEquals("previous", variables["after"].asString)
        assertEquals(1, variables["first"].asInt)
        assertTrue(body["query"].asString.contains("BLOCK_NUMBER_DESC,EVENT_INDEX_DESC"))
        assertEquals("next", result.nextCursor)
        val operation = result.single()
        assertEquals("100-1", operation.id)
        assertEquals(Instant.parse("2026-12-16T23:40:00Z").toEpochMilli(), operation.time)
        val transfer = operation.type as Operation.Type.Transfer
        assertEquals(f.address, transfer.receiver)
        assertEquals(f.other, transfer.sender)
        assertEquals(BigInteger("1234567890123456789001"), transfer.amount)
        assertEquals(Operation.Status.COMPLETED, transfer.status)
        assertNull(transfer.hash)
        assertNull(transfer.fee)
    }

    @Test
    fun `karura stops at the last page even with an end cursor and keeps real extrinsic hash`() = runBlocking {
        val f = Fixture(KARURA, "KAR", 8)
        f.reply = { f.polkawallet().replace("true", "false").replace("null", "\"$HASH\"") }
        val result = f.load()
        val call = f.requests.single()
        assertEquals("https://api.polkawallet.io/karura-history-subql", call[0])
        assertEquals("KAR", (call[1] as JsonObject).getAsJsonObject("variables")["token"].asString)
        assertNull(result.nextCursor)
        assertEquals(HASH, (result.single().type as Operation.Type.Transfer).hash)
    }

    @Test
    fun `heima skips non native pages and uses block event identity with no invented hash or fee`() = runBlocking {
        val f = Fixture(HEIMA, "HEI", 31)
        f.reply = { page -> f.statescan(page, native = page > 0) }
        val result = f.load()
        assertEquals(listOf(0, 1), f.requests.map { it[1] })
        assertEquals("https://litentry-api.statescan.io/accounts/${f.address}/transfers", f.requests.first()[0])
        assertEquals(1, f.requests.first()[2])
        assertEquals("2", result.nextCursor)
        val operation = result.single()
        assertEquals("6383300-5", operation.id)
        assertEquals(1734418434000L, operation.time)
        val transfer = operation.type as Operation.Type.Transfer
        assertEquals(f.address, transfer.sender)
        assertEquals(BigInteger("17691000000000000000000"), transfer.amount)
        assertNull(transfer.hash)
        assertNull(transfer.fee)
        assertNull(f.load(result.nextCursor).nextCursor)
    }

    @Test
    fun `malformed amounts pages and unrelated heima transfers fail closed`() = runBlocking {
        val f = Fixture(HEIMA, "HEI", 31)
        val good = f.statescan(0)
        val invalid = listOf("1.9", "1e+10000000", "-4", "1e99", "NaN").map { good.replace("1.7691E+22", it) } +
            listOf(good.replace(f.address, f.other), good.replace("\"page\":0", "\"page\":1"), good.replace(HASH, "bad"))
        for (reply in invalid) {
            f.reply = { reply }
            assertTrue(runCatching { f.load() }.isFailure)
        }
    }

    @Test
    fun `wrong provider genesis token account and partial errors do not replace cached transfers`() = runBlocking {
        val f = Fixture(ACALA, "ACA", 10)
        val good = f.polkawallet()
        for (invalid in listOf(
            good.replace(ACALA, KARURA),
            good.replace("ACA", "KAR"),
            good.replace(f.address, f.other),
            good.replace(f.other, "bad"),
            good.replace("\"data\"", "\"errors\":[{}],\"data\""),
            good.replace("100-1", "100-2")
        )) {
            f.reply = { invalid }
            assertTrue(runCatching {
                f.repository.syncOperationsFirstPage(1, FILTER, ACCOUNT, f.chain, f.asset, f.address)
            }.isFailure)
        }
        verifyNoInteractions(f.dao, f.cursors)
    }

    @Test
    fun `other networks non utility assets wrong addresses and invalid cursors never query providers`() = runBlocking {
        val f = Fixture(ACALA, "ACA", 10)
        assertTrue(runCatching { f.load("invalid cursor") }.isFailure)
        assertTrue(runCatching { f.load(address = f.other) }.isFailure)
        assertTrue(runCatching { f.load(filters = setOf(TransactionFilter.REWARD)) }.exceptionOrNull() is HistoryNotSupportedException)
        whenever(f.asset.isUtility).thenReturn(false)
        assertTrue(runCatching { f.load() }.exceptionOrNull() is HistoryNotSupportedException)
        whenever(f.asset.isUtility).thenReturn(true)
        whenever(f.chain.id).thenReturn("unknown")
        assertTrue(runCatching { f.load() }.exceptionOrNull() is HistoryNotSupportedException)
        assertTrue(f.requests.isEmpty())
    }

    @Test
    fun `an explicit catalog section is never overridden by the fallback`() = runBlocking {
        val f = Fixture(HEIMA, "HEI", 31)
        val unsupported = Chain.ExternalApi.Section(Chain.ExternalApi.Section.Type.UNKNOWN, "https://example.invalid")
        whenever(f.chain.externalApi).thenReturn(Chain.ExternalApi(null, unsupported, null))
        assertTrue(runCatching { f.load() }.exceptionOrNull() is HistoryNotSupportedException)
        assertTrue(f.requests.isEmpty())
    }

    @Test
    fun `neuroweb imports only matching movements from successful calls and preserves older cached rows`() = runBlocking {
        val f = Fixture(NEUROWEB, "NEURO", 101)
        f.reply = { f.neuroWeb() }
        val result = f.repository.syncOperationsFirstPage(100, FILTER, ACCOUNT, f.chain, f.asset, f.address)
        assertEquals("https://neuroweb.ai/api/explorer/${f.address}", f.requests.single()[0])
        assertNull(result.nextCursor)
        val transaction = result.single()
        assertEquals(HASH, transaction.id)
        assertEquals(1657293840251L, transaction.time)
        val movement = transaction.type as Operation.Type.Transfer
        assertEquals(HASH, movement.hash)
        assertEquals(BigInteger("1000000000000"), movement.amount)
        assertNull(movement.fee)
        verify(f.dao).insertAll(any())
        verifyNoMoreInteractions(f.dao)
    }

    @Test
    fun `neuroweb cache miss failed extrinsics wrong accounts and wrong units are unavailable`() = runBlocking {
        val f = Fixture(NEUROWEB, "NEURO", 101)
        val good = f.neuroWeb()
        for (reply in listOf(
            good.replace("\"cached\":true", "\"cached\":false"),
            good.replace("success", "failed"),
            good.replace("\"address\":\"${f.address}\"", "\"address\":\"${f.other}\""),
            good.replace("\"from\":\"${f.address}\"", "\"from\":\"${f.other}\""),
            good.replace("\"decimals\":12", "\"decimals\":10"),
            good.replace("NEURO", "ACA")
        )) {
            f.reply = { reply }
            assertTrue(runCatching { f.load() }.isFailure)
        }
    }

    private class Fixture(val id: String, val token: String, prefix: Short) {
        val chain = mock(Chain::class.java).also {
            whenever(it.id).thenReturn(id)
            whenever(it.addressPrefix).thenReturn(prefix.toInt())
            whenever(it.ecosystem).thenReturn(Ecosystem.Substrate)
        }
        val asset = mock(Asset::class.java).also {
            whenever(it.chainId).thenReturn(id)
            whenever(it.id).thenReturn("native")
            whenever(it.symbol).thenReturn(token.lowercase())
            whenever(it.precision).thenReturn(if (id == HEIMA) 18 else 12)
            whenever(it.type).thenReturn(ChainAssetType.Normal)
            whenever(it.isUtility).thenReturn(true)
        }
        val address = SS58Encoder.encode(ACCOUNT, prefix)
        val other = SS58Encoder.encode(ByteArray(32) { 2 }, prefix)
        val requests = mutableListOf<List<Any?>>()
        var reply: (Int) -> String = { error("Unexpected request") }
        private val api = mock(NativeTransferHistoryApi::class.java, Answer<Any?> {
            requests.add(it.arguments.toList())
            JsonParser.parseString(reply(it.arguments.getOrNull(1) as? Int ?: 0)).asJsonObject
        })
        val dao = mock(OperationDao::class.java)
        val cursors = mock(TransferCursorStorage::class.java)
        private val provider = mock(HistorySourceProvider::class.java).also {
            whenever(it.nativeTransferHistory).thenReturn(NativeTransferHistorySource(api))
        }
        val repository = HistoryRepository(provider, dao, cursors, mock(CurrentAccountAddressUseCase::class.java))

        suspend fun load(cursor: String? = null, address: String = this.address, filters: Set<TransactionFilter> = FILTER) =
            repository.getOperations(1, cursor, filters, ACCOUNT, chain, asset, address)

        fun polkawallet() = """
            {"data":{"_metadata":{"genesisHash":"0x$id"},"transfers":{
                "pageInfo":{"hasNextPage":true,"endCursor":"next"},
                "nodes":[{"id":"100-1","fromId":"$other","toId":"$address","tokenId":"$token",
                    "amount":"1234567890123456789001","extrinsic":null,"timestamp":"2026-12-16T23:40:00",
                    "blockNumber":"100","eventIndex":1}]
            }}}
        """

        fun statescan(page: Int, native: Boolean = true) = """
            {"items":[{"indexer":{"blockHeight":6383300,"blockHash":"$HASH","blockTime":1734418434000,
                "eventIndex":5,"extrinsicIndex":2},"from":"$address","to":"$other","balance":"1.7691E+22",
                "isSigned":true,"isNativeAsset":$native}],"page":$page,"pageSize":1,"total":3}
        """

        fun neuroWeb() = """
            {"cached":true,"address":"$address","transactions":[
                {"status":"success","extrinsicHash":"$HASH","blockNumber":228546,"extrinsicIndex":2,
                    "timestampMs":1657293840251,"transfers":[
                        {"kind":"native","asset":"NEURO","decimals":12,"from":"$address","to":"$other","amount":"1000000000000"},
                        {"kind":"native","asset":"NEURO","decimals":12,"from":"$other","to":"$other","amount":"23"},
                        {"kind":"token"}]},
                {"status":"failed"}]}
        """
    }

    private companion object {
        const val ACALA = "fc41b9bd8ef8fe53d58c7ea67c794c7ec9a73daf05e6d54b14ff6342c99ba64c"
        const val KARURA = "baf5aabe40646d11f0ee8abbdc64f4a4b7674925cba08e4a05ff9ebed6e2126b"
        const val HEIMA = "2fc8bb6ed7c0051bdcf4866c322ed32b6276572713607e3297ccf411b8f14aa9"
        const val NEUROWEB = "e7e0962324a3b86c83404dbea483f25fb5dab4c224791c81b756cfc948006174"
        val ACCOUNT = ByteArray(32) { 1 }
        val FILTER = setOf(TransactionFilter.TRANSFER)
        val HASH = "0x" + "b".repeat(64)
    }
}
