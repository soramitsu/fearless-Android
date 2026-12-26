package jp.co.soramitsu.core.extrinsic

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.neovisionaries.ws.client.GuardedWriteCallback
import com.neovisionaries.ws.client.GuardedWriteHandle
import com.neovisionaries.ws.client.WebSocket
import com.neovisionaries.ws.client.WebSocketFactory
import com.neovisionaries.ws.client.WebSocketListener
import com.neovisionaries.ws.client.WebSocketState
import com.neovisionaries.ws.client.WebSocketWriteGuard
import java.math.BigInteger
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import jp.co.soramitsu.core.extrinsic.keypair_provider.GuardedKeypairProvider
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.models.IChain
import jp.co.soramitsu.core.rpc.RpcCalls
import jp.co.soramitsu.core.runtime.ChainConnection
import jp.co.soramitsu.core.runtime.IChainRegistry
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.ExtrinsicBuilder
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.PreparedExtrinsic
import jp.co.soramitsu.fearless_utils.wsrpc.SocketService
import jp.co.soramitsu.fearless_utils.wsrpc.recovery.Reconnector
import jp.co.soramitsu.fearless_utils.wsrpc.request.RequestExecutor
import jp.co.soramitsu.fearless_utils.wsrpc.response.RpcResponse
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * The connection drops after an extrinsic was written and before its reply. It was replayed once the socket reconnected:
 * the node refused the second copy, and an operation that went through was shown as a failure. It is now written once
 * and ends as unanswered; the real [SocketService] and [RpcCalls] run over a fake transport.
 */
class SubmissionReconnectTest {

    @Test
    fun `an extrinsic is not written again when the socket reconnects before the reply`() = runBlocking<Unit> {
        val transport = Transport()
        transport.connect()
        val pending = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            transport.service().submitExtrinsic(transport.chain, ByteArray(32)) {}
        }
        assertEquals(listOf(SIGNED), transport.written)

        transport.reconnect()

        assertEquals("extrinsics written to the node", listOf(SIGNED), transport.written)
        assertTrue(pending.await().isFailure)
    }

    @Test
    fun `an answered extrinsic is sent once and returns its hash`() = runBlocking<Unit> {
        val transport = Transport()
        transport.connect()
        val pending = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            transport.service().submitExtrinsic(transport.chain, ByteArray(32)) {}
        }
        assertFalse(pending.isCompleted)

        transport.reply(HASH)

        assertEquals(HASH, pending.await().getOrThrow())
        assertEquals(listOf(SIGNED), transport.written)
    }

    private class Transport {
        val written = mutableListOf<String>()
        val chain = mock<IChain> { on { id } doReturn CHAIN }
        private var lastRequest = 0
        private lateinit var listener: WebSocketListener
        private val webSocket = mock<WebSocket>()
        private val factory = mock<WebSocketFactory> { on { createSocket(any<String>()) } doReturn webSocket }
        private val socket = SocketService(Gson(), mock(), factory, mock<Reconnector>(), RequestExecutor(DirectExecutor))
        private val registry = mock<IChainRegistry> {
            val connection = mock<ChainConnection> { on { socketService } doReturn socket }
            on { getConnection(CHAIN) } doReturn connection
        }

        init {
            whenever(webSocket.addListener(any())).thenAnswer { listener = it.getArgument(0); webSocket }
            whenever(webSocket.sendText(any())).thenAnswer { write(it.getArgument(0)); webSocket }
            whenever(webSocket.sendTextGuarded(any(), any(), any<GuardedWriteCallback>())).thenAnswer { call ->
                call.getArgument<WebSocketWriteGuard>(1).writeIfAuthorized { write(call.getArgument(0)) }
                mock<GuardedWriteHandle>()
            }
        }

        private fun write(request: String) {
            val json = JsonParser.parseString(request).asJsonObject
            lastRequest = json.get("id").asInt
            written += json.getAsJsonArray("params").map { it.asString }
        }

        fun connect() {
            socket.start("wss://node.test")
            listener.onConnected(webSocket, mutableMapOf())
        }

        fun reconnect() {
            listener.onStateChanged(webSocket, WebSocketState.CLOSED)
            socket.switchUrl("wss://node.test")
            listener.onConnected(webSocket, mutableMapOf())
        }

        fun reply(result: String) =
            listener.onTextMessage(webSocket, Gson().toJson(RpcResponse("2.0", result, lastRequest, null)))

        suspend fun service(): ExtrinsicService {
            val prepared = mock<PreparedExtrinsic> {
                on { intentBytes() } doReturn byteArrayOf(9)
                on { sign(any(), any()) } doReturn SIGNED
            }
            val builder = mock<ExtrinsicBuilder> {
                on { prepareSigning(any()) } doReturn prepared
                on { build(any()) } doReturn SIGNED
            }
            // Both the authorized builder and, on older sources, the plain one.
            val builders = mock<ExtrinsicBuilderFactory>(defaultAnswer = { call ->
                if (call.method.name.startsWith("createForAuthorizedSubmit")) {
                    AuthorizedExtrinsicBuilder(builder, ExtrinsicValidity(BigInteger.TEN, 64), BigInteger.ONE)
                } else {
                    builder
                }
            })
            val keys = mock<GuardedKeypairProvider>()
            whenever(keys.getAuthorizedKeypairFor(any(), any(), any(), any())).thenReturn(BaseKeypair(ByteArray(32), ByteArray(32)))
            return testExtrinsicService(RpcCalls(registry), keys, builders)
        }
    }

    private object DirectExecutor : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() = Unit
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private companion object {
        val CHAIN = "91".repeat(32)
        const val SIGNED = "0x04010203"
        val HASH = SIGNED.fromHex().blake2b256().toHexString(withPrefix = true)
    }
}
