package jp.co.soramitsu.wallet.impl.presentation.send.setup

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.CopyOnWriteArrayList
import jp.co.soramitsu.androidfoundation.testing.MainCoroutineRule
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.wallet.api.domain.ExistentialDepositUseCase
import jp.co.soramitsu.wallet.api.domain.TransferValidationResult
import jp.co.soramitsu.wallet.api.domain.ValidateTransferUseCase
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.domain.CurrentAccountAddressUseCase
import jp.co.soramitsu.wallet.impl.domain.interfaces.QuickInputsUseCase
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletConstants
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletInteractor
import jp.co.soramitsu.wallet.impl.presentation.AssetPayload
import jp.co.soramitsu.wallet.impl.presentation.WalletRouter
import jp.co.soramitsu.wallet.impl.presentation.send.SendSharedState
import jp.co.soramitsu.wallet.impl.presentation.send.TransferDraft
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** A quick-amount button on the send screen sends exactly the amount the field shows. */
@OptIn(ExperimentalCoroutinesApi::class)
class SendSetupQuickAmountTest {
    @get:Rule val instant = InstantTaskExecutorRule()
    @get:Rule val main = MainCoroutineRule()

    private val config: jp.co.soramitsu.core.models.Asset = WalletTestModels.asset(priceId = "dot")
    private val chain: jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain = WalletTestModels.chain(assets = listOf(config))
    private val asset: jp.co.soramitsu.wallet.impl.domain.model.Asset = WalletTestModels.fundedAsset(config)
    private val resources = mockk<ResourceManager>(relaxed = true) {
        every { getString(any()) } answers { "res:" + firstArg<Int>() }
        every { getString(any(), *anyVararg()) } answers { "res:" + firstArg<Int>() }
    }
    private val wallet = mockk<WalletInteractor>(relaxed = true) {
        coEvery { getChain(any()) } returns chain
        coEvery { getCurrentAsset(any(), any()) } returns asset
        coEvery { getSelectedMetaAccount() } returns WalletTestModels.metaAccount()
        every { assetFlow(any(), any()) } returns flowOf(asset)
        every { getChains() } returns flowOf(listOf(chain))
        coEvery { validateSendAddress(any(), any()) } answers { secondArg<String>().isNotBlank() }
        coEvery { observeTransferFee(any()) } returns flowOf(BigDecimal("0.25"))
        coEvery { getPhishingInfo(any()) } returns null
        coEvery { tryReadSoraFormat(any()) } returns null
        coEvery { extractTonAddress(any()) } returns null
    }
    private val validatedPlanks = CopyOnWriteArrayList<BigInteger>()
    private val validator = mockk<ValidateTransferUseCase> {
        coEvery { validateTransfer(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            validatedPlanks += firstArg<BigInteger>()
            Result.success(TransferValidationResult.Valid)
        }
        coEvery { validateExistentialDeposit(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            Result.success(TransferValidationResult.Valid)
    }
    private val drafts = CopyOnWriteArrayList<TransferDraft>()
    private val router = mockk<WalletRouter>(relaxed = true) {
        every { openSendConfirm(any(), any(), any(), any(), any()) } answers { drafts += firstArg<TransferDraft>() }
    }
    private val constants = mockk<WalletConstants> { coEvery { tip(any()) } returns BigInteger.ONE }
    private val address = mockk<CurrentAccountAddressUseCase> { coEvery { this@mockk(any()) } returns WalletTestModels.ALICE }
    // Half of the balance, with more decimals than the field shows.
    private val quick = mockk<QuickInputsUseCase> {
        coEvery { calculateTransfersQuickInputs(any(), any()) } returns mapOf(0.5 to BigDecimal("40.1234567"))
    }
    private var model: SendSetupViewModel? = null

    @After
    fun dispose() {
        val vm = model ?: return
        val job = vm.viewModelScope.coroutineContext.job
        vm.viewModelScope.cancel()
        await { job.isCompleted }
    }

    private fun model(): SendSetupViewModel = SendSetupViewModel(
        SendSharedState(), SavedStateHandle(mapOf(SendSetupFragment.KEY_PAYLOAD to AssetPayload(config.chainId, config.id))),
        resources, wallet, mockk(relaxed = true),
        object : ExistentialDepositUseCase {
            override suspend fun invoke(chainAsset: jp.co.soramitsu.core.models.Asset) = Result.success(BigInteger.ONE)
        },
        constants, router, mockk(relaxed = true), mockk(relaxed = true), address, validator, quick
    ).also { model = it }

    @Test
    fun `a quick amount sends exactly the amount the field shows`() {
        val vm = model()
        await { vm.state.value.feeInfoState.feeAmount != null }
        vm.onAddressInput(WalletTestModels.BOB)
        vm.onQuickAmountInput(0.5)
        await { vm.state.value.amountInputState.tokenAmount.signum() > 0 && vm.state.value.buttonState.enabled }
        val shown = vm.state.value.amountInputState.tokenAmount

        vm.onNextClick()
        await { drafts.isNotEmpty() }

        assertEquals(listOf(shown.movePointRight(config.precision).toBigIntegerExact()), validatedPlanks.toList())
        assertEquals(0, drafts.single().amount.compareTo(shown))
        // Rounded down: never more than the computed half.
        assertEquals(BigDecimal("40.12345"), shown)
    }

    @Test
    fun `an amount with more decimals than the asset is validated and reviewed as it is sent`() {
        val vm = model()
        await { vm.state.value.feeInfoState.feeAmount != null }
        vm.onAddressInput(WalletTestModels.BOB)
        // Three decimals past the asset's precision, ending in a digit that rounds up when halved.
        val entered = BigDecimal("1." + "1".repeat(config.precision) + "999")
        vm.onAmountInput(entered)
        await { vm.state.value.buttonState.enabled }

        vm.onNextClick()
        await { drafts.isNotEmpty() }

        val sent = BigDecimal("1." + "1".repeat(config.precision))
        assertEquals(listOf(sent.movePointRight(config.precision).toBigIntegerExact()), validatedPlanks.toList())
        assertEquals(0, drafts.single().amount.compareTo(sent))
    }

    @Test
    fun `a cut amount carries no trailing zeros into the review`() {
        val vm = model()
        await { vm.state.value.feeInfoState.feeAmount != null }
        vm.onAddressInput(WalletTestModels.BOB)
        // Cut to the asset's precision, this is a whole 20: the review gets 20, not 20.000…, and never 2E+1.
        vm.onAmountInput(BigDecimal("20." + "0".repeat(config.precision) + "9"))
        await { vm.state.value.buttonState.enabled }

        vm.onNextClick()
        await { drafts.isNotEmpty() }

        assertEquals(BigDecimal("20"), drafts.single().amount)
        assertEquals("20", drafts.single().amount.toPlainString())
        assertEquals(listOf(BigDecimal("20").movePointRight(config.precision).toBigIntegerExact()), validatedPlanks.toList())
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        do {
            main.dispatcher.scheduler.runCurrent()
            if (condition()) return
            Thread.sleep(10)
        } while (System.currentTimeMillis() < deadline)
        assertTrue("View-model condition did not complete", condition())
    }
}
