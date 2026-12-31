package jp.co.soramitsu.wallet.impl.presentation.send.confirm

import java.math.BigDecimal
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import jp.co.soramitsu.common.compose.theme.fw.FwSealBreakOverlay
import jp.co.soramitsu.common.compose.theme.fw.FwTransferSeal
import jp.co.soramitsu.common.feedback.TransferSeal
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.valentinilk.shimmer.shimmer
import jp.co.soramitsu.common.compose.component.AccentButton
import jp.co.soramitsu.common.compose.component.BottomSheetScreen
import jp.co.soramitsu.common.compose.component.ButtonViewState
import jp.co.soramitsu.common.compose.component.FullScreenLoading
import jp.co.soramitsu.common.compose.component.GradientIcon
import jp.co.soramitsu.common.compose.component.H1
import jp.co.soramitsu.common.compose.component.H2
import jp.co.soramitsu.common.compose.component.InfoTable
import jp.co.soramitsu.common.compose.component.MarginVertical
import jp.co.soramitsu.common.compose.component.TitleValueViewState
import jp.co.soramitsu.common.compose.component.ToolbarBottomSheet
import jp.co.soramitsu.common.compose.theme.FearlessTheme
import jp.co.soramitsu.common.compose.theme.black2
import jp.co.soramitsu.common.compose.theme.colorAccentDark
import jp.co.soramitsu.common.compose.theme.fw.FwRestyle
import jp.co.soramitsu.common.compose.theme.fw.FwSurface
import jp.co.soramitsu.feature_wallet_impl.R

data class ConfirmSendViewState(
    val chainIconUrl: String?,
    val networkInfoItem: TitleValueViewState? = null,
    val fromInfoItem: TitleValueViewState? = null,
    val toInfoItem: TitleValueViewState? = null,
    val memoInfoItem: TitleValueViewState? = null,
    val amountInfoItem: TitleValueViewState? = null,
    val tipInfoItem: TitleValueViewState? = null,
    val feeInfoItem: TitleValueViewState? = null,
    val accountCreationInfoItem: TitleValueViewState? = null,
    val feeRateInfoItem: TitleValueViewState? = null,
    val buttonState: ButtonViewState,
    val reviewedEvmFee: BigDecimal? = null,
    val pendingEvmHash: String? = null,
    val isLoading: Boolean = false,
    val nativeReview: Boolean = false,
    @DrawableRes val iconOverrideResId: Int? = null
) {
    companion object {
        const val CODE_WARNING_CLICK = 3
        const val CODE_CHECK_TRANSACTION = 4

        val default = ConfirmSendViewState(
            "",
            buttonState = ButtonViewState("", false)
        )
    }

    val tableItems = listOf(
        networkInfoItem,
        fromInfoItem,
        toInfoItem,
        memoInfoItem,
        amountInfoItem,
        tipInfoItem,
        feeInfoItem,
        accountCreationInfoItem,
        feeRateInfoItem
    ).mapNotNull { it }
}

interface ConfirmSendScreenInterface {
    fun copyRecipientAddressClicked()
    fun onNextClick()
    fun confirmFee(reviewedFee: BigDecimal?) = onNextClick()
    fun onNavigationClick()
    fun onItemClick(code: Int)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ConfirmSendContent(
    state: ConfirmSendViewState,
    callback: ConfirmSendScreenInterface
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val seal by TransferSeal.record.collectAsState()
    // The seal takes the full-screen loader's place (brand kit SPEC v4 part 3), 176 dp; a failure breaks it
    // over the screen while the app's own error appears, exactly as before.
    Box(Modifier.fillMaxSize()) {
    FullScreenLoading(
        isLoading = state.isLoading,
        contentAlignment = Alignment.BottomStart,
        indicator = if (seal.readyAtMs != null) ({ FwTransferSeal(seal) }) else null
    ) {
        BottomSheetScreen {
            Box(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    ToolbarBottomSheet(
                        title = stringResource(id = R.string.common_preview),
                        onNavigationClick = callback::onNavigationClick
                    )

                    MarginVertical(margin = 24.dp)

                    if (state.iconOverrideResId != null) {
                        GradientIcon(
                            iconRes = state.iconOverrideResId,
                            color = colorAccentDark,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        )
                    } else if (state.chainIconUrl.isNullOrEmpty()) {
                        GradientIcon(
                            iconRes = R.drawable.ic_fearless_logo,
                            color = colorAccentDark,
                            modifier = Modifier
                                .align(Alignment.CenterHorizontally)
                                .then(if (FwRestyle.isEnabled(FwSurface.Signing)) Modifier else Modifier.shimmer())
                        )
                    } else {
                        GradientIcon(
                            icon = state.chainIconUrl,
                            color = colorAccentDark,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        )
                    }
                    MarginVertical(margin = 16.dp)
                    H2(
                        text = stringResource(id = R.string.sending),
                        color = black2,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                    MarginVertical(margin = 8.dp)
                    H1(
                        text = state.amountInfoItem?.value.orEmpty(),
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                    MarginVertical(margin = 24.dp)
                    val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.3f
                    val network = state.networkInfoItem
                    if (state.nativeReview || state.reviewedEvmFee != null) {
                        ExactSendReviewTable(state.tableItems, callback::onItemClick)
                    } else if (largeText && network != null) {
                        jp.co.soramitsu.common.compose.component.BackgroundCornered(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp)) {
                                jp.co.soramitsu.common.compose.component.B2(text = network.title.orEmpty(), color = black2)
                                jp.co.soramitsu.common.compose.component.H3(text = network.value.orEmpty())
                            }
                        }
                        MarginVertical(8.dp)
                        InfoTable(items = state.tableItems.drop(1), onItemClick = callback::onItemClick)
                    } else InfoTable(items = state.tableItems, onItemClick = callback::onItemClick)
                    MarginVertical(margin = 12.dp)

                    state.pendingEvmHash?.let { hash ->
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            jp.co.soramitsu.common.compose.component.B2(text = hash)
                        }
                        androidx.compose.material.TextButton(
                            enabled = !state.isLoading,
                            onClick = { callback.onItemClick(ConfirmSendViewState.CODE_CHECK_TRANSACTION) }
                        ) {
                            jp.co.soramitsu.common.compose.component.B2(text = stringResource(R.string.signing_check_transaction))
                        }
                    }
                    val isInitialLoading = state.feeInfoItem == null
                    val identityReady = !state.nativeReview || listOf(state.networkInfoItem, state.fromInfoItem, state.toInfoItem, state.amountInfoItem)
                        .all { !it?.value.isNullOrBlank() }
                    AccentButton(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        text = state.buttonState.text.takeIf { isInitialLoading.not() }.orEmpty(),
                        enabled = state.buttonState.enabled && !isInitialLoading && identityReady,
                        loading = isInitialLoading,
                        onClick = {
                            keyboardController?.hide()
                            if (state.reviewedEvmFee != null) callback.confirmFee(state.reviewedEvmFee) else callback.onNextClick()
                        }
                    )

                    MarginVertical(margin = 12.dp)
                }
            }
        }
    }
    FwSealBreakOverlay(seal)
    }
}

@Preview
@Composable
private fun ConfirmSendPreview() {
    val state = ConfirmSendViewState(
        chainIconUrl = "",
        fromInfoItem = TitleValueViewState(
            title = "From",
            value = "My Awesome Wallet",
            additionalValue = "EBN4KURhvkEBN4KURhvkEBN4KURhvkEBN4KURhvk"
        ),
        toInfoItem = TitleValueViewState(
            title = "To",
            value = "EBN4KURhvkEBN4KURhvkEBN4KURhvkEBN4KURhvk"
        ),
        amountInfoItem = TitleValueViewState(
            title = "Amount",
            value = "100 KSM",
            additionalValue = "EBN4KURhvkEBN4KURhvkEBN4KURhvkEBN4KURhvk"
        ),
        tipInfoItem = null,
//        tipInfoItem = TitleValueViewState(
//            title = "Tip",
//            value = "2 KSM",
//            additionalValue = "\$3,35"
//        ),
        feeInfoItem = TitleValueViewState(
            title = "Fee",
            value = "3 KSM",
            additionalValue = "\$5,05"
        ),
        buttonState = ButtonViewState("Continue", true)
    )

    val emptyCallback = object : ConfirmSendScreenInterface {
        override fun onNavigationClick() {}
        override fun copyRecipientAddressClicked() {}
        override fun onNextClick() {}
        override fun onItemClick(code: Int) {}
    }

    FearlessTheme {
        ConfirmSendContent(
            state = state,
            callback = emptyCallback
        )
    }
}
