package jp.co.soramitsu.tonconnect.impl.presentation.dappscreen

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.SavedStateHandle
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.SubmissionMessage
import jp.co.soramitsu.coredb.model.ConnectionSource
import jp.co.soramitsu.coredb.model.TonConnectionLocal
import jp.co.soramitsu.testshared.submission.ExtrinsicNode
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.testshared.submission.submissionMessages
import jp.co.soramitsu.tonconnect.api.domain.TonConnectInteractor
import jp.co.soramitsu.tonconnect.api.domain.TonConnectRouter
import jp.co.soramitsu.tonconnect.api.model.AppEntity
import jp.co.soramitsu.tonconnect.api.model.BridgeError
import jp.co.soramitsu.tonconnect.api.model.ConnectRequest
import jp.co.soramitsu.tonconnect.api.model.DappModel
import jp.co.soramitsu.tonconnect.api.model.JsonBuilder
import jp.co.soramitsu.tonconnect.api.model.TonConnectSignRequest
import jp.co.soramitsu.tonconnect.api.model.TonConnectionIdentity
import jp.co.soramitsu.tonconnect.api.model.TonDappConnection
import jp.co.soramitsu.tonconnect.api.model.TonSwapTestnet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DappScreenOperationsTest {
    @get:Rule val instantTasks = InstantTaskExecutorRule()

    private val dispatcher = StandardTestDispatcher()
    private val page = "https://dapp.example/swap"
    private val app = AppEntity("https://dapp.example", "Swap", "icon", null, null)
    private val connection = TonConnectionLocal(7, "client", "Swap", "icon", app.url, ConnectionSource.WEB)
    private val request = ConnectRequest("https://dapp.example/manifest.json", listOf(ConnectRequest.Item.TonAddress))
    private val signRequest = TonConnectSignRequest(null, null, emptyList(), null)
    private val signed = JSONObject().put("event", "connect")
    private val interactor = mockk<TonConnectInteractor>(relaxed = true) {
        coEvery { readManifest(request.manifestUrl) } returns app
        coEvery { getConnection(page, ConnectionSource.WEB) } returns connection
        coEvery { getConnection(TonConnectionIdentity(connection)) } returns connection
        coEvery { respondDappConnectRequest(null, request, signed, app) } returns TonDappConnection(connection)
        coEvery { prepareSignRequest(listOf("{}"), 7) } returns signRequest
    }
    private val accounts = mockk<AccountInteractor> {
        coEvery { getMetaAccount(7) } returns mockk { every { tonPublicKey } returns ByteArray(32) { 1 } }
    }
    private val router = mockk<TonConnectRouter>(relaxed = true) {
        coEvery { openTonConnectionAndWaitForResult(app, null) } returns signed
        coEvery { openTonSignRequestWithResult(any(), "sendTransaction", signRequest) } returns Result.success("boc" to "hash")
    }
    private lateinit var model: DappScreenViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val state = SavedStateHandle(mapOf(DappScreenFragment.PAYLOAD_DAPP_KEY to DappModel(TonDappConnection(connection))))
        model = DappScreenViewModel(interactor, accounts, router, state, submissionMessages())
    }

    @After
    fun tearDown() {
        model.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun onlyApprovedRequestsEnterReviewAndBroadcastRunsAfterItCloses() = runTest(dispatcher) {
        val events = mutableListOf<String>()
        coEvery { router.openTonConnectionAndWaitForResult(app, null) } coAnswers {
            events += "connect"
            signed
        }
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } coAnswers {
            events += "sign"
            Result.success("boc" to "hash")
        }
        coEvery { interactor.sendBlockchainMessage(any(), any()) } coAnswers {
            events += "broadcast"
            Unit
        }
        model.connect(1, request, page) { error("bad version") }
        model.send(JSONArray(), page) { error("empty request") }
        model.connect(2, request, page) { present ->
            events += "enter"
            present().also { events += "leave" }
        }
        model.send(message(), page) { present ->
            events += "enter"
            present().also { events += "leave" }
        }
        assertEquals(listOf("enter", "connect", "leave", "enter", "sign", "leave", "broadcast"), events)
    }

    @Test
    fun successfulConnectBindsTheReturnedWalletAndReturnsApproval() = runTest(dispatcher) {
        assertSame(signed, model.connect(2, request, page))
        assertEquals(TonConnectionIdentity(connection), model.sessionConnection)
        coVerify { interactor.respondDappConnectRequest(null, request, signed, app) }
    }

    @Test
    fun rejectedConnectReturnsProtocolErrorWithoutOpeningApproval() = runTest(dispatcher) {
        val response = model.connect(1, request, page)
        assertEquals("connect_error", response.getString("event"))
        assertEquals(BridgeError.BAD_REQUEST.code, response.getJSONObject("payload").getInt("code"))
        coVerify(exactly = 0) { router.openTonConnectionAndWaitForResult(any(), any()) }
    }

    @Test
    fun failedPersistenceClosesApprovalAndPropagatesItsCause() = runTest(dispatcher) {
        coEvery { interactor.respondDappConnectRequest(null, request, signed, app) } throws IllegalArgumentException("storage")
        val result = runCatching { model.connect(2, request, page) }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals("storage", result.exceptionOrNull()?.cause?.message)
        assertNull(model.sessionConnection)
        verify { router.back() }
    }

    @Test
    fun emptyBatchAndUnsupportedMethodHaveDistinctProtocolErrors() = runTest(dispatcher) {
        assertError(model.send(JSONArray(), page), BridgeError.BAD_REQUEST, 0)
        assertError(model.send(message("unknown"), page), BridgeError.METHOD_NOT_SUPPORTED)
    }

    @Test
    fun signedTransactionResponseContainsRequestIdAndBroadcastBoc() = runTest(dispatcher) {
        val response = model.send(message(), page)
        assertEquals(42L, response.getLong("id"))
        assertEquals("boc", response.getString("result"))
        coVerify { interactor.sendBlockchainMessage(any(), "boc") }
        assertEquals("hash", (model.messageLiveData.value as SubmissionMessage).transactionHash)
    }

    @Test
    fun anEarlierMessageOfTheWalletIsReportedToTheUserAndNotToThePage() = runTest(dispatcher) {
        val hash = "0x" + "ab".repeat(32)
        coEvery { interactor.sendBlockchainMessage(any(), any()) } throws PriorSendWentThrough(hash)

        assertError(model.send(message(), page), BridgeError.UNKNOWN)

        val shown = model.messageLiveData.value?.peekContent()
        assertEquals(ExtrinsicNode.wentThrough(hash), shown)
        assertTrue(UserScreen.tellsOutcome(shown, hash))
    }

    @Test
    fun failedSignatureAndBroadcastBecomeUnknownErrors() = runTest(dispatcher) {
        coEvery {
            router.openTonSignRequestWithResult(any(), any(), any())
        } returns Result.failure(IllegalStateException("sign"))
        assertError(model.send(message(), page), BridgeError.UNKNOWN)
        coVerify(exactly = 0) { interactor.sendBlockchainMessage(any(), any()) }
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } returns Result.success("boc" to "hash")
        coEvery { interactor.sendBlockchainMessage(any(), any()) } throws IllegalStateException("offline")
        assertError(model.send(message(), page), BridgeError.UNKNOWN)
    }

    @Test
    fun aNodeFailureNamingItsAddressKeyOrAFileIsOnlyAnUnknownErrorToThePage() = runTest(dispatcher) {
        val leak = IllegalStateException("https://node.private.example/key/s3cr3t (10.1.2.3) /data/user/0/wallet.db")
        val replies = mutableListOf<JSONObject>()
        coEvery { interactor.sendBlockchainMessage(any(), any()) } throws leak
        replies += model.send(message(), page)
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } returns Result.failure(leak)
        replies += model.send(message(), page)
        coEvery { interactor.prepareSignRequest(any(), any()) } throws leak
        replies += model.send(message(), page)

        replies.forEach { reply ->
            assertEquals(JsonBuilder.responseError(42, BridgeError.UNKNOWN).toString(), reply.toString())
        }
    }

    @Test
    fun approvalCancellationAndValidationFailuresRetainTheirErrorCodes() = runTest(dispatcher) {
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } throws CancellationException("cancel")
        assertError(model.send(message(), page), BridgeError.USER_DECLINED_TRANSACTION)
        coEvery { interactor.prepareSignRequest(any(), any()) } throws BridgeError.Exception(BridgeError.BAD_REQUEST)
        assertError(model.send(message(), page), BridgeError.BAD_REQUEST)
        coEvery { interactor.prepareSignRequest(any(), any()) } throws IllegalStateException("unexpected")
        assertError(model.send(message(), page), BridgeError.UNKNOWN)
    }

    @Test
    fun tonSwapRejectsStaleMainnetAndRestoresOnlyTestnetForAnApprovedSwap() = runTest(dispatcher) {
        model.cancel()
        val state = SavedStateHandle(mapOf(DappScreenFragment.PAYLOAD_DAPP_KEY to TonSwapTestnet.dapp))
        model = DappScreenViewModel(interactor, accounts, router, state, submissionMessages())
        val swapPage = "https://test.tonswap.org/swap/t3/usdt"
        val stale = connection.copy(url = "https://test.tonswap.org/")
        coEvery { interactor.getConnection(swapPage, ConnectionSource.WEB_TESTNET) } returns stale
        assertEquals("connect_error", model.restoreConnection(swapPage).getString("event"))
        assertError(model.send(message(), swapPage), BridgeError.UNKNOWN_APP)
        coVerify(exactly = 0) { router.openTonSignRequestWithResult(any(), any(), any()) }
        coVerify(exactly = 0) { interactor.sendBlockchainMessage(any(), any()) }

        val test = stale.copy(source = ConnectionSource.WEB_TESTNET)
        coEvery { interactor.getConnection(swapPage, ConnectionSource.WEB_TESTNET) } returns test
        coEvery { interactor.getConnection(TonConnectionIdentity(test)) } returns test
        coEvery { interactor.prepareSignRequest(listOf("{}"), 7, true) } returns signRequest
        val response = model.restoreConnection(swapPage)
        assertEquals("-3", response.getJSONObject("payload").getJSONArray("items").getJSONObject(0).getString("network"))
        assertEquals("boc", model.send(message(), swapPage).getString("result"))
        coVerify(exactly = 1) { router.openTonSignRequestWithResult(DappModel(TonDappConnection(test)), "sendTransaction", signRequest) }
        coVerify(exactly = 1) { interactor.getChain(true) }
        coVerify(exactly = 0) { interactor.getChain(false) }
        coVerify(exactly = 0) { interactor.getConnection(swapPage, ConnectionSource.WEB) }
    }

    @Test
    fun restoreAndSendUseTheBrowserSessionsApprovedTestnet() = runTest(dispatcher) {
        val test = connection.copy(source = ConnectionSource.WEB_TESTNET)
        model.sessionConnection = TonConnectionIdentity(test)
        coEvery { interactor.getConnection(TonConnectionIdentity(test)) } returns test
        coEvery { interactor.prepareSignRequest(listOf("{}"), 7, true) } returns signRequest
        val response = model.restoreConnection(page)
        val item = response.getJSONObject("payload").getJSONArray("items").getJSONObject(0)
        assertEquals("-3", item.getString("network"))
        assertEquals("boc", model.send(message(), page).getString("result"))
        coVerify(exactly = 1) { interactor.getChain(true) }
        coVerify(exactly = 0) { interactor.getChain(false) }
    }

    @Test
    fun restorationUsesBoundWalletAndDisconnectDeletesThatIdentity() = runTest(dispatcher) {
        val response = model.restoreConnection(page)
        assertEquals("connect", response.getString("event"))
        val item = response.getJSONObject("payload").getJSONArray("items").getJSONObject(0)
        assertEquals("01".repeat(32), item.getString("publicKey"))
        assertEquals(TonConnectionIdentity(connection), model.sessionConnection)
        model.disconnect(page)
        runCurrent()
        assertNull(model.sessionConnection)
        coVerify { interactor.disconnect(TonConnectionIdentity(connection)) }
    }

    @Test
    fun untrustedPageCannotRestoreOrDisconnect() = runTest(dispatcher) {
        val response = model.restoreConnection("https://evil.example")
        assertEquals(BridgeError.UNKNOWN_APP.code, response.getJSONObject("payload").getInt("code"))
        model.disconnect("https://evil.example")
        runCurrent()
        coVerify(exactly = 0) { interactor.disconnect(any()) }
    }

    private fun message(method: String = "sendTransaction") =
        JSONArray().put(JSONObject().put("method", method).put("params", JSONArray().put("{}")).put("id", "42"))

    private fun assertError(
        response: JSONObject,
        error: BridgeError,
        id: Long = 42
    ) {
        assertEquals(id, response.getLong("id"))
        assertEquals(error.code, response.getJSONObject("error").getInt("code"))
        assertEquals(error.message, response.getJSONObject("error").getString("message"))
    }
}
