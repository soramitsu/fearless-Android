package jp.co.soramitsu.polkaswap.impl.presentation.swap_preview

import android.app.Activity
import android.content.Context
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import java.math.BigInteger
import java.time.Duration
import jp.co.soramitsu.common.compose.component.GradientIconState
import jp.co.soramitsu.common.feedback.TransferSeal
import jp.co.soramitsu.feature_polkaswap_impl.R
import jp.co.soramitsu.polkaswap.api.domain.SwapScope
import jp.co.soramitsu.polkaswap.api.models.Market
import jp.co.soramitsu.polkaswap.api.models.WithDesired
import jp.co.soramitsu.polkaswap.api.presentation.PolkaswapRouter
import jp.co.soramitsu.polkaswap.api.presentation.models.SwapDetailsParcelModel
import jp.co.soramitsu.polkaswap.api.presentation.models.SwapDetailsViewState
import jp.co.soramitsu.polkaswap.impl.FragmentHiltShim
import jp.co.soramitsu.polkaswap.impl.ShimApplication
import jp.co.soramitsu.polkaswap.impl.data.SwapOutcome
import jp.co.soramitsu.polkaswap.impl.data.SwapReceipt
import jp.co.soramitsu.polkaswap.impl.data.SwapSubmissions
import jp.co.soramitsu.polkaswap.impl.idleMainUntil
import jp.co.soramitsu.polkaswap.impl.launchHost
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraMainChainId
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(application = ShimApplication::class)
class SwapPreviewFragmentTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val router = mockk<PolkaswapRouter>(relaxed = true)
    private val icon = GradientIconState.Local(R.drawable.ic_fearless_logo)
    private val details = SwapDetailsViewState(
        "0x01", "0x02", "XOR", "VAL", icon, icon, "2 XOR", "7.5 VAL", "7 VAL", "$14", "3.75", "0.26", "Minimum received", "XOR ➝ VAL"
    )
    private val review = SwapScope(7L, soraMainChainId, "07".repeat(32))
    private val submissions = mockk<SwapSubmissions> {
        coEvery { selection(soraMainChainId) } returns review
        coEvery { pending(review) } returns null
    }
    private val parcel = SwapDetailsParcelModel(
        BigInteger.TEN, Market.SMART, WithDesired.INPUT, 0, BigInteger.ONE, SwapDetailsViewState.NetworkFee("XOR", "0.01 XOR", null), review
    )

    @After fun tearDown() {
        FragmentHiltShim.reset()
        TransferSeal.clear()
    }

    @Test fun previewShowsTheQuoteFromItsArgumentsAndTheArrowCancelsOnce() {
        FragmentHiltShim.viewModel(SwapPreviewViewModel::class) { handle -> SwapPreviewViewModel(router, mockk(), handle, submissions) }
        val host = launchHost()
        val fragment = SwapPreviewFragment().apply { arguments = SwapPreviewFragment.getBundle(details, parcel) }
        host.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
        idleMainUntil { fragment.view != null }

        compose.onNodeWithText("7.5 VAL").assertExists()
        compose.onNodeWithText(context.getString(R.string.common_confirm)).assertExists()

        compose.onNodeWithContentDescription(context.getString(R.string.ux_back)).performClick()
        host.onBackPressedDispatcher.onBackPressed()

        // The arrow closes the preview once; a following system Back does not answer twice.
        verify(exactly = 1) { router.backWithResult(SwapPreviewFragment.KEY_SWAP_DETAILS_RESULT to Activity.RESULT_CANCELED) }
        assertTrue(fragment.viewModel.isClosing)
    }

    @Test fun restoredPreviewChecksOnlyAndClosesAfterTheFinalResultIsSeen() {
        // AccentButton ignores taps inside its debounce window, including at emulator time zero.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        val previous = SwapReceipt(review, "attempt", "0x" + "55".repeat(32), SwapOutcome.UNKNOWN)
        val included = previous.copy(outcome = SwapOutcome.INCLUDED)
        coEvery { submissions.pending(review) } returns previous
        coEvery { submissions.checkStatus(previous) } returns included
        coEvery { submissions.dismiss(included) } returns Unit
        FragmentHiltShim.viewModel(SwapPreviewViewModel::class) { handle -> SwapPreviewViewModel(router, mockk(), handle, submissions) }
        val host = launchHost()
        val fragment = SwapPreviewFragment().apply { arguments = SwapPreviewFragment.getBundle(details, parcel) }
        host.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
        idleMainUntil { fragment.view != null }
        compose.onNodeWithText(context.getString(R.string.common_confirm)).assertDoesNotExist()
        compose.onNodeWithText(previous.hash).assertExists()
        compose.onNodeWithText(context.getString(R.string.signing_check_transaction)).performClick()
        coVerify(exactly = 1) { submissions.checkStatus(previous) }
        idleMainUntil { fragment.viewModel.recovery.state.value.receipt == included }
        compose.onNodeWithText(context.getString(R.string.swap_status_included)).assertExists()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        compose.onNodeWithText(context.getString(R.string.common_done)).performClick()
        coVerify(exactly = 1) { submissions.dismiss(included) }
        verify { router.backWithResult(SwapPreviewFragment.KEY_SWAP_DETAILS_RESULT to Activity.RESULT_FIRST_USER) }
        verify(exactly = 0) { router.openOperationSuccess(any(), any()) }
    }

    @Test fun systemBackCancelsThePreview() {
        FragmentHiltShim.viewModel(SwapPreviewViewModel::class) { handle -> SwapPreviewViewModel(router, mockk(), handle, submissions) }
        val host = launchHost()
        val fragment = SwapPreviewFragment().apply { arguments = SwapPreviewFragment.getBundle(details, parcel) }
        host.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
        idleMainUntil { fragment.view != null }

        host.onBackPressedDispatcher.onBackPressed()

        verify(exactly = 1) { router.backWithResult(SwapPreviewFragment.KEY_SWAP_DETAILS_RESULT to Activity.RESULT_CANCELED) }
    }
}
