package jp.co.soramitsu.wallet.impl.data.network.model

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import jp.co.soramitsu.common.data.network.subquery.SubQueryResponse
import jp.co.soramitsu.wallet.impl.data.network.model.request.SubqueryHistoryRequest
import jp.co.soramitsu.wallet.impl.data.network.model.request.loadSubqueryHistoryPage
import jp.co.soramitsu.wallet.impl.data.network.model.response.SubqueryHistoryElementResponse
import jp.co.soramitsu.wallet.impl.data.network.model.response.SubqueryHistoryElementResponse.Query.HistoryElements
import jp.co.soramitsu.wallet.impl.domain.interfaces.TransactionFilter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

class SubqueryHistoryTest {
    @Test
    fun `the four providers request rewards and use one recent query for a complete first page`() {
        for (network in listOf("kusama-ah", "astar", "hydra", "bifrost-polkadot")) {
            val url = "https://subquery-history-$network-prod.novasama-tech.org"
            val before = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()) - TimeUnit.DAYS.toSeconds(1)
            val query = requests(url = url).single()
            val after = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()) - TimeUnit.DAYS.toSeconds(1)
            assertTrue("reward" in query)
            assertTrue((before..after).any { "timestamp:{ greaterThan: \"$it\" }" in query })
        }
    }

    @Test
    fun `short empty or cursorless recent pages always retry without a time bound`() {
        for (page in listOf(page(1), page(0), page(2, null))) {
            val queries = requests(recent = page)
            assertEquals(2, queries.size)
            assertTrue("greaterThan" in queries.first())
            assertFalse("greaterThan" in queries.last())
            assertTrue("reward" in queries.last())
        }
    }

    @Test
    fun `old providers and pagination stay unbounded`() {
        val continuation = requests(cursor = "next").single()
        assertTrue("after: \"next\"" in continuation)
        assertTrue("reward" in continuation)
        assertFalse("greaterThan" in continuation)
        val legacy = requests(url = "https://example.org/graphql").single()
        assertFalse("greaterThan" in legacy)
        assertFalse("reward" in legacy)
        assertTrue("reward" in requests(url = "https://example.org/graphql", rewards = true).single())
    }

    @Test
    fun `a timeout on the unbounded retry stays a failure so cached operations survive`() {
        val failure = SocketTimeoutException("history unavailable")
        val result = runCatching {
            runBlocking {
                loadSubqueryHistoryPage(URL, 2, null, false) { _, cutoff ->
                    if (cutoff == null) throw failure
                    page(1)
                }
            }
        }
        assertSame(failure, result.exceptionOrNull())
    }

    @Test
    fun `the nested response retains reward only rows alongside transfers and extrinsics`() {
        val payload = """
            {"data":{"query":{"historyElements":{
              "pageInfo":{"startCursor":"first","endCursor":"last"},
              "nodes":[
                {"id":"1","timestamp":"1700000000","address":"a",
                 "reward":{"era":42,"amount":"21","validator":"b","isReward":true}},
                {"id":"2","timestamp":"1700000001","address":"a","transfer":null,"extrinsic":null},
                {"id":"3","timestamp":"1700000002","address":"a",
                 "transfer":{"from":"a","to":"b","amount":"35","fee":"1","success":true}},
                {"id":"4","timestamp":"1700000003","address":"a",
                 "extrinsic":{"hash":"0x04","module":"balances","call":"transfer","fee":"2","success":true}}
              ]
            }}}}
        """.trimIndent()
        val type = object : TypeToken<SubQueryResponse<SubqueryHistoryElementResponse>>() {}.type
        val response: SubQueryResponse<SubqueryHistoryElementResponse> = Gson().fromJson(payload, type)
        val history = response.data.query.historyElements
        val rows = history.operationNodes
        assertEquals(listOf("1", "3", "4"), rows.map { it.id })
        assertEquals("21", rows.first().reward?.amount.toString())
        assertEquals("35", rows[1].transfer?.amount.toString())
        assertEquals("0x04", rows.last().extrinsic?.hash)
        assertEquals("last", history.pageInfo.endCursor)
    }

    private fun page(count: Int, endCursor: String? = "next") = HistoryElements(
        Array(count) { HistoryElements.Node(it.toString(), "1700000000", "a", null, null, null) },
        HistoryElements.PageInfo("first", endCursor)
    )

    private fun requests(
        url: String = URL,
        rewards: Boolean = false,
        cursor: String? = null,
        recent: HistoryElements = page(2)
    ) = runBlocking {
        val queries = mutableListOf<String>()
        val unbounded = page(2)
        val result = loadSubqueryHistoryPage(url, 2, cursor, rewards) { includeRewards, cutoff ->
            queries += SubqueryHistoryRequest("a", 2, cursor, TransactionFilter.entries.toSet(), includeRewards, cutoff).query
            if (cutoff == null) unbounded else recent
        }
        if (queries.size > 1) assertSame(unbounded, result)
        queries
    }

    private companion object {
        const val URL = "https://subquery-history-astar-prod.novasama-tech.org"
    }
}
