package jp.co.soramitsu.tonconnect.impl.presentation.tonsignrequest

import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import com.google.android.material.bottomsheet.BottomSheetBehavior
import dagger.hilt.android.AndroidEntryPoint
import jp.co.soramitsu.common.base.BaseComposeBottomSheetDialogFragment
import jp.co.soramitsu.common.navigation.KeepSheetOpenOnBack
import jp.co.soramitsu.tonconnect.api.model.DappModel
import jp.co.soramitsu.tonconnect.api.model.TonConnectSignRequest

@AndroidEntryPoint
class TonSignRequestFragment : BaseComposeBottomSheetDialogFragment<TonSignRequestViewModel>() {

    override val viewModel: TonSignRequestViewModel by viewModels()

    override val secureSurface = true

    @Composable
    override fun Content(padding: PaddingValues) {
        val state by viewModel.state.collectAsState()
        // Same as the close icon: the dApp is told the request was declined. Material could only collapse the sheet.
        BackHandler(onBack = viewModel::onClose)
        KeepSheetOpenOnBack(submitting = (state as? TonSignPreviewViewState)?.loading == true)
        TonSignRequestFlow(
            state = state,
            callback = viewModel,
            previewCallback = viewModel
        )
    }

    override fun setupBehavior(behavior: BottomSheetBehavior<FrameLayout>) {
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        // The review scrolls within the sheet. A settling sheet must not intercept the next tap.
        behavior.isDraggable = false
        behavior.isHideable = false
        behavior.skipCollapsed = true
    }

    companion object {
        const val DAPP_KEY = "dapp_key"
        const val METHOD_KEY = "method_key"
        const val TON_SIGN_REQUEST_KEY = "ton_sign_request_key"
        const val TON_SIGN_RESULT_KEY = "ton_sign_result_key"

        fun getBundle(
            dapp: DappModel,
            method: String,
            request: TonConnectSignRequest
        ) = bundleOf(
            DAPP_KEY to dapp,
            METHOD_KEY to method,
            TON_SIGN_REQUEST_KEY to request
        )
    }
}
