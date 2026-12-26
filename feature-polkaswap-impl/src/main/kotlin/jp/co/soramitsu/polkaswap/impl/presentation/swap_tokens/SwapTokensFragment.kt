package jp.co.soramitsu.polkaswap.impl.presentation.swap_tokens

import android.graphics.Rect
import android.os.Bundle
import android.view.View
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.ModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import dagger.hilt.android.AndroidEntryPoint
import jp.co.soramitsu.common.base.BaseComposeFragment
import jp.co.soramitsu.common.compose.component.BottomSheetScreen
import jp.co.soramitsu.common.presentation.ErrorDialog
import jp.co.soramitsu.common.presentation.InfoDialog
import jp.co.soramitsu.feature_polkaswap_impl.R
import jp.co.soramitsu.polkaswap.impl.presentation.SwapRecoveryContent

@AndroidEntryPoint
class SwapTokensFragment : BaseComposeFragment<SwapTokensViewModel>() {

    companion object {

        const val KEY_SELECTED_CHAIN_ID = "KEY_SELECTED_CHAIN_ID"
        const val KEY_SELECTED_ASSET_FROM_ID = "KEY_SELECTED_ASSET_FROM_ID"
        const val KEY_SELECTED_ASSET_TO_ID = "KEY_SELECTED_ASSET_TO_ID"

        fun getBundle(selectedChainId: String?, assetIdFrom: String?, assetIdTo: String?) = bundleOf(
            KEY_SELECTED_CHAIN_ID to selectedChainId,
            KEY_SELECTED_ASSET_FROM_ID to assetIdFrom,
            KEY_SELECTED_ASSET_TO_ID to assetIdTo
        )
    }

    override val viewModel: SwapTokensViewModel by viewModels()

    @OptIn(ExperimentalMaterialApi::class)
    @Composable
    override fun Content(
        padding: PaddingValues,
        scrollState: ScrollState,
        modalBottomSheetState: ModalBottomSheetState
    ) {
        BottomSheetScreen {
            SwapRecoveryContent(viewModel.recovery, viewModel::onBackClick) {
                val state by viewModel.state.collectAsState()
                SwapTokensContent(
                    state = state,
                    callbacks = viewModel
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.recovery.refresh()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        view.viewTreeObserver.addOnGlobalLayoutListener {
            val r = Rect()
            // r will be populated with the coordinates of your view that area still visible.
            view.getWindowVisibleDisplayFrame(r)
            val heightDiff: Int = view.rootView.height - (r.bottom - r.top)

            // if more than 100 pixels, its probably a keyboard...
            viewModel.setSoftKeyboardOpen(heightDiff > 500)
        }

        viewModel.showMarketsWarningEvent.observeEvent {
            val res = requireContext()
            ErrorDialog(
                title = res.getString(R.string.polkaswap_market_alert_title),
                message = res.getString(R.string.polkaswap_market_alert_message),
                positiveButtonText = res.getString(R.string.polkaswap_market_alert_positive_button),
                positiveClick = { viewModel.marketAlertConfirmed() },
                negativeButtonText = res.getString(R.string.common_cancel)
            ).show(childFragmentManager)
        }

        viewModel.showTooltipEvent.observeEvent {
            InfoDialog(
                title = it.first,
                message = it.second
            ).show(childFragmentManager)
        }
    }

}
