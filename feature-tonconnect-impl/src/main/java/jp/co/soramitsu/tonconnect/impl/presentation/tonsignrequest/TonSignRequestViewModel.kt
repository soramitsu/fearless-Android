package jp.co.soramitsu.tonconnect.impl.presentation.tonsignrequest

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dagger.hilt.android.lifecycle.HiltViewModel
import jp.co.soramitsu.account.api.domain.interfaces.TotalBalanceUseCase
import jp.co.soramitsu.account.api.domain.model.TotalBalance
import jp.co.soramitsu.account.api.presentation.account.CapturedPortfolioDetail
import jp.co.soramitsu.account.api.presentation.account.admitRequestPortfolio
import jp.co.soramitsu.account.api.presentation.account.capturedPortfolioDetailFlow
import jp.co.soramitsu.account.api.presentation.account.withAllHoldings
import jp.co.soramitsu.common.address.AddressIconGenerator
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.compose.component.GradientIconState
import jp.co.soramitsu.common.compose.component.InfoItemViewState
import jp.co.soramitsu.common.compose.component.SigningSummaryViewState
import jp.co.soramitsu.common.compose.component.TitleValueViewState
import jp.co.soramitsu.common.compose.component.WalletItemViewState
import jp.co.soramitsu.common.compose.component.WalletNameItemViewState
import jp.co.soramitsu.common.data.network.config.ProductFeatureToggleStore
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.model.WalletEcosystem
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.sendGateMessage
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.coredb.model.ConnectionSource
import jp.co.soramitsu.feature_tonconnect_impl.R
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.tonconnect.api.domain.TonConnectInteractor
import jp.co.soramitsu.tonconnect.api.domain.TonConnectRouter
import jp.co.soramitsu.tonconnect.api.model.DappModel
import jp.co.soramitsu.tonconnect.api.model.TonConnectSignRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.net.URL
import javax.inject.Inject

@HiltViewModel
class TonSignRequestViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val featureToggles: ProductFeatureToggleStore,
    private val getTotalBalance: TotalBalanceUseCase,
    private val tonConnectRouter: TonConnectRouter,
    private val resourceManager: ResourceManager,
    private val addressIconGenerator: AddressIconGenerator,
    private val tonConnectInteractor: TonConnectInteractor,
    private val summaries: TonSignRequestSummaries
) : TonSignRequestScreenInterface, TonSignPreviewScreenInterface, BaseViewModel() {

    private val signRequest: TonConnectSignRequest =
        savedStateHandle[TonSignRequestFragment.TON_SIGN_REQUEST_KEY]
            ?: error("No sign request provided")
    private val dApp: DappModel =
        savedStateHandle[TonSignRequestFragment.DAPP_KEY] ?: error("No dApp info provided")
    private val method: String =
        savedStateHandle.get<String>(TonSignRequestFragment.METHOD_KEY).orEmpty()

    private var requestMetaId: Long? = null
    private var requestChainId: String? = null
    private var requestBindingInvalidated = false

    // Set once an earlier payment of the wallet is reported as gone through; this request is never signed from here.
    private var earlierSendWentThrough = false

    private var signed = false
    private var bindingRevision = 0L
    private var requestPortfolioSource: TotalBalance = TotalBalance.AwaitingSelection
        set(value) {
            val old = field as? TotalBalance.Ready
            // A quote or quantity refresh creates a new Ready with the same account and catalog.
            // Loading, revocation and every change of authority (including A → B → A) end a tap.
            if (old == null || value !is TotalBalance.Ready || old.meta !== value.meta ||
                !old.hasSameCatalog(value) || old.currencyId != value.currencyId || old.fiatSymbol != value.fiatSymbol
            ) {
                bindingRevision++
            }
            field = value
        }

    // The asset reader copies the map whenever balances change. Only the same chain
    // instances under exactly the same keys can keep a pending confirmation valid.
    private fun TotalBalance.Ready.hasSameCatalog(other: TotalBalance.Ready): Boolean {
        if (chainsById === other.chainsById) return true
        return chainsById.size == other.chainsById.size &&
            chainsById.all { (id, chain) -> other.chainsById[id] === chain }
    }

    private fun currentWallet(revision: Long, metaId: Long): TotalBalance.Ready? {
        if (revision != bindingRevision || requestBindingInvalidated || requestMetaId != metaId) return null
        return (requestPortfolioSource as? TotalBalance.Ready)?.takeIf { it.meta.id == metaId }
    }

    private var requestWalletItem = WalletItemViewState(
        id = 0,
        title = "",
        walletIcon = R.drawable.ic_wallet,
        isSelected = false
    ).withAllHoldings(TotalBalance.AwaitingSelection, resourceManager)

    val state: MutableStateFlow<TonSignRequestFlowState?> = MutableStateFlow(null)

    // What the request signs, decoded once its wallet is known. Nothing can be signed before.
    private val summary = MutableStateFlow<SigningSummaryViewState?>(null)
    private var summaryJob: Job? = null

    init {
        buildInitialState()
        if (!featureToggles.tonDappSigningEnabled) showSigningPaused()
    }

    private fun buildInitialState() = viewModelScope.launch {
        state.value = TonSignRequestViewState(
            connectionUrl = dApp.url,
            message = InfoItemViewState(
                title = resourceManager.getString(R.string.common_transaction),
                subtitle = "",
                singleLine = true
            ),
            wallet = requestWalletItem,
            walletReady = false
        )
        try {
            val connections = if (dApp.metaId == null) {
                tonConnectInteractor.getConnectedDapps(ConnectionSource.WEB).apps
                    .map { it.url to it.metaId }
            } else {
                emptyList()
            }
            val targetId = tonRequestWalletId(dApp.metaId, dApp.url, connections)
            requestMetaId = targetId
            if (targetId == null) {
                invalidateRequestPortfolio()
                showError(
                    title = resourceManager.getString(R.string.common_error_general_title),
                    message = resourceManager.getString(R.string.connection_account_not_supported_warning),
                    positiveButtonText = resourceManager.getString(R.string.common_close),
                    positiveClick = {
                        tonConnectRouter.backWithResult(
                            TonSignRequestFragment.TON_SIGN_RESULT_KEY to Result.failure<String>(
                                IllegalStateException(resourceManager.getString(R.string.connection_account_not_supported_warning))
                            )
                        )
                    }
                )
                return@launch
            }
            val requestChain = tonConnectInteractor.getChain(dApp.connectionSource?.isTestnet == true)
            requestChainId = requestChain.id
            val bindings = if (dApp.metaId != null) {
                flowOf(dApp.metaId)
            } else {
                tonConnectInteractor.getConnectedDappsFlow(ConnectionSource.WEB).map { config ->
                    tonRequestWalletId(null, dApp.url, config.apps.map { it.url to it.metaId })
                }
            }
            val admitted = combine(getTotalBalance.observe(targetId), bindings) { source, bindingId ->
                if (bindingId != targetId) requestBindingInvalidated = true
                admitRequestPortfolio(source, targetId, bindingId.takeUnless { requestBindingInvalidated }) { ready ->
                    val chain = ready.chainsById[requestChain.id]
                    ready.meta.tonPublicKey != null && chain?.ecosystem == Ecosystem.Ton &&
                        chain.isTestNet == requestChain.isTestNet
                }
            }
            capturedPortfolioDetailFlow(admitted) {
                addressIconGenerator.createWalletIcon(WalletEcosystem.Ton, AddressIconGenerator.SIZE_BIG)
            }.catch { failure ->
                if (failure is CancellationException) throw failure
                emit(CapturedPortfolioDetail(TotalBalance.Unavailable, null))
            }.collect { captured ->
                requestPortfolioSource = captured.source
                val ready = captured.source as? TotalBalance.Ready
                ready?.meta?.tonPublicKey?.let { tonPublicKey -> decodeSummaryOnce(requestChain, tonPublicKey) }
                requestWalletItem = WalletItemViewState(
                    id = targetId,
                    title = ready?.meta?.name.orEmpty(),
                    walletIcon = captured.detail ?: R.drawable.ic_wallet,
                    isSelected = false
                ).withAllHoldings(captured.source, resourceManager)
                state.update { previous ->
                    when (previous) {
                        is TonSignRequestViewState -> previous.copy(wallet = requestWalletItem, walletReady = ready != null && !requestBindingInvalidated)
                        is TonSignPreviewViewState -> previous.copy(
                            walletReady = ready != null && !requestBindingInvalidated,
                            wallet = WalletNameItemViewState(
                                id = requestWalletItem.id,
                                title = requestWalletItem.title,
                                walletIcon = requestWalletItem.walletIcon,
                                isSelected = false
                            )
                        )
                        else -> previous
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            invalidateRequestPortfolio()
        }
    }

    // The decode reads at most four messages, and its only I/O is a suspending jetton lookup.
    private fun decodeSummaryOnce(chain: Chain, tonPublicKey: ByteArray) {
        if (summaryJob != null) return
        summaryJob = viewModelScope.launch {
            try {
                showSummary(summaries.summary(chain, signRequest, tonPublicKey))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Without a summary the request cannot be signed; the user can only close it.
                showError(failure)
            }
        }
    }

    private fun showSummary(requestSummary: SigningSummaryViewState) {
        summary.value = requestSummary
        state.update { prevState ->
            when (prevState) {
                is TonSignRequestViewState -> prevState.copy(message = prevState.message.copy(subtitle = requestSummary.headline))
                is TonSignPreviewViewState -> prevState.copy(
                    tableItems = previewTableItems(prevState.tableItems, requestSummary),
                    summary = requestSummary
                )
                else -> prevState
            }
        }
    }

    // Raw data is the fallback for what could not be decoded, not the way a request is shown.
    private fun previewTableItems(requestItems: List<TitleValueViewState>, requestSummary: SigningSummaryViewState?) =
        requestItems.filterNot { it.clickState?.identifier == TRANSACTION_RAW_DATA_CLICK_ID } + listOfNotNull(
            TitleValueViewState(
                resourceManager.getString(R.string.common_transaction_raw_data),
                value = "",
                clickState = TitleValueViewState.ClickState.Value(
                    R.drawable.ic_right_arrow_24_align_right,
                    TRANSACTION_RAW_DATA_CLICK_ID
                )
            ).takeIf { requestSummary?.showsRawData == true }
        )

    private fun invalidateRequestPortfolio() {
        requestBindingInvalidated = true
        requestPortfolioSource = TotalBalance.Unavailable
        requestWalletItem = requestWalletItem.copy(title = "", walletIcon = R.drawable.ic_wallet)
            .withAllHoldings(TotalBalance.Unavailable, resourceManager)
        state.update { previous ->
            when (previous) {
                is TonSignRequestViewState -> previous.copy(wallet = requestWalletItem, walletReady = false)
                is TonSignPreviewViewState -> previous.copy(
                    walletReady = false,
                    wallet = WalletNameItemViewState(
                        id = requestWalletItem.id,
                        title = "",
                        walletIcon = R.drawable.ic_wallet,
                        isSelected = false
                    )
                )
                else -> previous
            }
        }
    }

    override fun onClose() {
        if (signed || (state.value as? TonSignPreviewViewState)?.loading == true) return
        tonConnectRouter.backWithResult(
            TonSignRequestFragment.TON_SIGN_RESULT_KEY to Result.failure<String>(
                IllegalStateException("User declined request")
            )
        )
    }

    // A remote kill switch paused TON dApp signing: nothing is signed, and closing declines the request.
    private fun showSigningPaused() {
        showError(
            title = resourceManager.getString(R.string.signing_paused_title),
            message = resourceManager.getString(R.string.signing_refused_paused),
            positiveButtonText = resourceManager.getString(R.string.common_close),
            positiveClick = ::onClose,
            onBackClick = ::onClose
        )
    }

    override fun onPreviewClick() {
        val request = state.value as? TonSignRequestViewState ?: return
        if (!request.walletReady) return

        // Admission already checked this wallet and network. Render the review in this
        // tap, without suspending for a second catalog lookup. Sign still checks afresh.
        val captured = currentWallet(bindingRevision, request.wallet.id) ?: return
        val chain = captured.chainsById[requestChainId ?: return] ?: return
        if (chain.ecosystem != Ecosystem.Ton || chain.isTestNet != (dApp.connectionSource?.isTestnet == true)) return
        try {
            val walletItemState = WalletNameItemViewState(
                id = captured.meta.id,
                title = captured.meta.name,
                isSelected = false,
                walletIcon = requestWalletItem.walletIcon
            )

            val icon = GradientIconState.Remote(chain.icon, "0098ED")

            val tableItems = listOf(
                TitleValueViewState(
                    resourceManager.getString(R.string.common_dapp),
                    dApp.name
                ),
                TitleValueViewState(
                    resourceManager.getString(R.string.common_host),
                    kotlin.runCatching { URL(dApp.url.orEmpty()).host }.getOrNull()
                ),
                TitleValueViewState(
                    resourceManager.getString(R.string.common_network),
                    chain.name
                )
            )

            state.value = TonSignPreviewViewState(
                chainIcon = icon,
                method = method,
                tableItems = previewTableItems(tableItems, summary.value),
                wallet = walletItemState,
                loading = false,
                summary = summary.value
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            showError(failure)
        }
    }

    private suspend fun reviewedWalletId(): Long? {
        val identity = dApp.connectionIdentityOrNull()
        if (identity != null && (identity.source == ConnectionSource.WEB || identity.source == ConnectionSource.WEB_TESTNET)) {
            // Recheck the exact embedded browser session, even when another global wallet is selected.
            val connection = tonConnectInteractor.getConnection(identity) ?: return null
            return connection.metaId.takeIf {
                it == identity.metaId && connection.source == identity.source &&
                    connection.url == identity.url && connection.clientId == dApp.identifier
            }
        }
        val connectedDapps = tonConnectInteractor.getConnectedDapps(ConnectionSource.WEB).apps
        return tonRequestWalletId(dApp.metaId, dApp.url, connectedDapps.map { it.url to it.metaId })
    }

    override fun onSignClick() {
        val preview = state.value as? TonSignPreviewViewState ?: return
        if (signed || preview.loading || preview.summary == null || !preview.walletReady) return
        if (WalletSessionLock.isLocked() || earlierSendWentThrough) return
        val revision = bindingRevision
        val walletId = preview.wallet.id
        currentWallet(revision, walletId) ?: return
        // Claim the tap synchronously, before scheduling either suspending lookup.
        state.value = preview.copy(loading = true)
        viewModelScope.launch {
            try {
                val chain = tonConnectInteractor.getChain(dApp.connectionSource?.isTestnet == true)
                currentWallet(revision, walletId) ?: return@launch
                val metaId = reviewedWalletId()
                if (metaId == null || metaId != walletId) {
                    invalidateRequestPortfolio()
                    return@launch
                }
                // Use only the latest admitted portfolio. No holdings or details from before
                // either suspension are used to authorize a signature.
                val current = currentWallet(revision, metaId) ?: return@launch
                val capturedChain = current.chainsById[chain.id] ?: return@launch
                if (capturedChain.ecosystem != Ecosystem.Ton || capturedChain.isTestNet != chain.isTestNet) return@launch
                if (WalletSessionLock.isLocked()) return@launch
                // The switch may have been vetoed while the request was shown.
                if (!featureToggles.tonDappSigningEnabled) {
                    showSigningPaused()
                    return@launch
                }
                val signature = tonConnectInteractor.signMessage(chain, method, signRequest, metaId)
                signed = true
                tonConnectRouter.backWithResult(TonSignRequestFragment.TON_SIGN_RESULT_KEY to Result.success(signature))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onSignFailure(failure)
            } finally {
                state.update { previous ->
                    if (previous is TonSignPreviewViewState) {
                        previous.copy(loading = false, walletReady = !signed && previous.walletReady)
                    } else {
                        previous
                    }
                }
            }
        }
    }

    private fun onSignFailure(failure: Exception) {
        val message = resourceManager.sendGateMessage(failure) ?: return showError(failure)
        if (failure !is PriorSendWentThrough) return showError(message)
        // Reported once: this request ends unsigned and is never signed from this screen; the dApp is told nothing
        // about the earlier payment.
        earlierSendWentThrough = true
        val ended: () -> Unit = {
            tonConnectRouter.backWithResult(TonSignRequestFragment.TON_SIGN_RESULT_KEY to Result.failure<String>(failure))
        }
        showError(message = message, positiveClick = ended, onBackClick = ended)
    }

    override fun onTableItemClick(id: Int) = onTableRowClick(id)

    override fun onTableRowClick(id: Int) {
        if (id == TRANSACTION_RAW_DATA_CLICK_ID) {
            tonConnectRouter.openRawData(signRequest.rawDataJson())
        }
    }

    companion object {
        private const val TRANSACTION_RAW_DATA_CLICK_ID = 1
    }
}

// The summary may have evaluated lazy TON SDK cells. Only the encoded request fields
// belong in the review, regardless of which fields the summary decoded.
private fun TonConnectSignRequest.rawDataJson(): String {
    val request = JsonObject()
    fromValue?.let { request.addProperty("from", it) }
    networkValue?.let { request.addProperty("network", it) }
    validUntil?.let { request.addProperty("valid_until", it) }
    val encodedMessages = JsonArray()
    for (message in messages) {
        val encoded = JsonObject()
        encoded.addProperty("address", message.addressValue)
        encoded.addProperty("amount", message.amount.toString())
        message.payloadValue?.let { encoded.addProperty("payload", it) }
        message.stateInitValue?.let { encoded.addProperty("stateInit", it) }
        encodedMessages.add(encoded)
    }
    request.add("messages", encodedMessages)
    return request.toString()
}
