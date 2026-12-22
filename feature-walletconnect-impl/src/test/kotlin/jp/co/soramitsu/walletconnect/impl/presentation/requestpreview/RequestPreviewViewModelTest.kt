package jp.co.soramitsu.walletconnect.impl.presentation.requestpreview

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.SavedStateHandle
import co.jp.soramitsu.feature_walletconnect_impl.R
import co.jp.soramitsu.walletconnect.domain.WalletConnectEvmReview
import co.jp.soramitsu.walletconnect.domain.WalletConnectInteractor
import co.jp.soramitsu.walletconnect.domain.WalletConnectRouter
import co.jp.soramitsu.walletconnect.model.WalletConnectValidation
import co.jp.soramitsu.walletconnect.model.WalletConnectVerifyContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.address.AddressIconGenerator
import jp.co.soramitsu.common.compose.component.SigningSummaryViewState
import jp.co.soramitsu.common.data.network.config.FeatureToggleConfig
import jp.co.soramitsu.common.data.network.config.ProductFeatureToggleStore
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.impl.presentation.send.EvmCancelPrompt
import jp.co.soramitsu.walletconnect.impl.presentation.DappSigningPausedException
import jp.co.soramitsu.walletconnect.impl.presentation.EvmBroadcastUnknown
import jp.co.soramitsu.walletconnect.impl.presentation.EvmFeeExpired
import jp.co.soramitsu.walletconnect.impl.presentation.EvmSendCancelled
import jp.co.soramitsu.walletconnect.impl.presentation.EvmSendRefused
import jp.co.soramitsu.walletconnect.impl.presentation.EvmSendUnverified
import jp.co.soramitsu.walletconnect.impl.presentation.EvmSendWentThrough
import jp.co.soramitsu.walletconnect.impl.presentation.PreparedEvmTransaction
import jp.co.soramitsu.walletconnect.impl.presentation.PreviousEvmSubmission
import jp.co.soramitsu.walletconnect.impl.presentation.ReplacedEvmSubmission
import jp.co.soramitsu.walletconnect.impl.presentation.SignedRequest
import jp.co.soramitsu.walletconnect.impl.presentation.TEST_TOPIC
import jp.co.soramitsu.walletconnect.impl.presentation.WalletConnectBroadcastJournal
import jp.co.soramitsu.walletconnect.impl.presentation.awaitErrorDialog
import jp.co.soramitsu.walletconnect.impl.presentation.caip2id
import jp.co.soramitsu.walletconnect.impl.presentation.ethereumChain
import jp.co.soramitsu.walletconnect.impl.presentation.featureToggleStore
import jp.co.soramitsu.walletconnect.impl.presentation.sessionRequest
import jp.co.soramitsu.walletconnect.impl.presentation.summary.WalletConnectRequestDecoder
import jp.co.soramitsu.walletconnect.impl.presentation.summary.WalletConnectRequestSummaries
import jp.co.soramitsu.walletconnect.impl.presentation.summary.WalletConnectSummaryPresenter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.math.BigInteger

@OptIn(ExperimentalCoroutinesApi::class)
class RequestPreviewViewModelTest {

    @get:Rule
    val instantTasks = InstantTaskExecutorRule()

    private val main = UnconfinedTestDispatcher()
    private val evmAddress = "0x8ba1f109551bd432803012645ac136ddd64dba72"
    private val shown = personalSign(id = 5, messageHex = "0x68656c6c6f")
    private val newer = personalSign(id = 9, messageHex = "0x6f74686572")

    private val interactor = mockk<WalletConnectInteractor>(relaxed = true)
    private val router = mockk<WalletConnectRouter>(relaxed = true)
    private val resourceManager = mockk<ResourceManager>()
    private val accountRepository = mockk<AccountRepository>()

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        every { resourceManager.getString(any()) } answers { "string:${firstArg<Int>()}" }
        every { resourceManager.getString(any(), *anyVararg()) } answers {
            "string:${firstArg<Int>()}:${secondArg<Array<Any>>().joinToString()}"
        }
        every { interactor.getPendingListOfSessionRequests(TEST_TOPIC) } returns listOf(shown, newer)
        every { interactor.getVerifyContext(any(), any()) } returns null
        coEvery { interactor.getChains() } returns listOf(ethereumChain)
        val wallet = mockk<MetaAccount>(relaxed = true) {
            every { id } returns 1L
            every { name } returns "Wallet"
            every { chainAccounts } returns emptyMap()
            every { substrateAccountId } returns null
            every { ethereumAddress } returns evmAddress.fromHex()
        }
        coEvery { accountRepository.allMetaAccounts() } returns listOf(wallet)
        WalletSessionLock.unlock()
    }

    @After
    fun tearDown() {
        WalletSessionLock.lock()
        Dispatchers.resetMain()
    }

    @Test
    fun `a locked wallet signs nothing`() {
        val viewModel = viewModel(requestId = shown.request.id)
        WalletSessionLock.lock()

        viewModel.onSignClick()

        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `preview shows and signs the request it was opened for, not the newest one`() {
        val viewModel = viewModel(requestId = shown.request.id)

        viewModel.onTableItemClick(RAW_DATA_ITEM)
        viewModel.onSignClick()

        verify { router.openRawData("hello") }
        coVerify { interactor.handleSignAction(ethereumChain, TEST_TOPIC, shown, any(), any(), any()) }
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), newer, any(), any(), any()) }
    }

    @Test
    fun `a signed message opens the success sheet saying so`() {
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any()) } coAnswers {
            arg<(String?, String?) -> Unit>(4).invoke(null, null)
        }
        val viewModel = viewModel(requestId = shown.request.id)

        viewModel.onSignClick()

        verify(timeout = 10_000) {
            router.openOperationSuccessAndPopUpToNearestRelatedScreen(
                operationHash = null,
                chainId = null,
                customMessage = "string:${R.string.walletconnect_message_signed_text}",
                customTitle = "string:${R.string.walletconnect_message_signed_title}"
            )
        }
    }

    @Test
    fun `a broadcast transaction keeps the sheet's own transaction sent text`() {
        val send = sessionRequest(
            id = 5,
            method = "eth_sendTransaction",
            params = """[{"from":"$evmAddress","to":"$evmAddress","data":"0x"}]""",
            chainId = ethereumChain.caip2id
        )
        every { interactor.getPendingListOfSessionRequests(TEST_TOPIC) } returns listOf(send)
        val review = mockk<WalletConnectEvmReview> {
            every { gasLimit } returns BigInteger.valueOf(21_000)
            every { gasPrice } returns BigInteger.valueOf(3)
            every { maxFeePerGas } returns null
            every { maxPriorityFeePerGas } returns null
            every { remainingFeeMillis } returns null
            every { needsTransactionLookup } returns false
        }
        val preparation = CompletableDeferred<WalletConnectEvmReview>()
        coEvery { interactor.prepareEvmTransaction(ethereumChain, send) } coAnswers { preparation.await() }
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            arg<(String?, String?) -> Unit>(4).invoke("0xhash", ethereumChain.id)
        }
        val viewModel = viewModel(requestId = send.request.id, awaitSummary = false)
        viewModel.onSignClick()
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), any()) }
        preparation.complete(review)
        val summary = runBlocking { withTimeout(10_000) { viewModel.state.first { it.summary != null }.summary!! } }
        val maximum = summary.sections.flatMap { it.rows }.single { it.title == "string:${R.string.signing_field_max_fee}" }
        assertTrue(maximum.value.endsWith(":63000"))

        viewModel.onSignClick()

        verify(timeout = 10_000) {
            router.openOperationSuccessAndPopUpToNearestRelatedScreen(
                operationHash = "0xhash",
                chainId = ethereumChain.id,
                customMessage = null,
                customTitle = null
            )
        }
    }

    @Test
    fun `unsupported transaction type and access list are explained before approval`() {
        for (fields in listOf(""""type":"0x1"""", """"type":"0x2","accessList":[{}]""")) {
            val request = sessionRequest(
                id = 17, method = "eth_sendTransaction",
                params = """[{"from":"$evmAddress","to":"$evmAddress",$fields}]""",
                chainId = ethereumChain.caip2id
            )
            every { interactor.getPendingListOfSessionRequests(TEST_TOPIC) } returns listOf(request)
            val viewModel = viewModel(request.request.id)
            val summary = requireNotNull(viewModel.state.value.summary)
            assertTrue(summary.blocksSigning)
            assertEquals("string:${R.string.signing_refused_evm_format}", summary.headline)
            viewModel.onSignClick()
        }
        coVerify(exactly = 0) { interactor.prepareEvmTransaction(any(), any()) }
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `failed fee preparation blocks approval with a local error before signing`() {
        val request = sessionRequest(
            id = 18, method = "eth_signTransaction",
            params = """[{"from":"$evmAddress","to":"$evmAddress","data":"0xdeadbeef"}]""",
            chainId = ethereumChain.caip2id
        )
        every { interactor.getPendingListOfSessionRequests(TEST_TOPIC) } returns listOf(request)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } throws IllegalStateException("no node")
        val viewModel = viewModel(request.request.id)
        val summary = requireNotNull(viewModel.state.value.summary)
        assertTrue(summary.blocksSigning)
        assertEquals("string:${R.string.fee_calculation_error}", summary.headline)
        viewModel.onSignClick()
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), any()) }
    }

    private fun estimate(price: Long) = mockk<WalletConnectEvmReview> {
        every { gasLimit } returns BigInteger.valueOf(21_000)
        every { gasPrice } returns BigInteger.valueOf(price)
        every { maxFeePerGas } returns null
        every { maxPriorityFeePerGas } returns null
        every { remainingFeeMillis } returns 60_000L
        every { needsTransactionLookup } returns false
    }

    private fun transfer() = sessionRequest(
        id = 56, method = "eth_sendTransaction",
        params = """[{"from":"$evmAddress","to":"$evmAddress","data":"0xdeadbeef"}]""",
        chainId = ethereumChain.caip2id
    ).also { request -> every { interactor.getPendingListOfSessionRequests(TEST_TOPIC) } returns listOf(request) }

    @Test
    fun `refresh after fee error waits for the new quote and a separate approval`() {
        val request = transfer()
        val refreshed = estimate(8)
        val result = CompletableDeferred<WalletConnectEvmReview>()
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } throws IllegalStateException("no node")
        val model = viewModel(request.request.id)
        assertTrue(model.state.value.canRefreshFee)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } coAnswers { result.await() }
        model.onRefreshFeeClick()
        model.onRefreshFeeClick()
        model.onSignClick()
        result.complete(refreshed)
        val updated = runBlocking { withTimeout(10_000) { model.state.first { it.summary?.blocksSigning == false } } }
        assertTrue(!updated.canRefreshFee)
        assertTrue(updated.summary!!.sections.flatMap { it.rows }.any { it.value.endsWith(":168000") })
        coVerify(exactly = 2) { interactor.prepareEvmTransaction(any(), any()) }
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), any()) }
        model.onSignClick()
        coVerify(exactly = 1) {
            interactor.handleSignAction(ethereumChain, TEST_TOPIC, request, any(), any(), any(), refreshed)
        }
    }

    @Test
    fun `an expired estimate can only be refreshed for an unchanged pending request`() {
        val request = transfer()
        val review = estimate(3)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        val model = viewModel(request.request.id)
        every { review.remainingFeeMillis } returns 0L
        main.scheduler.advanceTimeBy(60_001)
        val expired = runBlocking { withTimeout(10_000) { model.state.first { it.canRefreshFee } } }
        assertEquals("string:${R.string.signing_estimate_expired}", expired.summary?.headline)
        model.onSignClick()
        WalletSessionLock.lock()
        model.onRefreshFeeClick()
        WalletSessionLock.unlock()
        every { interactor.getPendingListOfSessionRequests(TEST_TOPIC) } returns listOf(
            request.copy(request = request.request.copy(params = "[]"))
        )
        model.onRefreshFeeClick()
        model.awaitErrorDialog { it.message == "string:${R.string.common_undefined_error_message}" }
        coVerify(exactly = 1) { interactor.prepareEvmTransaction(any(), any()) }
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `tap after expiry before timer delivery requires a new fee review`() {
        val request = transfer()
        val old = estimate(2)
        val fresh = estimate(4)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returnsMany listOf(old, fresh)
        val model = viewModel(request.request.id)
        every { old.remainingFeeMillis } returns 0L
        model.onSignClick()
        assertTrue(model.state.value.canRefreshFee)
        model.onRefreshFeeClick()
        runBlocking { withTimeout(10_000) { model.state.first { it.summary?.blocksSigning == false } } }
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), any()) }
        model.onSignClick()
        coVerify(exactly = 1) { interactor.handleSignAction(ethereumChain, TEST_TOPIC, request, any(), any(), any(), fresh) }
    }

    @Test
    fun `expiry while waiting for signing exposes refresh without closing the request`() {
        val request = transfer()
        val review = estimate(5)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            arg<(Exception) -> Unit>(3).invoke(EvmFeeExpired())
        }
        val model = viewModel(request.request.id)
        model.onSignClick()
        assertTrue(model.state.value.canRefreshFee)
        verify(exactly = 0) { router.back() }
    }

    @Test
    fun `a previous payment is identified without reporting success for the new request`() {
        val request = transfer()
        val review = estimate(4)
        val hash = "0x" + "e".repeat(64)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            arg<(Exception) -> Unit>(3).invoke(PreviousEvmSubmission(hash))
        }
        val model = viewModel(request.request.id)
        model.onSignClick()
        val dialog = model.awaitErrorDialog { it.message == "string:${R.string.signing_prior_submission_found}:$hash" }
        assertTrue(runBlocking { UserScreen.tellsOutcome(dialog.message, hash) })
        dialog.positiveClick()
        verify { router.back() }
        verify(exactly = 0) { router.openOperationSuccessAndPopUpToNearestRelatedScreen(any(), any(), any(), any()) }
    }

    @Test
    fun `an earlier send that went through is reported with its hash and closes without success`() {
        val request = transfer()
        val review = estimate(4)
        val hash = "0x" + "d".repeat(64)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            arg<(Exception) -> Unit>(3).invoke(EvmSendWentThrough(hash))
        }
        val model = viewModel(request.request.id)
        model.onSignClick()
        val dialog = model.awaitErrorDialog { it.message == "string:${R.string.send_prior_went_through}:$hash" }
        assertTrue(runBlocking { UserScreen.tellsOutcome(dialog.message, hash) })
        model.onSignClick()
        dialog.positiveClick()
        verify { router.back() }
        coVerify(exactly = 1) { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) }
        verify(exactly = 0) { router.openOperationSuccessAndPopUpToNearestRelatedScreen(any(), any(), any(), any()) }
    }

    @Test
    fun `a send that cannot be verified is reported with its hash and closes without success`() {
        val hash = "0x" + "e".repeat(64)
        for ((ofThisRequest, text) in listOf(
            false to R.string.send_solana_prior_unverified, true to R.string.send_solana_payment_unverified
        )) {
            val request = transfer()
            val review = estimate(4)
            coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
            coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
                arg<(Exception) -> Unit>(3).invoke(EvmSendUnverified(hash, ofThisRequest))
            }
            val model = viewModel(request.request.id)
            model.onSignClick()
            val dialog = model.awaitErrorDialog { it.message == "string:$text\n\n$hash" }
            assertTrue(runBlocking { UserScreen.tellsOutcome(dialog.message, hash) })
            dialog.positiveClick()
        }
        verify(exactly = 2) { router.back() }
        verify(exactly = 0) { router.openOperationSuccessAndPopUpToNearestRelatedScreen(any(), any(), any(), any()) }
    }

    @Test
    fun `an unresolved earlier send refuses the request with a fixed message`() {
        val request = transfer()
        val review = estimate(4)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            arg<(Exception) -> Unit>(3).invoke(EvmSendRefused())
        }
        val model = viewModel(request.request.id)
        model.onSignClick()
        model.awaitErrorDialog { it.message == "string:${R.string.send_prior_unresolved}" }.positiveClick()
        verify { router.back() }
    }

    @Test
    fun `an unresolved earlier send offers to cancel it for the account that signs here`() {
        val request = transfer()
        val review = estimate(4)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            arg<(Exception) -> Unit>(3).invoke(EvmSendRefused())
        }
        val prompt = mockk<EvmCancelPrompt>()
        val account = slot<EvmCancelPrompt.Account>()
        var cancelAsked = false
        every { prompt.refusal(any(), capture(account), any()) } returns
            EvmCancelPrompt.Dialog("title", "unresolved", "cancel action", "close") { cancelAsked = true }
        val model = viewModel(request.request.id, evmCancel = prompt)
        model.onSignClick()
        val dialog = model.awaitErrorDialog { it.message == "unresolved" }
        assertEquals("cancel action", dialog.positiveButtonText)
        assertEquals(evmAddress, account.captured.sender)
        assertEquals(1L, account.captured.walletId)
        assertEquals(ethereumChain, account.captured.chain)
        dialog.positiveClick()
        assertTrue(cancelAsked)
        verify(exactly = 0) { router.back() }
        dialog.negativeClick()
        verify { router.back() }
    }

    @Test
    fun `a cancel that was included instead of the earlier send is shown with a fixed message`() {
        val request = transfer()
        val review = estimate(4)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            arg<(Exception) -> Unit>(3).invoke(EvmSendCancelled())
        }
        val model = viewModel(request.request.id)
        model.onSignClick()
        model.awaitErrorDialog { it.message == "string:${R.string.send_prior_cancelled}" }.positiveClick()
        verify { router.back() }
    }

    @Test
    fun `confirmed replacement displays the original hash and closes without success`() {
        val request = transfer()
        val review = estimate(4)
        val hash = "0x" + "c".repeat(64)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            arg<(Exception) -> Unit>(3).invoke(ReplacedEvmSubmission(hash))
        }
        val model = viewModel(request.request.id)
        model.onSignClick()
        model.awaitErrorDialog { it.message == "string:${R.string.send_evm_replaced}\n$hash" }.positiveClick()
        verify { router.back() }
        verify(exactly = 0) { router.openOperationSuccessAndPopUpToNearestRelatedScreen(any(), any(), any(), any()) }
    }

    @Test
    fun `uncertain submission shows the local hash and switches the next action to checking status`() {
        val request = transfer()
        val review = estimate(4)
        val hash = "0x" + "f".repeat(64)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            every { review.remainingFeeMillis } returns null
            every { review.needsTransactionLookup } returns true
            arg<(Exception) -> Unit>(3).invoke(EvmBroadcastUnknown(hash))
        }
        val model = viewModel(request.request.id)
        model.onSignClick()
        model.awaitErrorDialog { it.message == "string:${R.string.signing_transaction_unconfirmed}:$hash" }
        assertTrue(model.state.value.needsTransactionLookup)
        assertTrue(!model.state.value.canRefreshFee)
        model.onRefreshFeeClick()
        coVerify(exactly = 1) { interactor.prepareEvmTransaction(any(), any()) }
        verify(exactly = 0) { router.openOperationSuccessAndPopUpToNearestRelatedScreen(any(), any(), any(), any()) }
    }

    @Test
    fun aFailedResponseShowsTheAcceptedHashAndAReplyOnlyAction() {
        val request = transfer()
        val hash = "0x" + "f".repeat(64)
        val raw = org.web3j.crypto.RawTransaction.createTransaction(
            BigInteger.ONE, BigInteger.ONE,
            BigInteger.valueOf(21_000), evmAddress, BigInteger.ZERO, "deadbeef"
        )
        val review = PreparedEvmTransaction(request, raw, estimated = false)
        coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), review) } coAnswers {
            review.signed = SignedRequest.Response(hash)
            arg<(Throwable) -> Unit>(5).invoke(java.io.IOException("relay disconnected"))
        }
        val model = viewModel(request.request.id)
        model.onSignClick()
        val message = "string:${R.string.signing_response_pending}:$hash"
        model.awaitErrorDialog { it.message == message }
        assertTrue(model.state.value.retryResponse)
        assertTrue(!model.state.value.needsTransactionLookup)
        assertEquals(listOf(message), model.state.value.summary?.warnings)
        model.onRefreshFeeClick()
        coVerify(exactly = 1) { interactor.prepareEvmTransaction(any(), any()) }
        verify(exactly = 0) { router.openOperationSuccessAndPopUpToNearestRelatedScreen(any(), any(), any(), any()) }
    }

    @Test
    fun aRestoredPaymentOffersOnlyLookupOrTheOriginalResponseWithoutNewFees() {
        val request = transfer()
        val hash = "0x" + "a".repeat(64)
        val raw = org.web3j.crypto.RawTransaction.createTransaction(null, null, null, evmAddress, BigInteger.ZERO, "deadbeef")
        for (accepted in listOf(false, true)) {
            val review = PreparedEvmTransaction(
                request, raw, estimated = false,
                recovery = WalletConnectBroadcastJournal.Recovery(hash, accepted)
            )
            coEvery { interactor.prepareEvmTransaction(ethereumChain, request) } returns review
            val model = viewModel(request.request.id)
            assertEquals(accepted, model.state.value.retryResponse)
            assertEquals(!accepted, model.state.value.needsTransactionLookup)
            assertTrue(!model.state.value.canRefreshFee)
            assertTrue(model.state.value.summary?.warnings?.single()?.endsWith(hash) == true)
        }
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sign is refused once the request is no longer pending`() {
        val viewModel = viewModel(requestId = shown.request.id)
        every { interactor.getPendingListOfSessionRequests(TEST_TOPIC) } returns listOf(newer)

        viewModel.onSignClick()
        val dialog = viewModel.awaitErrorDialog { it.message == "string:${R.string.common_undefined_error_message}" }
        dialog.positiveClick()

        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any()) }
        verify { router.back() }
    }

    @Test
    fun `sign is refused when the request changed after it was shown`() {
        val viewModel = viewModel(requestId = shown.request.id)
        val changed = personalSign(id = shown.request.id, messageHex = "0x6f74686572")
        every { interactor.getPendingListOfSessionRequests(TEST_TOPIC) } returns listOf(changed, newer)

        viewModel.onSignClick()
        viewModel.awaitErrorDialog { it.message == "string:${R.string.common_undefined_error_message}" }

        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `sign waits for the decoded summary to reach the approval screen`() {
        val pending = CompletableDeferred<SigningSummaryViewState>()
        val summaries = mockk<WalletConnectRequestSummaries>()
        coEvery { summaries.summary(any(), any()) } coAnswers { pending.await() }
        val model = viewModel(shown.request.id, summaries = summaries, awaitSummary = false)
        model.onSignClick()
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any()) }

        pending.complete(SigningSummaryViewState("hello", emptyList(), emptyList(), false))
        runBlocking { withTimeout(10_000) { model.state.first { it.summary != null } } }
        model.onSignClick()
        coVerify { interactor.handleSignAction(ethereumChain, TEST_TOPIC, shown, any(), any(), any()) }
    }

    @Test
    fun `a paused request says why and is never signed`() {
        val toggles = featureToggleStore().apply { rememberRemoteVetoes(FeatureToggleConfig(evmDappSigningEnabled = false)) }
        val model = viewModel(requestId = shown.request.id, featureToggles = toggles)

        model.onSignClick()

        assertEquals("string:${R.string.signing_refused_paused}", model.state.value.summary?.headline)
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a pause that arrives while the request is shown closes it with the reason`() {
        coEvery { interactor.handleSignAction(any(), any(), any(), any(), any(), any()) } coAnswers {
            arg<(Exception) -> Unit>(3).invoke(DappSigningPausedException())
        }
        val model = viewModel(requestId = shown.request.id)

        model.onSignClick()
        val dialog = model.awaitErrorDialog { it.message == "string:${R.string.signing_refused_paused}" }
        dialog.positiveClick()

        verify { router.back() }
    }

    @Test
    fun `a request from a site Verify lists as a scam is never signed`() {
        every { resourceManager.getString(any(), *anyVararg()) } answers { "string:${firstArg<Int>()}" }
        every { interactor.getVerifyContext(TEST_TOPIC, shown.request.id) } returns WalletConnectVerifyContext(
            WalletConnectValidation.INVALID,
            "https://drainer.example",
            "https://app.example.org",
            isScam = true
        )
        val model = viewModel(requestId = shown.request.id)

        model.onSignClick()
        val dialog = model.awaitErrorDialog { it.message == "string:${R.string.walletconnect_scam_blocked}" }
        dialog.positiveClick()

        assertTrue(model.state.value.isBlocked)
        verify { router.back() }
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `the host row shows the verified origin and the warning names a mismatch`() {
        every { resourceManager.getString(any(), *anyVararg()) } answers { "string:${firstArg<Int>()}" }
        every { interactor.getVerifyContext(TEST_TOPIC, shown.request.id) } returns WalletConnectVerifyContext(
            WalletConnectValidation.INVALID,
            "https://app.examp1e.org",
            "https://app.example.org",
            isScam = false
        )

        val state = viewModel(requestId = shown.request.id).state.value

        assertTrue(state.tableItems.any { it.value == "app.examp1e.org" })
        assertEquals("string:${R.string.walletconnect_origin_mismatch}", state.originWarning)
    }

    @Test
    fun `preview opened without a request id closes instead of picking one`() {
        val viewModel = viewModel(requestId = null)

        viewModel.onSignClick()

        verify { router.back() }
        coVerify(exactly = 0) { interactor.handleSignAction(any(), any(), any(), any(), any(), any()) }
    }

    private fun personalSign(id: Long, messageHex: String) = sessionRequest(
        id = id,
        method = "personal_sign",
        params = """["$messageHex", "$evmAddress"]""",
        chainId = ethereumChain.caip2id
    )

    private fun viewModel(
        requestId: Long?,
        featureToggles: ProductFeatureToggleStore = featureToggleStore(),
        summaries: WalletConnectRequestSummaries = WalletConnectRequestSummaries(
            WalletConnectRequestDecoder { null }, WalletConnectSummaryPresenter(resourceManager), featureToggles
        ),
        awaitSummary: Boolean = true,
        evmCancel: EvmCancelPrompt? = null
    ) = RequestPreviewViewModel(
        savedStateHandle = SavedStateHandle(
            mapOf(
                RequestPreviewFragment.PAYLOAD_TOPIC_KEY to TEST_TOPIC,
                RequestPreviewFragment.PAYLOAD_REQUEST_ID_KEY to requestId
            )
        ),
        walletConnectInteractor = interactor,
        walletConnectRouter = router,
        resourceManager = resourceManager,
        accountRepository = accountRepository,
        addressIconGenerator = mockk<AddressIconGenerator>(relaxed = true),
        requestSummaries = summaries,
        evmCancel = evmCancel
    ).also { model ->
        if (requestId != null && awaitSummary) runBlocking { withTimeout(10_000) { model.state.first { it.summary != null } } }
    }

    private companion object {
        const val RAW_DATA_ITEM = 1
    }
}
