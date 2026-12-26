package jp.co.soramitsu.tonconnect.impl.presentation.tonconnectiondetails

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.SavedStateHandle
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.feature_tonconnect_impl.R
import jp.co.soramitsu.tonconnect.api.domain.TonConnectInteractor
import jp.co.soramitsu.tonconnect.api.domain.TonConnectRouter
import jp.co.soramitsu.tonconnect.api.model.AppEntity
import jp.co.soramitsu.tonconnect.api.model.JsonBuilder
import jp.co.soramitsu.tonconnect.impl.presentation.featureToggleStore
import jp.co.soramitsu.tonconnect.impl.presentation.pauseTonSigning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A connection that asks for `ton_proof` needs a signature, so the TON dApp signing switch covers it. */
@OptIn(ExperimentalCoroutinesApi::class)
class TonConnectionProofPauseTest {
    @get:Rule val instantTask = InstantTaskExecutorRule()
    private val dispatcher = StandardTestDispatcher()
    private val accountInteractor = mockk<AccountInteractor> {
        every { lightMetaAccountsFlow() } returns flowOf(emptyList())
    }
    private val interactor = mockk<TonConnectInteractor>()
    private val router = mockk<TonConnectRouter>(relaxed = true)
    private val resources = mockk<ResourceManager> {
        every { getString(any()) } answers { "text-${firstArg<Int>()}" }
    }
    private val repository = mockk<AccountRepository>()
    private val featureToggles = featureToggleStore()
    private val app = AppEntity("https://app.example", "Dapp", "https://app.example/icon.png", null, null)
    private val viewModels = mutableListOf<TonConnectionDetailsViewModel>()

    @Before
    fun setup() {
        WalletSessionLock.unlock()
        Dispatchers.setMain(dispatcher)
        coEvery { interactor.getChain() } returns mockk(relaxed = true)
        coEvery { interactor.requestProof(any(), any(), any()) } returns mockk()
        coEvery { repository.getSelectedLightMetaAccount() } returns mockk { every { id } returns 7L }
        coEvery { repository.getMetaAccount(7L) } returns mockk(relaxed = true) {
            every { tonPublicKey } returns ByteArray(32) { 1 }
        }
        // The plain JVM has no org.json; the reply's content is not what these tests check.
        mockkObject(JsonBuilder)
        every { JsonBuilder.connectEventSuccess(any(), any(), any()) } returns mockk<JSONObject> {
            every { this@mockk.toString() } returns "connected"
        }
    }

    @After
    fun tearDown() {
        WalletSessionLock.lock()
        viewModels.forEach { it.coroutineContext.cancel() }
        unmockkObject(JsonBuilder)
        Dispatchers.resetMain()
    }

    @Test
    fun proofIsSignedWhenTonSigningIsNotPaused() = runTest(dispatcher) {
        val vm = create(proofPayload = "payload")
        runCurrent()
        vm.onApproveClick()
        runCurrent()
        assertNull(vm.errorDialogStateLiveData.value)
        coVerify(exactly = 1) { interactor.requestProof(7L, app, "payload") }
        verify { router.backWithResult(TonConnectionDetailsFragment.TON_CONNECT_RESULT_KEY to "connected") }
    }

    @Test
    fun testnetChoiceIsSharedByProofAndConnectReply() = runTest(dispatcher) {
        // The wallet list is built on a background thread and can arrive late, as it does on a busy device.
        every { accountInteractor.lightMetaAccountsFlow() } returns flow {
            Thread.sleep(LATE_WALLET_LIST_MS)
            emit(emptyList())
        }
        coEvery { interactor.getChain(true) } returns mockk(relaxed = true)
        coEvery { interactor.requestProof(7L, app, "payload", true) } returns mockk()
        every { JsonBuilder.connectEventSuccess(any(), any(), any(), true) } returns mockk<JSONObject> {
            every { this@mockk.toString() } returns "testnet"
        }
        val vm = create(proofPayload = "payload")
        runCurrent()
        vm.onTestnetChanged(true)
        // Approve ignores a tap until the screen shows the chosen network, so tap only once it does.
        vm.state.first { it.testnet }
        vm.onApproveClick()
        runCurrent()
        coVerify(exactly = 1) { interactor.requestProof(7L, app, "payload", true) }
        verify { router.backWithResult(TonConnectionDetailsFragment.TON_CONNECT_RESULT_KEY to "testnet") }
    }

    @Test
    fun tonSwapShowsAndApprovesOnlyTestnetEvenIfTheNetworkCallbackIsInvoked() = runTest(dispatcher) {
        val swap = app.copy(url = "https://test.tonswap.org/")
        coEvery { interactor.getChain(true) } returns mockk(relaxed = true) { every { name } returns "TON Testnet" }
        coEvery { interactor.requestProof(7L, swap, "payload", true) } returns mockk()
        every { JsonBuilder.connectEventSuccess(any(), any(), any(), true) } returns mockk<JSONObject> {
            every { this@mockk.toString() } returns "testnet"
        }
        val vm = create("payload", swap)
        val state = vm.state.first { it.appInfo != null }
        assertEquals("TON Testnet", state.requiredNetworksSelectorState?.subTitle)
        assertEquals(false, state.canChangeNetwork)
        assertEquals(true, state.testnet)
        coVerify(exactly = 0) { interactor.requestProof(any(), any(), any(), any()) }
        vm.onTestnetChanged(false)
        runCurrent()
        vm.onApproveClick()
        runCurrent()
        coVerify(exactly = 0) { interactor.getChain(false) }
        coVerify(exactly = 1) { interactor.requestProof(7L, swap, "payload", true) }
        verify { router.backWithResult(TonConnectionDetailsFragment.TON_CONNECT_RESULT_KEY to "testnet") }
    }

    @Test
    fun proofRequestWhileTonSigningIsPausedSaysWhyAndSignsNoProof() = runTest(dispatcher) {
        featureToggles.pauseTonSigning()
        val vm = create(proofPayload = "payload")
        runCurrent()
        assertEquals("text-${R.string.signing_refused_paused}", vm.errorDialogStateLiveData.value?.peekContent()?.message)
        vm.onApproveClick()
        runCurrent()
        coVerify(exactly = 0) { interactor.requestProof(any(), any(), any()) }
        verify(exactly = 0) { router.backWithResult(any()) }
    }

    @Test
    fun pauseThatArrivesBeforeApprovalSignsNoProof() = runTest(dispatcher) {
        val vm = create(proofPayload = "payload")
        runCurrent()
        assertNull(vm.errorDialogStateLiveData.value)
        featureToggles.pauseTonSigning()
        vm.onApproveClick()
        runCurrent()
        coVerify(exactly = 0) { interactor.requestProof(any(), any(), any()) }
        assertEquals("text-${R.string.signing_refused_paused}", vm.errorDialogStateLiveData.value?.peekContent()?.message)
    }

    @Test
    fun connectionWithoutProofSignsNothingSoIsNotPaused() = runTest(dispatcher) {
        featureToggles.pauseTonSigning()
        val vm = create(proofPayload = null)
        runCurrent()
        assertNull(vm.errorDialogStateLiveData.value)
        vm.onApproveClick()
        runCurrent()
        verify { router.backWithResult(TonConnectionDetailsFragment.TON_CONNECT_RESULT_KEY to "connected") }
    }

    private fun create(proofPayload: String?, application: AppEntity = app) = TonConnectionDetailsViewModel(
        accountInteractor = accountInteractor,
        tonConnectInteractor = interactor,
        tonConnectRouter = router,
        resourceManager = resources,
        accountRepository = repository,
        iconGenerator = mockk(relaxed = true),
        featureToggles = featureToggles,
        savedStateHandle = SavedStateHandle(
            mapOf(
                TonConnectionDetailsFragment.TON_CONNECTION_APP_KEY to application,
                TonConnectionDetailsFragment.TON_PROOF_PAYLOAD_KEY to proofPayload
            )
        )
    ).also(viewModels::add)

    private companion object {
        const val LATE_WALLET_LIST_MS = 300L
    }
}
