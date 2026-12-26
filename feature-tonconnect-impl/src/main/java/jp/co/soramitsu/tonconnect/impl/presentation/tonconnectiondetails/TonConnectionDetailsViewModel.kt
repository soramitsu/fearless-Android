package jp.co.soramitsu.tonconnect.impl.presentation.tonconnectiondetails

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.impl.presentation.account.mixin.impl.AccountListingProvider.Companion.mapMetaAccountToUi
import jp.co.soramitsu.common.address.AddressIconGenerator
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.compose.component.InfoItemSetViewState
import jp.co.soramitsu.common.compose.component.InfoItemViewState
import jp.co.soramitsu.common.compose.component.SelectorState
import jp.co.soramitsu.common.compose.component.WalletNameItemViewState
import jp.co.soramitsu.common.data.network.config.ProductFeatureToggleStore
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.utils.inBackground
import jp.co.soramitsu.common.utils.mapList
import jp.co.soramitsu.feature_tonconnect_impl.R
import jp.co.soramitsu.tonconnect.api.domain.TonConnectInteractor
import jp.co.soramitsu.tonconnect.api.domain.TonConnectRouter
import jp.co.soramitsu.tonconnect.api.model.AppEntity
import jp.co.soramitsu.tonconnect.api.model.BridgeError
import jp.co.soramitsu.tonconnect.api.model.JsonBuilder
import jp.co.soramitsu.tonconnect.api.model.TONProof
import jp.co.soramitsu.tonconnect.api.model.TonSwapTestnet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class TonConnectionDetailsViewModel @Inject constructor(
    private val accountInteractor: AccountInteractor,
    private val tonConnectInteractor: TonConnectInteractor,
    private val tonConnectRouter: TonConnectRouter,
    private val resourceManager: ResourceManager,
    private val accountRepository: AccountRepository,
    private val iconGenerator: AddressIconGenerator,
    private val featureToggles: ProductFeatureToggleStore,
    savedStateHandle: SavedStateHandle
) : TonConnectionDetailsScreenInterface, BaseViewModel() {

    private val app: AppEntity = savedStateHandle[TonConnectionDetailsFragment.TON_CONNECTION_APP_KEY] ?: error("No connection info provided")
    private val proofPayload: String? = savedStateHandle[TonConnectionDetailsFragment.TON_PROOF_PAYLOAD_KEY]

    private val selectedWalletId = MutableStateFlow<Long?>(null)
    private val testnetOnly = TonSwapTestnet.isOrigin(app.url)
    private val selectedTestnet = MutableStateFlow(testnetOnly)
    private val isApproving = MutableStateFlow(false)
    private val isRejecting = MutableStateFlow(false)

    private val accountsFlow = accountInteractor.lightMetaAccountsFlow()
        .map { list -> list.filter { it.tonPublicKey != null } }
        .mapList {
            mapMetaAccountToUi(
                it,
                iconGenerator,
                AddressIconGenerator.SIZE_BIG
            )
        }

    private val walletItemsFlow: SharedFlow<List<WalletNameItemViewState>> = combine(accountsFlow, selectedWalletId) { accounts, selectedWalletId ->
        accounts.map {
            WalletNameItemViewState(
                id = it.id,
                title = it.name,
                isSelected = if (selectedWalletId == null) it.isSelected else it.id == selectedWalletId,
                walletIcon = it.picture.value
            )
        }
    }
        .inBackground()
        .share()

    val state: StateFlow<TonConnectionDetailsViewState> = combine(
        walletItemsFlow,
        isApproving,
        isRejecting,
        selectedTestnet
    ) { walletItems, isApproving, isRejecting, testnet ->
        val chain = tonConnectInteractor.getChain(testnet)

        val requiredNetworksSelectorState = SelectorState(
            title = resourceManager.getString(R.string.connection_required_networks),
            subTitle = chain.name,
            iconUrl = chain.icon,
            actionIcon = null,
            clickable = false
        )

        val reviewDappInfo = InfoItemSetViewState(
            title = resourceManager.getString(R.string.tc_review_dapp_title),
            infoItems = listOf(
                InfoItemViewState(
                    title = resourceManager.getString(R.string.tc_service_address),
                    subtitle = app.url
                )
            )
        )

        TonConnectionDetailsViewState(
            appInfo = app,
            reviewDappInfo = reviewDappInfo,
            requiredNetworksSelectorState = requiredNetworksSelectorState,
            wallets = walletItems,
            approving = isApproving,
            rejecting = isRejecting,
            testnet = testnet,
            canChangeNetwork = !testnetOnly
        )
    }.stateIn(this, SharingStarted.Eagerly, TonConnectionDetailsViewState.default)

    init {
        launch {
            val initialSelectedWalletId = accountRepository.getSelectedLightMetaAccount().id
            selectedWalletId.value = initialSelectedWalletId
        }
        if (isProofPaused()) showSigningPaused()
    }

    // A connection that asks for ton_proof needs a signature, which a remote kill switch can pause.
    private fun isProofPaused() = proofPayload != null && !featureToggles.tonDappSigningEnabled

    private fun showSigningPaused() {
        showError(
            title = resourceManager.getString(R.string.signing_paused_title),
            message = resourceManager.getString(R.string.signing_refused_paused),
            positiveButtonText = resourceManager.getString(R.string.common_close),
            positiveClick = ::onClose,
            onBackClick = ::onClose
        )
    }

    override fun onClose() {
        viewModelScope.launch(Dispatchers.Main) {
            tonConnectRouter.backWithResult(TonConnectionDetailsFragment.TON_CONNECT_RESULT_KEY to JsonBuilder.connectEventError(BridgeError.USER_DECLINED_TRANSACTION).toString())
        }
    }

    override fun onTestnetChanged(testnet: Boolean) {
        if (!testnetOnly && !isApproving.value && !isRejecting.value) selectedTestnet.value = testnet
    }

    override fun onApproveClick() {
        if (WalletSessionLock.isLocked()) return
        val selectedWalletId = selectedWalletId.value ?: return
        // Do not approve a network while its name is still being loaded.
        val testnet = state.value.testnet
        if (isApproving.value || isRejecting.value || selectedTestnet.value != testnet) return
        isApproving.value = true

        launch {
            val wallet = accountRepository.getMetaAccount(selectedWalletId)
            val tonPublicKey = wallet.tonPublicKey
            if (tonPublicKey == null) {
                showError("There is no ton account for this wallet")
                tonConnectRouter.backWithResult(TonConnectionDetailsFragment.TON_CONNECT_RESULT_KEY to JsonBuilder.connectEventError(BridgeError.UNKNOWN).toString())
                return@launch
            }

            // Checked again right before signing: the switch may have been vetoed while the request was shown.
            if (isProofPaused()) {
                isApproving.value = false
                showSigningPaused()
                return@launch
            }

            @Suppress("SwallowedException")
            val proof: TONProof.Result? = proofPayload?.let {
                try {
                    tonConnectInteractor.requestProof(selectedWalletId, app, proofPayload, testnet)
                } catch (e: Exception) {
                    tonConnectRouter.backWithResult(TonConnectionDetailsFragment.TON_CONNECT_RESULT_KEY to JsonBuilder.connectEventError(BridgeError.BAD_REQUEST).toString())
                    return@launch
                }
            }

            val json = JsonBuilder.connectEventSuccess(tonPublicKey, proof, null, testnet)

            tonConnectRouter.backWithResult(TonConnectionDetailsFragment.TON_CONNECT_RESULT_KEY to json.toString())
        }
    }

    override fun onRejectClicked() {
        if (isRejecting.value) return
        isRejecting.value = true

        onClose()
    }

    override fun onWalletSelected(item: WalletNameItemViewState) {
        selectedWalletId.value = item.id
    }
}
