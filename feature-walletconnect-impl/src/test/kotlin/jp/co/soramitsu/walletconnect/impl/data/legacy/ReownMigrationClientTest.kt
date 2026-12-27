package jp.co.soramitsu.walletconnect.impl.data.legacy

import co.jp.soramitsu.walletconnect.model.WalletConnectEvent
import co.jp.soramitsu.walletconnect.model.WalletConnectMetadata
import jp.co.soramitsu.walletconnect.impl.data.legacy.LegacyFixtures.section
import jp.co.soramitsu.walletconnect.impl.protocol.WalletConnectClient
import jp.co.soramitsu.walletconnect.impl.protocol.WalletConnectClientConfig
import jp.co.soramitsu.walletconnect.impl.protocol.WcClientIdentity
import jp.co.soramitsu.walletconnect.impl.protocol.WcErrors
import jp.co.soramitsu.walletconnect.impl.protocol.WcJsonRpc
import jp.co.soramitsu.walletconnect.impl.protocol.WcMemoryStorage
import jp.co.soramitsu.walletconnect.impl.protocol.WcMethods
import jp.co.soramitsu.walletconnect.impl.protocol.WcTestAttestor
import jp.co.soramitsu.walletconnect.impl.protocol.WcTestClock
import jp.co.soramitsu.walletconnect.impl.protocol.WcTestDapp
import jp.co.soramitsu.walletconnect.impl.protocol.WcTestRelay
import jp.co.soramitsu.walletconnect.impl.protocol.eventually
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The upgrade end to end, in process: what the Reown SDK stored (real SQLCipher fixtures) is imported,
 * and the in-repo client uses the same topics and keys. Ambiguous grants require a fresh approval
 * on a new connection before any signing request may reach review.
 */
class ReownMigrationClientTest {
    private val reown = section("reown")
    private val now = reown["now"].asLong
    private val sessions = reown.getAsJsonArray("sessions").map { it.asJsonObject }.associateBy { it["name"].asString }
    private val relay = WcTestRelay()
    private val clock = WcTestClock(millis = now * 1000)
    private val storage = WcMemoryStorage()
    private val scopes = mutableListOf<CoroutineScope>()
    private val events = CopyOnWriteArrayList<WalletConnectEvent>()

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    @Test
    fun `a migrated merged session refuses even the requested signing method before review`() {
        val client = migratedClient()
        val topic = topic("alpha")
        val dapp = WcTestDapp(relay, clock)

        eventually { topic in relay.subscriptions }
        val requestId = 1_794_000_000_999_001L
        dapp.send(topic, symKey("alpha"), personalSign(requestId))
        eventually {
            dapp.all(topic, symKey("alpha")).filterIsInstance<WcJsonRpc.Error>().any {
                it.id == requestId && it.code == WcErrors.UNAUTHORIZED_METHOD
            }
        }
        assertTrue(requireNotNull(client.session(topic)).requiresReconnect)
        assertTrue(client.pendingRequests(topic).isEmpty())
        assertTrue(events.none { it is WalletConnectEvent.SessionRequest })
        runBlocking { client.disconnect(topic) }
        assertTrue(client.session(topic) == null)
    }

    @Test
    fun `every live session is listed again, with its dApp, and its topic is watched`() {
        val client = migratedClient()

        eventually { client.sessions.value.size == 3 }
        val listed = client.sessions.value.associateBy { it.topic }
        assertEquals(setOf("alpha", "beta", "unsettled").map(::topic).toSet(), listed.keys)
        assertEquals("Alpha Swap", listed.getValue(topic("alpha")).metaData!!.name)
        eventually { dappTopics().all { it in relay.subscriptions } }
    }

    @Test
    fun `a session that expired while the app was off is reported when the client starts`() {
        val client = migratedClient()

        eventually { events.any { event -> event is WalletConnectEvent.SessionDeleted && event.topic == topic("expired") } }
        assertTrue(client.session(topic("expired")) == null)
        assertTrue(topic("expired") !in relay.subscriptions)
    }

    @Test
    fun `the client signs in to the relay with the identity the SDK used`() {
        migratedClient()

        eventually { relay.urls.isNotEmpty() }
        val jwt = URI(relay.urls.first()).query.split("&").first { it.startsWith("auth=") }.removePrefix("auth=")
        val claims = Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(jwt.split(".")[1]))).jsonObject
        val expected = WcClientIdentity(reown["identitySeed"].asString.hexToBytes()).clientId
        assertEquals(expected, claims["iss"]!!.jsonPrimitive.content)
    }

    private fun dappTopics(): List<String> = listOf("alpha", "beta").map(::topic)

    private fun topic(name: String): String = sessions.getValue(name)["topic"].asString

    private fun symKey(name: String): ByteArray = sessions.getValue(name)["sym"].asString.hexToBytes()

    private fun personalSign(id: Long) = WcJsonRpc.Request(
        id,
        WcMethods.SESSION_REQUEST,
        buildJsonObject {
            put(
                "request",
                buildJsonObject {
                    put("method", "personal_sign")
                    put("params", WcTestDapp.paramsOf("""["0x68656c6c6f","0x0000000000000000000000000000000000000001"]"""))
                }
            )
            put("chainId", "eip155:1")
        }
    )

    private fun migratedClient(): WalletConnectClient {
        val imported = runBlocking {
            ReownSessionImporter(ReownFixtureSource(), MemoryImportAttempts(), nowSeconds = { now }).importInto(storage)
        }
        check(imported is ReownImportResult.Imported) { "import failed: $imported" }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        return WalletConnectClient(
            storage = storage,
            transport = relay,
            verifyKeySource = { WcTestAttestor().publicKey },
            config = WalletConnectClientConfig(
                projectId = "0123456789abcdef0123456789abcdef",
                packageName = "jp.co.soramitsu.fearless",
                metadata = WalletConnectMetadata("Fearless wallet", "Defi wallet", "https://fearlesswallet.io", emptyList()),
                supportedMethods = setOf("personal_sign", "eth_sendTransaction", "eth_signTypedData_v4"),
                userAgent = "wc-2/test"
            ),
            clock = clock,
            scope = scope,
            relayUrls = listOf("wss://relay.test")
        ).also { client ->
            // Subscribed before start(): the client's events have no replay, so a listener that subscribes
            // later misses what start() reports, such as a session that expired while the app was off.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { events += it } }
            client.start()
        }
    }
}
