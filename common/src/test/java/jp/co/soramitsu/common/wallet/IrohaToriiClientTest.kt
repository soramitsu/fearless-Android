package jp.co.soramitsu.common.wallet

import jp.co.soramitsu.common.data.network.iroha.IrohaAccountAssetListResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountAssetListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountCapabilities
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountDetails
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountHistoryPage
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountListItem
import jp.co.soramitsu.common.data.network.iroha.IrohaAccountListResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaAssetDefinitionListResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaNodeCapabilities
import jp.co.soramitsu.common.data.network.iroha.IrohaPipelineTransactionStatus
import jp.co.soramitsu.common.data.network.iroha.IrohaPipelineTransactionStatusResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiApi
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiRoutes
import jp.co.soramitsu.common.data.network.iroha.IrohaTransactionSubmissionPayload
import jp.co.soramitsu.common.data.network.iroha.IrohaTransactionSubmissionReceipt
import jp.co.soramitsu.common.data.network.iroha.RetrofitIrohaToriiClient
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.common.utils.IrohaAddressCodec.IrohaAddressException
import jp.co.soramitsu.common.utils.IrohaDataModel
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import retrofit2.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class IrohaToriiClientTest {

    @Test
    fun `delegates read endpoints through validated torii routes`() = runBlocking {
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)

        client.accounts(limit = 50, cursor = "page_2")
        assertEquals(
            "https://taira.sora.org/v1/accounts?limit=50&cursor=page_2",
            api.lastUrl
        )

        client.accountAssets(
            accountId = ACCOUNT,
            limit = 25,
            cursor = "assets_page-2"
        )
        assertEquals(
            "https://taira.sora.org/v1/accounts/$ENCODED_ACCOUNT/assets?limit=25&cursor=assets_page-2",
            api.lastUrl
        )

        client.assetDefinitionsPage(
            limit = 500,
            cursor = "definitions_page-2"
        )
        assertEquals(
            "https://taira.sora.org/v1/assets/definitions?limit=500&cursor=definitions_page-2",
            api.lastUrl
        )

        client.transactionStatus(HASH, scope = IrohaToriiRoutes.TransactionStatusScope.Global)
        assertEquals(
            "https://taira.sora.org/v1/pipeline/transactions/status?hash=$HASH&scope=global",
            api.lastUrl
        )

        client.accountHistory(
            accountId = ACCOUNT,
            limit = 100,
            cursor = "AQ-0aPCF_x",
            filter = IrohaToriiRoutes.transferHistoryFilter(listOf("xor#sora"))
        )
        assertEquals(
            "https://taira.sora.org/v1/accounts/$ENCODED_ACCOUNT/history?limit=100&cursor=AQ-0aPCF_x" +
                "&filter=asset_definition_id%20in%20%5B%22xor%23sora%22%5D%20and%20type%20%3D%20%22TRANSFER%22",
            api.lastUrl
        )
    }

    @Test
    fun `delegates transaction writes with explicit transport contracts`() = runBlocking {
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)

        client.submitTransaction(byteArrayOf(1, 2, 3))
        assertEquals("https://taira.sora.org/v1/pipeline/transactions", api.lastUrl)
        assertEquals("application/x-norito", api.lastRequestBody?.contentType().toString())
    }

    @Test
    fun `routes nexus history through registry torii url while allowing runtime override`() {
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)

        assertFalse(UniversalWalletRegistry.nexus.enabledByDefault)

        runBlocking {
            client.accountHistory(NEXUS_ACCOUNT, limit = 1, network = UniversalWalletRegistry.nexus)
        }
        assertEquals("https://minamoto.sora.org/v1/accounts/$ENCODED_NEXUS_ACCOUNT/history?limit=1", api.lastUrl)

        runBlocking {
            client.accountHistory(
                accountId = NEXUS_ACCOUNT,
                baseUrl = "https://nexus.example",
                network = UniversalWalletRegistry.nexus
            )
        }
        assertEquals("https://nexus.example/v1/accounts/$ENCODED_NEXUS_ACCOUNT/history", api.lastUrl)
    }

    @Test
    fun `rejects wrong-network iroha account ids before fetch`() {
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)

        assertThrows(IrohaAddressException::class.java) {
            runBlocking {
                client.account(NEXUS_ACCOUNT)
            }
        }
        assertThrows(IrohaAddressException::class.java) {
            runBlocking {
                client.accountHistory(NEXUS_ACCOUNT)
            }
        }
        assertThrows(IrohaAddressException::class.java) {
            runBlocking {
                client.accountHistory(ACCOUNT, network = UniversalWalletRegistry.nexus)
            }
        }
        assertEquals(null, api.lastUrl)

        api.accountId = NEXUS_ACCOUNT
        runBlocking {
            client.account(
                accountId = NEXUS_ACCOUNT,
                baseUrl = "https://nexus.example",
                network = UniversalWalletRegistry.nexus
            )
        }
        assertEquals("https://nexus.example/v1/accounts/$ENCODED_NEXUS_ACCOUNT", api.lastUrl)
    }

    @Test
    fun `a wrong genesis or network prefix fails before transmitting a wallet address`() {
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)
        val taira = UniversalWalletRegistry.taira
        val minamoto = UniversalWalletRegistry.nexus
        for (reply in listOf(
            IrohaAccountCapabilities(taira.networkId, minamoto.chainDiscriminant),
            IrohaAccountCapabilities(minamoto.networkId, taira.chainDiscriminant)
        )) {
            api.capabilities = reply
            assertThrows(IllegalStateException::class.java) {
                runBlocking { client.accountAssets(NEXUS_ACCOUNT, network = minamoto) }
            }
            assertEquals("https://minamoto.sora.org/v1/accounts/capabilities", api.lastUrl)
        }
    }

    @Test
    fun `a data model the wallet does not expect fails before transmitting a wallet address`() {
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)
        for (network in UniversalWalletRegistry.irohaNetworks) {
            val account = if (network == UniversalWalletRegistry.taira) ACCOUNT else NEXUS_ACCOUNT
            val origin = requireNotNull(network.toriiBaseUrl)
            for (reported in listOf(null, 0, 3, 9 - network.dataModel.version, 6)) {
                api.dataModel = { reported }
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { client.accountAssets(account, network = network) }
                }
                assertEquals("$origin/v1/node/capabilities", api.lastUrl)
            }
        }
    }

    @Test
    fun `an address of the network's other data model is refused before fetch`() {
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)
        val key = "8dea60946dd00558e61254c7aadeccabd1e39d5b9a12a45b678e22209f19426f"
        for ((network, other) in listOf(
            UniversalWalletRegistry.taira to IrohaDataModel.KEYED,
            UniversalWalletRegistry.nexus to IrohaDataModel.COMMITTED
        )) {
            val address = IrohaAddressCodec.encode(key, network.chainDiscriminant, other)
            assertThrows(IrohaAddressException::class.java) {
                runBlocking { client.accountAssets(address, network = network) }
            }
        }
        assertNull(api.lastUrl)
    }

    @Test
    fun `node capabilities are read from the field the node reports`() {
        val gson = com.google.gson.Gson()
        assertEquals(5, gson.fromJson("""{"data_model_version":5,"abi_version":1}""", IrohaNodeCapabilities::class.java).dataModelVersion)
        assertNull(gson.fromJson("""{"dataModelVersion":5}""", IrohaNodeCapabilities::class.java).dataModelVersion)
    }

    @Test
    fun `paged endpoints require complete routing and JSON before accepting a response`() = runBlocking {
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)
        val direct = api.routing
        val complete = direct.withCompleteFanout()
        api.routing = complete
        client.accountAssets(ACCOUNT)
        val invalid = listOf(
            direct.newBuilder().removeAll("x-iroha-route-lane-id").build(),
            direct.newBuilder().set("x-iroha-route-dataspace-id", "1").build(),
            direct.newBuilder().set("x-iroha-routed-by", "cache").build(),
            direct.newBuilder().set("Content-Type", "text/plain").build(),
            direct.newBuilder().add("x-iroha-route-lane-id", "0").build(),
            complete.newBuilder().set("x-iroha-fanout-routes-succeeded", "1").build(),
            complete.newBuilder().removeAll("x-iroha-fanout-routes-failed").build(),
            complete.newBuilder().set("x-iroha-fanout-routes-not-found", "1").build(),
            complete.newBuilder().set("x-iroha-fanout-routes-denied", "00").build(),
            complete.newBuilder().set("x-iroha-fanout-routes-unavailable", "1").build()
        )
        for (bad in invalid) {
            api.routing = bad
            assertAllPagesRejected(client)
        }
    }

    @Test
    fun `even a complete route must not publish a ranged or pending page`() {
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)
        val direct = api.routing
        for (headers in listOf(direct, direct.withCompleteFanout())) {
            api.routing = headers
            for (status in listOf(202, 206)) {
                api.pageStatus = status
                assertAllPagesRejected(client)
            }

            api.pageStatus = 200
            val ranged = headers.newBuilder().add("content-range", "bytes 0-99/200").build()
            for (invalid in listOf(
                ranged,
                headers.newBuilder().add("Content-Range", "").build(),
                ranged.newBuilder().add("Content-Range", "bytes 100-199/200").build()
            )) {
                api.routing = invalid
                assertAllPagesRejected(client)
            }
            api.routing = headers
            runBlocking { client.accountAssets(ACCOUNT) }
        }
    }

    private fun Headers.withCompleteFanout(): Headers = newBuilder()
        .add("x-iroha-fanout-routes-attempted", "2")
        .add("x-iroha-fanout-routes-succeeded", "2")
        .add("x-iroha-fanout-routes-failed", "0")
        .add("x-iroha-fanout-routes-denied", "0")
        .add("x-iroha-fanout-routes-unavailable", "0")
        .add("x-iroha-fanout-routes-not-found", "0")
        .build()

    private fun assertAllPagesRejected(client: IrohaToriiClient) {
        assertThrows(java.io.IOException::class.java) { runBlocking { client.account(ACCOUNT) } }
        assertThrows(java.io.IOException::class.java) { runBlocking { client.accounts() } }
        assertThrows(java.io.IOException::class.java) { runBlocking { client.accountAssets(ACCOUNT) } }
        assertThrows(java.io.IOException::class.java) { runBlocking { client.accountHistory(ACCOUNT) } }
        assertThrows(java.io.IOException::class.java) { runBlocking { client.assetDefinitions() } }
        assertThrows(java.io.IOException::class.java) { runBlocking { client.assetDefinitionsPage() } }
    }

    @Test
    fun `single account replies require an unambiguous account id and exact ownership`() {
        val gson = com.google.gson.Gson()
        fun decode(value: String) = gson.fromJson(value, IrohaAccountDetails::class.java).account
        val detail = decode("""{"account_id":"$ACCOUNT","primary_alias":"example","has_primary_alias":true}""")
        assertEquals(ACCOUNT, detail.id)
        assertEquals("example", detail.primaryAlias)
        assertEquals(true, detail.hasPrimaryAlias)
        for (bad in listOf(
            """{"id":"$ACCOUNT"}""",
            """{"account_id":"$ACCOUNT","id":"$ACCOUNT"}""",
            """{"account_id":"$ACCOUNT","account_id":"$ACCOUNT"}""",
            """{"account_id":true}""",
            """{"account_id":null}""",
            """{"account_id":"$ACCOUNT","primary_alias":1}""",
            """{"account_id":"$ACCOUNT","has_primary_alias":"true"}"""
        )) {
            assertThrows(com.google.gson.JsonParseException::class.java) { decode(bad) }
        }
        val api = FakeIrohaToriiApi()
        val client = RetrofitIrohaToriiClient(api)
        assertEquals(ACCOUNT, runBlocking { client.account(ACCOUNT) }.id)
        api.accountId = NEXUS_ACCOUNT
        assertThrows(java.io.IOException::class.java) { runBlocking { client.account(ACCOUNT) } }
    }

    private class FakeIrohaToriiApi : IrohaToriiApi {
        var accountId = ACCOUNT
        var pageStatus = 200
        var routing = Headers.Builder()
            .add("Content-Type", "application/json; charset=utf-8")
            .add("x-iroha-route-lane-id", "0")
            .add("x-iroha-route-dataspace-id", "0")
            .add("x-iroha-routed-by", "local")
            .build()
        var capabilities: IrohaAccountCapabilities? = null

        private fun <T> page(url: String, body: T): Response<T> {
            val raw = okhttp3.Response.Builder()
                .request(Request.Builder().url(url).build())
                .protocol(Protocol.HTTP_1_1)
                .code(pageStatus)
                .message("Test")
                .headers(routing)
                .build()
            return Response.success(body, raw)
        }

        override suspend fun accountCapabilities(url: String): IrohaAccountCapabilities {
            lastUrl = url
            val network = if (url.startsWith("https://taira.sora.org/")) UniversalWalletRegistry.taira else UniversalWalletRegistry.nexus
            return capabilities ?: IrohaAccountCapabilities(network.networkId, network.chainDiscriminant)
        }

        var dataModel: (String) -> Int? = { url ->
            (if (url.startsWith("https://taira.sora.org/")) UniversalWalletRegistry.taira else UniversalWalletRegistry.nexus).dataModel.version
        }

        override suspend fun nodeCapabilities(url: String): IrohaNodeCapabilities {
            lastUrl = url
            return IrohaNodeCapabilities(dataModel(url))
        }

        var lastUrl: String? = null
            private set
        var lastRequestBody: RequestBody? = null
            private set

        override suspend fun health(url: String): String {
            lastUrl = url
            return "ok"
        }

        override suspend fun accounts(url: String): Response<IrohaAccountListResponse> {
            lastUrl = url
            return page(url, IrohaAccountListResponse(
                items = listOf(IrohaAccountListItem(id = ACCOUNT))
            ))
        }

        override suspend fun account(url: String): Response<IrohaAccountDetails> {
            lastUrl = url
            return page(url, IrohaAccountDetails(IrohaAccountListItem(id = accountId)))
        }

        override suspend fun accountAssets(url: String): Response<IrohaAccountAssetListResponse> {
            lastUrl = url
            return page(url, IrohaAccountAssetListResponse(
                items = listOf(
                    IrohaAccountAssetListItem(
                        accountId = ACCOUNT,
                        asset = "xor#sora",
                        quantity = "1",
                        scope = "global"
                    )
                )
            ))
        }

        override suspend fun accountHistory(url: String): Response<IrohaAccountHistoryPage> {
            lastUrl = url
            return page(url, IrohaAccountHistoryPage())
        }

        override suspend fun assetDefinitions(url: String): Response<IrohaAssetDefinitionListResponse> {
            lastUrl = url
            return page(url, IrohaAssetDefinitionListResponse(
                items = emptyList()
            ))
        }

        override suspend fun transactionStatus(url: String): IrohaPipelineTransactionStatusResponse {
            lastUrl = url
            return IrohaPipelineTransactionStatusResponse(
                hash = HASH,
                status = IrohaPipelineTransactionStatus(kind = "committed"),
                scope = "global",
                resolvedFrom = "pipeline"
            )
        }

        override suspend fun submitTransaction(
            url: String,
            body: RequestBody
        ): IrohaTransactionSubmissionReceipt {
            lastUrl = url
            lastRequestBody = body
            return IrohaTransactionSubmissionReceipt(
                payload = IrohaTransactionSubmissionPayload(
                    txHash = HASH,
                    entrypointHash = HASH,
                    submittedAtMs = 1L,
                    submittedAtHeight = 1L
                )
            )
        }
    }

    private companion object {
        const val ACCOUNT = "testQﾌｹﾛ3ﾁwMﾘJPTﾉyk5ﾗDﾅｴxｳW9RﾐdEDjZyﾇ3ｼﾘﾂLfbﾘijｺcxyヱr8Sc8ﾖnjujf4KGWM1"
        const val ENCODED_ACCOUNT =
            "testQ%EF%BE%8C%EF%BD%B9%EF%BE%9B3%EF%BE%81wM%EF%BE%98JPT%EF%BE%89yk5%EF%BE%97D%EF%BE%85%EF%BD%B4x%EF%BD%B3W9R%EF%BE%90dEDjZy%EF%BE%873%EF%BD%BC%EF%BE%98%EF%BE%82Lfb%EF%BE%98ij%EF%BD%BAcxy%E3%83%B1r8Sc8%EF%BE%96njujf4KGWM1"
        const val NEXUS_ACCOUNT = "sorauﾛ1Pcﾅ2ﾗtﾉaﾘLﾕｽ2MヱﾐﾎｳﾓヱｷﾆｲMﾒSﾏｱヱｷJヱFmJﾇMs6YN687Y"
        const val ENCODED_NEXUS_ACCOUNT = "sorau%EF%BE%9B1Pc%EF%BE%852%EF%BE%97t%EF%BE%89a%EF%BE%98L%EF%BE%95%EF%BD%BD2M%E3%83%B1%EF%BE%90%EF%BE%8E%EF%BD%B3%EF%BE%93%E3%83%B1%EF%BD%B7%EF%BE%86%EF%BD%B2M%EF%BE%92S%EF%BE%8F%EF%BD%B1%E3%83%B1%EF%BD%B7J%E3%83%B1FmJ%EF%BE%87Ms6YN687Y"
        val HASH = "a".repeat(64)
    }
}
