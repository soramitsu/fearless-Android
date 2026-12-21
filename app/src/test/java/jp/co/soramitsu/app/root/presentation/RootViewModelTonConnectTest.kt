package jp.co.soramitsu.app.root.presentation

import jp.co.soramitsu.irohaconnect.impl.domain.IrohaConnectService
import jp.co.soramitsu.irohaconnect.impl.domain.IrohaConnectSnapshot
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.testshared.submission.submissionMessages
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.ViewModelStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import jp.co.soramitsu.androidfoundation.testing.MainCoroutineRule
import jp.co.soramitsu.app.root.domain.AppInitializer
import jp.co.soramitsu.app.root.domain.InitializationStep
import jp.co.soramitsu.app.root.domain.InitializeResult
import jp.co.soramitsu.core.runtime.ChainConnection
import jp.co.soramitsu.coredb.model.ConnectionSource
import jp.co.soramitsu.tonconnect.api.domain.TonConnectInteractor
import jp.co.soramitsu.tonconnect.api.model.BridgeError
import jp.co.soramitsu.tonconnect.api.model.BridgeEvent
import jp.co.soramitsu.tonconnect.api.model.BridgeMethod
import jp.co.soramitsu.tonconnect.api.model.TonConnectSignRequest
import jp.co.soramitsu.tonconnect.api.model.TonDappConnection
import jp.co.soramitsu.walletconnect.impl.presentation.WCDelegate
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.SubmissionMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootViewModelTonConnectTest {
    @get:Rule val instantTasks = InstantTaskExecutorRule()
    @get:Rule val main = MainCoroutineRule(UnconfinedTestDispatcher())
    private val store = ViewModelStore()
    private val initializer = mockk<AppInitializer>()
    private val router = mockk<RootRouter>(relaxed = true)
    private val ton = mockk<TonConnectInteractor>(relaxed = true)

    @Before fun setUp() {
        WalletSessionLock.unlock()
        mockkObject(WCDelegate)
        every { WCDelegate.registerDelegatesIfReady() } returns Result.success(Unit)
        every { WCDelegate.refreshConnections() } returns Unit
        coEvery { initializer.invoke(InitializationStep.All) } returns InitializeResult.Success
        every { ton.eventsFlow() } returns flowOf(EVENT)
    }

    @After fun tearDown() {
        WalletSessionLock.lock()
        store.clear()
        unmockkObject(WCDelegate)
    }

    @Test fun `a request that fails validation is answered with its error and never shown`() {
        coEvery { ton.prepareSignRequest(EVENT.message.params, WALLET_ID) } throws BridgeError.Exception(BridgeError.BAD_REQUEST)

        model()

        coVerify(exactly = 1) { ton.respondDappError(EVENT, BridgeError.BAD_REQUEST) }
        coVerify(exactly = 0) { router.openTonSignRequestWithResult(any(), any(), any()) }
        coVerify(exactly = 0) { ton.sendBlockchainMessage(any(), any()) }
    }

    @Test fun `a valid request is shown for the connection wallet and broadcast once approved`() {
        coEvery { ton.prepareSignRequest(EVENT.message.params, WALLET_ID) } returns SIGN_REQUEST
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } returns Result.success("boc" to "hash")

        model()

        coVerify(exactly = 1) {
            router.openTonSignRequestWithResult(match { it.metaId == WALLET_ID }, BridgeMethod.SEND_TRANSACTION.title, SIGN_REQUEST)
        }
        coVerify(exactly = 1) { ton.sendBlockchainMessage(any(), "boc") }
        coVerify(exactly = 1) { ton.sendDappMessage(EVENT, "boc") }
        coVerify(exactly = 0) { ton.respondDappError(any(), any()) }
    }

    @Test fun `an earlier message of the wallet that went through is shown and the dApp only gets an error`() {
        val hash = "0x" + "ab".repeat(32)
        coEvery { ton.prepareSignRequest(EVENT.message.params, WALLET_ID) } returns SIGN_REQUEST
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } returns Result.success("boc" to "hash")
        coEvery { ton.sendBlockchainMessage(any(), any()) } throws PriorSendWentThrough(hash)

        val model = model()

        coVerify(exactly = 0) { ton.sendDappMessage(any(), any()) }
        assertTrue(runBlocking { UserScreen.tellsOutcome(model.messageLiveData.value?.peekContent(), hash) })
    }

    @Test fun `a message that was sent is reported although the dApp could not be told`() {
        coEvery { ton.prepareSignRequest(EVENT.message.params, WALLET_ID) } returns SIGN_REQUEST
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } returns Result.success("boc" to "hash")
        coEvery { ton.sendDappMessage(any(), any()) } throws IllegalStateException("bridge")

        val model = model()

        assertEquals("hash", (model.messageLiveData.value as SubmissionMessage).transactionHash)
        verify(exactly = 0) { router.openOperationSuccess(any(), any(), any(), any()) }
    }

    @Test fun `a declined request is answered with an error and not broadcast`() {
        coEvery { ton.prepareSignRequest(EVENT.message.params, WALLET_ID) } returns SIGN_REQUEST
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } returns Result.failure(IllegalStateException("User declined request"))

        model()

        coVerify(exactly = 1) { ton.respondDappError(EVENT, BridgeError.UNKNOWN) }
        coVerify(exactly = 0) { ton.sendBlockchainMessage(any(), any()) }
    }

    @Test fun `a request that arrives while the wallet is locked waits for the PIN`() {
        coEvery { ton.prepareSignRequest(EVENT.message.params, WALLET_ID) } returns SIGN_REQUEST
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } returns Result.success("boc" to "hash")
        WalletSessionLock.lock()

        model()

        coVerify(exactly = 0) { ton.prepareSignRequest(any(), any()) }
        coVerify(exactly = 0) { router.openTonSignRequestWithResult(any(), any(), any()) }

        WalletSessionLock.unlock()

        coVerify(exactly = 1) {
            router.openTonSignRequestWithResult(match { it.metaId == WALLET_ID }, BridgeMethod.SEND_TRANSACTION.title, SIGN_REQUEST)
        }
    }

    @Test fun `a request that arrives during unlock waits until the PIN screen has been replaced`() {
        coEvery { ton.prepareSignRequest(EVENT.message.params, WALLET_ID) } returns SIGN_REQUEST
        coEvery { router.openTonSignRequestWithResult(any(), any(), any()) } returns Result.success("boc" to "hash")
        // Unlocking resumes the handler while the PIN screen is still shown; the request screens open only after it.
        val pinScreenReplaced = CompletableDeferred<Unit>()
        coEvery { router.awaitDappRoutes() } coAnswers { pinScreenReplaced.await() }

        model()

        coVerify(exactly = 0) { router.openTonSignRequestWithResult(any(), any(), any()) }

        pinScreenReplaced.complete(Unit)

        coVerify(exactly = 1) {
            router.openTonSignRequestWithResult(match { it.metaId == WALLET_ID }, BridgeMethod.SEND_TRANSACTION.title, SIGN_REQUEST)
        }
    }

    private fun model() = RootViewModel(initializer, mockk(relaxed = true), router,
        MutableStateFlow(ChainConnection.ExternalRequirement.FORBIDDEN), submissionMessages(), ton,
        mockk<IrohaConnectService>(relaxed = true) { every { snapshot } returns MutableStateFlow(IrohaConnectSnapshot()) })
        .also { store.put("root", it) }

    private companion object {
        const val WALLET_ID = 2L
        val EVENT = BridgeEvent(
            eventId = 1_700_000_000_000_001L,
            message = BridgeEvent.Message(BridgeMethod.SEND_TRANSACTION, listOf("{\"messages\":[]}"), id = 5),
            connection = TonDappConnection(
                metaId = WALLET_ID,
                clientId = "c".repeat(64),
                name = "App",
                icon = "https://app.example.com/icon.png",
                url = "https://app.example.com",
                source = ConnectionSource.QR
            )
        )
        val SIGN_REQUEST = TonConnectSignRequest(null, null, emptyList(), null)
    }
}
