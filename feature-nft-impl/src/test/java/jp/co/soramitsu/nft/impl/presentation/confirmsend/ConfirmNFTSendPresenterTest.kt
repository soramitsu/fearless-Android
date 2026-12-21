package jp.co.soramitsu.nft.impl.presentation.confirmsend

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.feedback.FeedbackCue
import jp.co.soramitsu.common.feedback.TransferFeedback
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.PriorSendCancelled
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.feature_nft_impl.R
import jp.co.soramitsu.nft.domain.NFTTransferInteractor
import jp.co.soramitsu.nft.domain.models.NFT
import jp.co.soramitsu.nft.impl.domain.usecase.transfer.ValidateNFTTransferUseCase
import jp.co.soramitsu.nft.impl.navigation.InternalNFTRouter
import jp.co.soramitsu.nft.impl.navigation.NavAction
import jp.co.soramitsu.nft.impl.presentation.CoroutinesStore
import jp.co.soramitsu.nft.navigation.NFTNavGraphRoute
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.ethereumChainId
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.api.domain.TransferValidationResult
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmBroadcastUnknown
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletInteractor
import jp.co.soramitsu.wallet.impl.domain.model.Asset
import jp.co.soramitsu.wallet.impl.presentation.send.EvmCancelPrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.BigInteger
import jp.co.soramitsu.core.models.Asset as ChainAsset

@OptIn(ExperimentalCoroutinesApi::class)
class ConfirmNFTSendPresenterTest {
    @org.junit.Before
    fun observeFeedback() = mockkObject(TransferFeedback.Companion)

    @org.junit.After
    fun restoreFeedback() = unmockkObject(TransferFeedback.Companion)

    @Test
    fun stateShowsBoundWalletRecipientCollectionAndNetworkFee() = runTest {
        val fixture = Fixture(backgroundScope)
        val state = fixture.presenter.createScreenStateFlow(backgroundScope)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { state.collect() }
        runCurrent()
        assertEquals("Sending wallet", state.value.fromInfoItem?.value)
        assertEquals("recipient", state.value.toInfoItem?.value)
        assertEquals("Birds", state.value.collectionInfoItem?.value)
        assertTrue(state.value.feeInfoItem!!.value!!.contains("ETH"))
        assertTrue(state.value.buttonState.enabled)
        assertFalse(state.value.isLoading)
        assertEquals(4, state.value.tableItems.size)
    }

    @Test
    fun unavailableFeeDisablesConfirmation() = runTest {
        val fixture = Fixture(backgroundScope)
        coEvery { fixture.transfers.networkFeeFlow(any(), any(), any()) } returns
            flowOf(Result.failure(IllegalStateException("fee unavailable")))
        val state = fixture.presenter.createScreenStateFlow(backgroundScope)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { state.collect() }
        runCurrent()
        assertFalse(state.value.buttonState.enabled)
        assertEquals(null, state.value.feeInfoItem?.value)
    }

    @Test
    fun validConfirmationSendsTokenAndNavigatesToTransactionSuccess() = runTest {
        val fixture = Fixture(backgroundScope)
        val presenter = fixture.presenter
        runCurrent()
        presenter.onConfirmClick()
        runCurrent()
        coVerify { fixture.transfers.send(fixture.token, "recipient", true) }
        verify { fixture.router.openSuccessScreen("transaction-hash", ethereumChainId) }
        verify(exactly = 1) { TransferFeedback.cue(FeedbackCue.Sent) }
    }

    @Test
    fun failedBroadcastShowsErrorInsteadOfSuccess() = runTest {
        val fixture = Fixture(backgroundScope)
        coEvery {
            fixture.transfers.send(any(), any(), any())
        } returns Result.failure(IllegalStateException("broadcast failed"))
        val presenter = fixture.presenter
        runCurrent()
        presenter.onConfirmClick()
        runCurrent()
        verify { fixture.router.openErrorsScreen(message = "broadcast failed") }
        verify(exactly = 0) { fixture.router.openSuccessScreen(any(), any()) }
        verify(exactly = 0) { TransferFeedback.cue(FeedbackCue.Sent) }
    }

    @Test
    fun anEarlierSendThatWentThroughIsShownWithItsHashAndThisTransferIsNotSentAgain() = runTest {
        val fixture = Fixture(backgroundScope)
        val hash = "0x" + "e".repeat(64)
        every { fixture.resources.getString(any(), *anyVararg()) } answers {
            "string:${firstArg<Int>()}:${secondArg<Array<Any>>().joinToString()}"
        }
        coEvery { fixture.transfers.send(any(), any(), any()) } returns Result.failure(PriorSendWentThrough(hash))
        val presenter = fixture.presenter
        runCurrent()
        presenter.onConfirmClick()
        runCurrent()
        presenter.onConfirmClick()
        runCurrent()
        val shown = "string:${R.string.send_prior_went_through}:$hash"
        verify { fixture.router.openErrorsScreen(message = shown) }
        assertTrue(UserScreen.tellsOutcome(shown, hash))
        coVerify(exactly = 1) { fixture.transfers.send(any(), any(), any()) }
        verify(exactly = 0) { fixture.router.openSuccessScreen(any(), any()) }
    }

    @Test
    fun anUnresolvedEarlierSendOrAnUnknownOutcomeIsShownWithoutARawError() = runTest {
        val fixture = Fixture(backgroundScope)
        val hash = "0x" + "f".repeat(64)
        every { fixture.resources.getString(any()) } answers {
            "string:${firstArg<Int>()}"
        }
        every { fixture.resources.getString(any(), *anyVararg()) } answers {
            "string:${firstArg<Int>()}:${secondArg<Array<Any>>().joinToString()}"
        }
        coEvery { fixture.transfers.send(any(), any(), any()) } returns Result.failure(PriorSendUnresolved()) andThen
            Result.failure(EvmBroadcastUnknown(hash))
        val presenter = fixture.presenter
        runCurrent()
        presenter.onConfirmClick()
        runCurrent()
        presenter.onConfirmClick()
        runCurrent()
        verify { fixture.router.openErrorsScreen(message = "string:${R.string.send_prior_unresolved}") }
        verify { fixture.router.openErrorsScreen(message = "string:${R.string.signing_transaction_unconfirmed}:$hash") }
        coVerify(exactly = 2) { fixture.transfers.send(any(), any(), any()) }
    }

    @Test
    fun failedValidationPreventsBroadcastAndShowsFailure() = runTest {
        val fixture = Fixture(backgroundScope)
        every { fixture.validation(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.failure(IllegalArgumentException("invalid recipient"))
        val presenter = fixture.presenter
        runCurrent()
        presenter.onConfirmClick()
        runCurrent()
        coVerify(exactly = 0) { fixture.transfers.send(any(), any(), any()) }
        verify(exactly = 0) { TransferFeedback.cue(FeedbackCue.Sent) }
        verify { fixture.router.openErrorsScreen(message = "invalid recipient") }
    }

    @Test
    fun anUnresolvedEarlierSendOffersToCancelItForThisWalletsAccount() = runTest {
        val fixture = Fixture(backgroundScope)
        val prompt = mockk<EvmCancelPrompt>()
        val account = slot<EvmCancelPrompt.Account>()
        var cancelAsked = false
        every { prompt.refusal(any(), capture(account), any()) } returns
            EvmCancelPrompt.Dialog("title", "unresolved", "cancel action", "close") { cancelAsked = true }
        fixture.evmCancel = prompt
        coEvery { fixture.transfers.send(any(), any(), any()) } returns Result.failure(PriorSendUnresolved())
        val shown = slot<NavAction.ShowDialog>()
        every { fixture.router.openDialog(capture(shown)) } returns Unit
        val presenter = fixture.presenter
        runCurrent()
        presenter.onConfirmClick()
        runCurrent()
        assertEquals("unresolved", shown.captured.message)
        assertEquals("cancel action", shown.captured.positiveText)
        assertEquals("close", shown.captured.negativeText)
        assertEquals(11L, account.captured.walletId)
        assertEquals("0x" + "01".repeat(20), account.captured.sender)
        assertEquals(ethereumChainId, account.captured.chain.id)
        shown.captured.onPositive()
        assertTrue(cancelAsked)
        verify(exactly = 0) { fixture.router.openErrorsScreen(any(), any()) }
    }

    @Test
    fun aCancelThatWasIncludedInsteadIsShownWithAFixedMessage() = runTest {
        val fixture = Fixture(backgroundScope)
        every { fixture.resources.getString(any()) } answers { "string:${firstArg<Int>()}" }
        coEvery { fixture.transfers.send(any(), any(), any()) } returns Result.failure(PriorSendCancelled())
        val presenter = fixture.presenter
        runCurrent()
        presenter.onConfirmClick()
        runCurrent()
        verify { fixture.router.openErrorsScreen(message = "string:${R.string.send_prior_cancelled}") }
    }

    private class Fixture(scope: CoroutineScope) {
        val token = mockk<NFT> {
            every { chainId } returns ethereumChainId
            every { tokenId } returns BigInteger.ONE
            every { thumbnail } returns ""
            every { collectionName } returns "Birds"
        }
        val router = mockk<InternalNFTRouter>(relaxed = true) {
            every { createNavGraphRoutesFlow() } returns flowOf(NFTNavGraphRoute.ConfirmNFTSendScreen(token, "recipient", true))
        }
        val transfers = mockk<NFTTransferInteractor> {
            coEvery { balance(token) } returns Result.success(BigInteger.ONE)
            coEvery { networkFeeFlow(any(), any(), any()) } returns flowOf(Result.success(BigDecimal.ONE))
            coEvery { send(any(), any(), any()) } returns Result.success("transaction-hash")
        }
        val validation = mockk<ValidateNFTTransferUseCase> {
            every { this@mockk(any(), any(), any(), any(), any(), any(), any(), any()) } returns
                Result.success(TransferValidationResult.Valid)
        }
        private val chainAsset = mockk<ChainAsset> {
            every { id } returns "ETH"
            every { isUtility } returns true
            every { symbol } returns "ETH"
        }
        private val chain = mockk<Chain> {
            every { id } returns ethereumChainId
            every { assets } returns listOf(chainAsset)
            every { ecosystem } returns Ecosystem.Ethereum
            every { externalApi } returns null
        }
        private val selected = mockk<MetaAccount> {
            every { id } returns 11L
            every { name } returns "Sending wallet"
            every { chainAccounts } returns emptyMap()
            every { ethereumAddress } returns ByteArray(20) { 1 }
        }
        private val utility = mockk<Asset> {
            every { token } returns mockk {
                every { configuration } returns chainAsset
                every { fiatRate } returns BigDecimal.TEN
                every { fiatSymbol } returns "$"
            }
        }
        private val account = mockk<AccountInteractor> {
            every { selectedMetaAccountFlow() } returns flowOf(selected)
            coEvery { selectedMetaAccount() } returns selected
        }
        private val wallet = mockk<WalletInteractor> {
            coEvery { assetFlow(any(), any()) } returns flowOf(utility)
            coEvery { getCurrentAsset(any(), any()) } returns utility
        }
        private val chains = mockk<ChainsRepository> {
            coEvery { getChain(any()) } returns chain
        }
        val resources = mockk<ResourceManager> {
            every { getString(any()) } returns "Label"
        }
        private val store = mockk<CoroutinesStore> {
            every { uiScope } returns scope
        }
        var evmCancel: EvmCancelPrompt? = null
        val presenter by lazy {
            ConfirmNFTSendPresenter(account, resources, store, wallet, chains, transfers, validation, router, evmCancel)
        }
    }
}
