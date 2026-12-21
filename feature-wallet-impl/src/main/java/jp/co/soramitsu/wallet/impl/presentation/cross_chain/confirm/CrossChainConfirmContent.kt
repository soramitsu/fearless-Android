package jp.co.soramitsu.wallet.impl.presentation.cross_chain.confirm

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import jp.co.soramitsu.common.compose.theme.fw.FwSealBreakOverlay
import jp.co.soramitsu.common.compose.theme.fw.fwSealIndicator
import jp.co.soramitsu.common.feedback.TransferSeal
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.unit.dp
import jp.co.soramitsu.common.compose.component.AccentButton
import jp.co.soramitsu.common.compose.component.B1
import jp.co.soramitsu.common.compose.component.BottomSheetScreen
import jp.co.soramitsu.common.compose.component.ButtonViewState
import jp.co.soramitsu.common.compose.component.DoubleGradientIcon
import jp.co.soramitsu.common.compose.component.FullScreenLoading
import jp.co.soramitsu.common.compose.component.GrayButton
import jp.co.soramitsu.common.compose.component.GradientIconState
import jp.co.soramitsu.common.compose.component.H1
import jp.co.soramitsu.common.compose.component.H2
import jp.co.soramitsu.common.compose.component.InfoTable
import jp.co.soramitsu.common.compose.component.MarginVertical
import jp.co.soramitsu.common.compose.component.TitleValueViewState
import jp.co.soramitsu.common.compose.component.ToolbarBottomSheet
import jp.co.soramitsu.common.compose.theme.black2
import jp.co.soramitsu.common.submission.OutcomeOnScreen
import jp.co.soramitsu.feature_wallet_impl.R

data class CrossChainConfirmViewState(
    val originChainIcon: GradientIconData?,
    val destinationChainIcon: GradientIconData?,
    val fromInfoItem: TitleValueViewState? = null,
    val toInfoItem: TitleValueViewState? = null,
    val originNetworkItem: TitleValueViewState? = null,
    val destinationNetworkItem: TitleValueViewState? = null,
    val amountInfoItem: TitleValueViewState? = null,
    val tipInfoItem: TitleValueViewState? = null,
    val originFeeInfoItem: TitleValueViewState? = null,
    val destinationFeeInfoItem: TitleValueViewState? = null,
    val buttonState: ButtonViewState,
    val isLoading: Boolean = false,
    /** Present while an earlier transfer of this account is unsettled or was just settled. */
    val pendingMessage: String? = null,
    val pendingTransactionHash: String? = null,
    /** The full hash of the earlier transfer once [pendingMessage] says that it was included. */
    val includedTransactionHash: String? = null,
    /** Shown when this very transfer was already sent: sending it once more takes this explicit choice. */
    val sendAgainVisible: Boolean = false
) {
    companion object {
        const val CODE_WARNING_CLICK = 3

        val default = CrossChainConfirmViewState(
            originChainIcon = null,
            destinationChainIcon = null,
            buttonState = ButtonViewState("", false)
        )
    }

    val tableItems = listOf(
        fromInfoItem,
        toInfoItem,
        originNetworkItem,
        destinationNetworkItem,
        tipInfoItem,
        originFeeInfoItem,
        destinationFeeInfoItem
    ).mapNotNull { it }
}

interface CrossChainConfirmScreenInterface {
    fun copyRecipientAddressClicked()
    fun onNextClick()
    fun onSendAgainClick()
    fun onNavigationClick()
    fun onItemClick(code: Int)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun CrossChainConfirmContent(
    state: CrossChainConfirmViewState,
    callback: CrossChainConfirmScreenInterface
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    // The seal takes the loader's place while the transfer is submitted (brand kit SPEC v4 part 3); a definite
    // failure breaks it over the screen while the app's own error appears.
    val seal by TransferSeal.record.collectAsState()
    Box(Modifier.fillMaxSize()) {
    FullScreenLoading(
        isLoading = state.isLoading,
        contentAlignment = Alignment.BottomStart,
        indicator = fwSealIndicator(seal)
    ) {
        BottomSheetScreen {
            Column(Modifier.fillMaxSize()) {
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

                    if (state.originChainIcon != null && state.destinationChainIcon != null) {
                        DoubleGradientIcon(
                            leftImage = provideGradientIconState(state.originChainIcon),
                            rightImage = provideGradientIconState(state.destinationChainIcon)
                        )
                    }
                    MarginVertical(margin = 16.dp)
                    H2(
                        text = stringResource(id = R.string.sending),
                        color = black2,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                    MarginVertical(margin = 4.dp)
                    H1(
                        text = state.amountInfoItem?.value.orEmpty(),
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                    MarginVertical(margin = 24.dp)
                    InfoTable(items = state.tableItems, onItemClick = callback::onItemClick)
                    MarginVertical(margin = 12.dp)
                }

                Spacer(modifier = Modifier.weight(1f))

                Column {
                    OutcomeOnScreen(state.includedTransactionHash)
                    state.pendingMessage?.let { message ->
                        B1(
                            text = message,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                        )
                        state.pendingTransactionHash?.let { hash ->
                            MarginVertical(margin = 4.dp)
                            B1(
                                text = stringResource(id = R.string.pool_join_recovery_hash) + ": " + hash,
                                color = black2,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp)
                            )
                        }
                        MarginVertical(margin = 12.dp)
                    }
                    AccentButton(
                        state = state.buttonState,
                        onClick = {
                            keyboardController?.hide()
                            callback.onNextClick()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .height(48.dp)
                    )

                    if (state.sendAgainVisible) {
                        MarginVertical(margin = 8.dp)
                        GrayButton(
                            text = stringResource(id = R.string.cross_chain_send_again),
                            enabled = state.buttonState.enabled,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .height(48.dp),
                            onClick = callback::onSendAgainClick
                        )
                    }

                    MarginVertical(margin = 12.dp)
                }
            }
        }
    }
    FwSealBreakOverlay(seal)
    }
}

data class GradientIconData(
    val url: String?,
    val color: String?
)

private fun provideGradientIconState(gradientIconData: GradientIconData): GradientIconState {
    return if (gradientIconData.url == null) {
        GradientIconState.Local(
            res = R.drawable.ic_fearless_logo
        )
    } else {
        GradientIconState.Remote(
            url = gradientIconData.url,
            color = gradientIconData.color
        )
    }
}
