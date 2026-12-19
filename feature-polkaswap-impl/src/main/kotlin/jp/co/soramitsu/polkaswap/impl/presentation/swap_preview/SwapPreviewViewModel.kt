package jp.co.soramitsu.polkaswap.impl.presentation.swap_preview

import android.app.Activity
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.feedback.TransferSeal
import jp.co.soramitsu.core.utils.orZero
import jp.co.soramitsu.polkaswap.api.domain.PolkaswapInteractor
import jp.co.soramitsu.polkaswap.api.models.Market
import jp.co.soramitsu.polkaswap.api.models.backStrings
import jp.co.soramitsu.polkaswap.api.models.toFilters
import jp.co.soramitsu.polkaswap.api.presentation.PolkaswapRouter
import jp.co.soramitsu.polkaswap.api.presentation.models.SwapDetailsParcelModel
import jp.co.soramitsu.polkaswap.api.presentation.models.SwapDetailsViewState
import jp.co.soramitsu.polkaswap.impl.data.PreviousSwap
import jp.co.soramitsu.polkaswap.impl.data.SwapSubmissions
import jp.co.soramitsu.polkaswap.impl.presentation.SwapRecovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class SwapPreviewViewModel @Inject constructor(
    private val polkaswapRouter: PolkaswapRouter,
    private val polkaswapInteractor: PolkaswapInteractor,
    savedStateHandle: SavedStateHandle,
    private val submissions: SwapSubmissions
) : BaseViewModel(), SwapPreviewCallbacks {

    private val swapDetailsViewState = savedStateHandle.get<SwapDetailsViewState>(SwapPreviewFragment.KEY_SWAP_DETAILS)!!
    private val swapDetailsParcelModel = savedStateHandle.get<SwapDetailsParcelModel>(SwapPreviewFragment.KEY_SWAP_DETAILS_PARCEL)!!

    internal val recovery = SwapRecovery(
        submissions,
        viewModelScope,
        selection = {
            val reviewed = checkNotNull(swapDetailsParcelModel.review)
            check(submissions.selection(reviewed.chainId) == reviewed)
            reviewed
        },
        onDismissed = { onClose(Activity.RESULT_FIRST_USER) }
    )

    var isClosing = false
        private set

    init {
        // A seal left by an earlier operation never shows on this screen's loader.
        TransferSeal.clear()
    }

    val state =
        MutableStateFlow(SwapPreviewState(swapDetailsViewState = swapDetailsViewState, networkFee = swapDetailsParcelModel.networkFee, isLoading = false))

    override fun onBackClick() = onDismiss()

    fun onDismiss() {
        // An in-flight submission cannot truthfully be reported as a canceled swap.
        if (!state.value.isLoading) {
            onClose(if (recovery.state.value.receipt == null) Activity.RESULT_CANCELED else Activity.RESULT_FIRST_USER)
        }
    }

    private fun onClose(resultValue: Int) {
        if (!isClosing) {
            isClosing = true

            polkaswapRouter.backWithResult(SwapPreviewFragment.KEY_SWAP_DETAILS_RESULT to resultValue)
        }
    }

    override fun onConfirmClick() {
        // Two taps may reach this callback before Compose draws the loading state.
        if (recovery.state.value.blocksSwap) return
        val review = swapDetailsParcelModel.review ?: return onDismiss()
        val preview = state.value
        if (isClosing || preview.isLoading || !state.compareAndSet(preview, preview.copy(isLoading = true))) return
        val markets = if (swapDetailsParcelModel.selectedMarket == Market.SMART) emptyList() else listOf(swapDetailsParcelModel.selectedMarket)
        viewModelScope.launch {
            // The interactor already moves the network operation to its worker dispatcher.
            val swapResult = TransferSeal.track(definiteFailure = { it !is PreviousSwap }) {
                polkaswapInteractor.swap(
                    dexId = swapDetailsParcelModel.dexId,
                    inputAssetId = swapDetailsViewState.fromTokenId,
                    outputAssetId = swapDetailsViewState.toTokenId,
                    amount = swapDetailsParcelModel.amount,
                    limit = swapDetailsParcelModel.minMax.orZero(),
                    filter = markets.toFilters(),
                    markets = markets.backStrings(),
                    desired = swapDetailsParcelModel.desired,
                    review = review
                )
            }
            swapResult.fold(
                onSuccess = {
                    onClose(Activity.RESULT_OK)
                    polkaswapRouter.openOperationSuccess(it, chainId = review.chainId)
                },
                onFailure = {
                    state.value = state.value.copy(isLoading = false)
                    when (it) {
                        is PreviousSwap -> recovery.show(it.receipt)
                        is CancellationException -> recovery.refresh()
                        else -> showError(it)
                    }
                }
            )
        }
    }
}
