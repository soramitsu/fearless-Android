package jp.co.soramitsu.walletconnect.impl.presentation.requestpreview

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import co.jp.soramitsu.feature_walletconnect_impl.R
import co.jp.soramitsu.walletconnect.domain.WalletConnectInteractor
import co.jp.soramitsu.walletconnect.domain.WalletConnectRouter
import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import co.jp.soramitsu.walletconnect.model.WalletConnectVerifyContext
import dagger.hilt.android.lifecycle.HiltViewModel
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.common.address.AddressIconGenerator
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.compose.component.GradientIconState
import jp.co.soramitsu.common.compose.component.TitleValueViewState
import jp.co.soramitsu.common.compose.component.WalletNameItemViewState
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.ShownSubmissions
import jp.co.soramitsu.common.submission.priorWentThroughMessage
import jp.co.soramitsu.common.submission.unverifiedMessage
import jp.co.soramitsu.common.utils.inBackground
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.ChainId
import jp.co.soramitsu.wallet.impl.presentation.send.EvmCancelPrompt
import jp.co.soramitsu.walletconnect.impl.presentation.DappSigningPausedException
import jp.co.soramitsu.walletconnect.impl.presentation.EvmBroadcastUnknown
import jp.co.soramitsu.walletconnect.impl.presentation.EvmFeeExpired
import jp.co.soramitsu.walletconnect.impl.presentation.EvmSendCancelled
import jp.co.soramitsu.walletconnect.impl.presentation.EvmSendRefused
import jp.co.soramitsu.walletconnect.impl.presentation.EvmSendUnverified
import jp.co.soramitsu.walletconnect.impl.presentation.EvmSendWentThrough
import jp.co.soramitsu.walletconnect.impl.presentation.PreparedEvmTransaction
import jp.co.soramitsu.walletconnect.impl.presentation.PreviousEvmSubmission
import jp.co.soramitsu.walletconnect.impl.presentation.ReplacedEvmSubmission
import jp.co.soramitsu.walletconnect.impl.presentation.WalletConnectMethod
import jp.co.soramitsu.walletconnect.impl.presentation.WalletConnectRequestRejectedException
import jp.co.soramitsu.walletconnect.impl.presentation.address
import jp.co.soramitsu.walletconnect.impl.presentation.caip2id
import jp.co.soramitsu.walletconnect.impl.presentation.displayedHost
import jp.co.soramitsu.walletconnect.impl.presentation.isFlaggedAsScam
import jp.co.soramitsu.walletconnect.impl.presentation.isSameRequestAs
import jp.co.soramitsu.walletconnect.impl.presentation.message
import jp.co.soramitsu.walletconnect.impl.presentation.originWarning
import jp.co.soramitsu.walletconnect.impl.presentation.pendingRequest
import jp.co.soramitsu.walletconnect.impl.presentation.scamNotice
import jp.co.soramitsu.walletconnect.impl.presentation.signedRequestSuccessText
import jp.co.soramitsu.walletconnect.impl.presentation.summary.WalletConnectApproval
import jp.co.soramitsu.walletconnect.impl.presentation.summary.WalletConnectRequestSummaries
import jp.co.soramitsu.walletconnect.impl.presentation.walletConnectValueOrBack
import jp.co.soramitsu.walletconnect.impl.presentation.walletFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class RequestPreviewViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val walletConnectInteractor: WalletConnectInteractor,
    private val walletConnectRouter: WalletConnectRouter,
    private val resourceManager: ResourceManager,
    private val accountRepository: AccountRepository,
    private val addressIconGenerator: AddressIconGenerator,
    private val requestSummaries: WalletConnectRequestSummaries,
    private val evmCancel: EvmCancelPrompt? = null
) : RequestPreviewScreenInterface, BaseViewModel() {

    private val topic: String = savedStateHandle[RequestPreviewFragment.PAYLOAD_TOPIC_KEY] ?: error("No topic provided for request preview screen")
    private val requestId: Long? = savedStateHandle[RequestPreviewFragment.PAYLOAD_REQUEST_ID_KEY]

    // Exactly the request the previous screen showed, never whichever request of the session is newest.
    private val recentSession: WalletConnectRequest? = walletConnectValueOrBack(
        value = requestId?.let { walletConnectInteractor.getPendingListOfSessionRequests(topic).pendingRequest(it) },
        onUnavailable = walletConnectRouter::back
    )

    // Where the dApp that sent this request really runs; a scam verdict blocks signing.
    private val verifyContext: WalletConnectVerifyContext = recentSession?.let {
        walletConnectInteractor.getVerifyContext(topic, it.request.id)
    } ?: WalletConnectVerifyContext.unknown(recentSession?.peerMetaData?.url)

    private val isLoading = MutableStateFlow(false)

    // Set once an earlier send of the account is reported as gone through; this request is never signed from here.
    private var earlierSendWentThrough = false
    private val requestChainFlow = MutableSharedFlow<Chain?>()
        .onStart {
            val currentSession = recentSession
            if (currentSession == null) {
                emit(null)
                return@onStart
            }
            val value: Chain? = walletConnectInteractor.getChains().firstOrNull { chain ->
                chain.caip2id == currentSession.chainId
            }
            emit(value)
        }
        .stateIn(this, SharingStarted.Eagerly, null)

    private val requestWalletItemFlow: SharedFlow<WalletNameItemViewState?> = requestChainFlow.filterNotNull().map { requestChain ->
        val currentSession = recentSession ?: return@map null
        val requestAddress = currentSession.request.address

        // Shows the wallet whose key would sign, matched by account id exactly as the signer is.
        val requestedWallet = accountRepository.allMetaAccounts().walletFor(requestChain, requestAddress)

        if (requestedWallet == null) {
            launch(Dispatchers.Main) {
                showError(
                    title = resourceManager.getString(R.string.common_error_general_title),
                    message = resourceManager.getString(R.string.connection_account_not_supported_warning),
                    positiveButtonText = resourceManager.getString(R.string.common_close),
                    positiveClick = { walletConnectRouter.back() }
                )
            }
            return@map null
        }

        val requestedWalletIcon = addressIconGenerator.createAddressIcon(
            requestedWallet.substrateAccountId ?: byteArrayOf(),
            AddressIconGenerator.SIZE_BIG
        )

        WalletNameItemViewState(
            id = requestedWallet.id,
            title = requestedWallet.name,
            isSelected = false,
            walletIcon = requestedWalletIcon
        )
    }
        .inBackground()
        .share()

    // What the user signs, decoded from the request shown. Null while it is decoded: nothing can be signed yet.
    private val approvalFlow = MutableStateFlow<WalletConnectApproval?>(null)

    init {
        recentSession?.let { request ->
            viewModelScope.launch { loadApproval(requestChainFlow.filterNotNull().first(), request) }
        }
    }

    val state = combine(
        requestWalletItemFlow,
        requestChainFlow.filterNotNull(),
        isLoading,
        approvalFlow
    ) { requestWallet, requestChain, isLoading, approval ->
        val summary = approval?.summary
        val currentSession = recentSession ?: return@combine RequestPreviewViewState.default
        val icon = GradientIconState.Remote(requestChain.icon, "E6006F")

        val requestItems = listOf(
            TitleValueViewState(
                resourceManager.getString(R.string.common_dapp),
                currentSession.peerMetaData?.name
            ),
            TitleValueViewState(
                resourceManager.getString(R.string.common_host),
                verifyContext.displayedHost
            ),
            TitleValueViewState(
                resourceManager.getString(R.string.common_network),
                requestChain.name
            )
        )
        // Raw data is the fallback for what could not be decoded, not the way a request is shown.
        val rawDataItem = TitleValueViewState(
            resourceManager.getString(R.string.common_transaction_raw_data),
            value = "",
            clickState = TitleValueViewState.ClickState.Value(R.drawable.ic_right_arrow_24_align_right, TRANSACTION_RAW_DATA_CLICK_ID)
        ).takeIf { summary?.showsRawData == true }

        requestWallet?.let {
            RequestPreviewViewState(
                chainIcon = icon,
                method = currentSession.request.method,
                tableItems = requestItems + listOfNotNull(rawDataItem),
                wallet = it,
                loading = isLoading,
                summary = summary,
                originWarning = verifyContext.originWarning(resourceManager),
                isBlocked = verifyContext.isFlaggedAsScam,
                canRefreshFee = approval?.canRefreshFee == true,
                needsTransactionLookup = approval?.evmReview?.needsTransactionLookup == true,
                retryResponse = (approval?.evmReview as? PreparedEvmTransaction)?.replyHash != null
            )
        } ?: RequestPreviewViewState.default
    }
        .stateIn(this, SharingStarted.Eagerly, RequestPreviewViewState.default)

    private suspend fun loadApproval(chain: Chain, request: WalletConnectRequest) {
        val method = request.request.method
        val transaction = method == WalletConnectMethod.EthereumSendTransaction.method ||
            method == WalletConnectMethod.EthereumSignTransaction.method
        val approval = withContext(Dispatchers.Default) {
            if (transaction && !verifyContext.isFlaggedAsScam) {
                requestSummaries.evmApproval(chain, request, walletConnectInteractor, resourceManager)
            } else {
                WalletConnectApproval(requestSummaries.summary(chain, request))
            }
        }
        approvalFlow.value = approval
        val review = approval.evmReview ?: return
        val remaining = review.remainingFeeMillis ?: return
        delay(remaining)
        if (review.remainingFeeMillis == 0L && !isLoading.value) {
            approvalFlow.compareAndSet(approval, requestSummaries.expiredFee(resourceManager))
        }
    }

    override fun onClose() {
        launch(Dispatchers.Main) {
            walletConnectRouter.back()
        }
    }

    // Nothing is signed while the wallet is locked (the request waits for the PIN), before the
    // request is decoded, nor when the wallet or Verify refuses it.
    private fun signingBlocked(): Boolean =
        WalletSessionLock.isLocked() || isLoading.value || approvalFlow.value?.summary?.blocksSigning != false || refusesScam()

    private fun isStillPending(displayed: WalletConnectRequest): Boolean {
        val current = walletConnectInteractor.getPendingListOfSessionRequests(topic).pendingRequest(displayed.request.id)
        if (current?.isSameRequestAs(displayed) == true) return true
        showRequestClosedError()
        return false
    }

    // Each guard is a state in which a refresh must do nothing.
    @Suppress("ReturnCount")
    override fun onRefreshFeeClick() {
        if (WalletSessionLock.isLocked() || isLoading.value || refusesScam()) return
        val chain = requestChainFlow.value ?: return
        val request = recentSession ?: return
        val approval = approvalFlow.value ?: return
        if (!approval.canRefreshFee || !isStillPending(request)) return
        if (!approvalFlow.compareAndSet(approval, null)) return
        // Refresh only prepares a new preview. The user must review it and tap Sign separately.
        viewModelScope.launch { loadApproval(chain, request) }
    }

    // Each guard is a state in which nothing may be signed.
    @Suppress("ReturnCount")
    override fun onSignClick() {
        if (earlierSendWentThrough || signingBlocked()) return
        val chain = requestChainFlow.value ?: return
        val displayedRequest = recentSession ?: return
        val approval = approvalFlow.value ?: return
        if (state.value.summary !== approval.summary || !isStillPending(displayedRequest)) return
        if (approval.evmReview?.remainingFeeMillis == 0L) {
            approvalFlow.value = requestSummaries.expiredFee(resourceManager)
            return
        }

        isLoading.value = true
        viewModelScope.launch {
            walletConnectInteractor.handleSignAction(
                chain = chain,
                topic = topic,
                recentSession = displayedRequest,
                onSignError = ::onSignError,
                onRequestSuccess = ::onRespondSessionRequestSuccess,
                onRequestError = ::onRespondRequestSessionError,
                evmReview = approval.evmReview
            )
        }
    }

    // A site WalletConnect Verify lists as a scam: one notice, and the screen closes.
    private fun refusesScam(): Boolean = verifyContext.isFlaggedAsScam.also { isScam ->
        if (isScam) {
            showError(
                title = resourceManager.getString(R.string.common_error_general_title),
                message = verifyContext.scamNotice(resourceManager),
                positiveButtonText = resourceManager.getString(R.string.common_close),
                positiveClick = walletConnectRouter::back,
                onBackClick = walletConnectRouter::back
            )
        }
    }

    private fun onRespondSessionRequestSuccess(operationHash: String?, chainId: ChainId?) {
        isLoading.value = false
        val successText = recentSession?.request?.method?.let(::signedRequestSuccessText)
        viewModelScope.launch(Dispatchers.Main) {
            walletConnectRouter.openOperationSuccessAndPopUpToNearestRelatedScreen(
                operationHash = operationHash,
                chainId = chainId,
                customMessage = successText?.let { resourceManager.getString(it.text) },
                customTitle = successText?.let { resourceManager.getString(it.title) }
            )
        }
    }

    private fun onRespondRequestSessionError(error: Throwable) {
        viewModelScope.launch(Dispatchers.Main) {
            val review = approvalFlow.value?.evmReview as? PreparedEvmTransaction
            val submitted = review?.let { requestSummaries.retainedApproval(it, resourceManager) }
            if (submitted != null) {
                approvalFlow.value = submitted
                isLoading.value = false
                showError(
                    title = submitted.summary.headline,
                    message = submitted.summary.warnings.single(),
                    positiveButtonText = resourceManager.getString(R.string.common_ok)
                )
                return@launch
            }
            isLoading.value = false
            showError(
                title = resourceManager.getString(R.string.common_error_general_title),
                message = resourceManager.getString(R.string.common_try_again) + "\n" + error.message.orEmpty(),
                positiveButtonText = resourceManager.getString(R.string.common_ok)
            )
        }
    }

    private fun earlierSubmissionText(e: Exception): String? = when (e) {
        is EvmSendWentThrough -> resourceManager.priorWentThroughMessage(e.hash)
        is EvmSendUnverified -> resourceManager.unverifiedMessage(e.hash, prior = !e.ofThisRequest)
        is EvmSendRefused -> resourceManager.getString(R.string.send_prior_unresolved)
        is EvmSendCancelled -> resourceManager.getString(R.string.send_prior_cancelled)
        is ReplacedEvmSubmission -> resourceManager.getString(R.string.send_evm_replaced) + "\n" + e.hash
        is PreviousEvmSubmission -> ShownSubmissions.message(e.hash, resourceManager.getString(R.string.signing_prior_submission_found, e.hash))
        else -> null
    }

    // Each failure kind ends with its own message.
    @Suppress("ReturnCount")
    private fun onSignError(e: Exception) {
        isLoading.value = false
        if (e is EvmFeeExpired) {
            approvalFlow.value = requestSummaries.expiredFee(resourceManager)
            return
        }
        if (e is EvmSendRefused && evmCancel != null) {
            viewModelScope.launch(Dispatchers.Main) { showUnresolved(evmCancel) }
            return
        }
        val text = earlierSubmissionText(e)
        if (text != null) {
            if (e is EvmSendWentThrough) earlierSendWentThrough = true
            viewModelScope.launch(Dispatchers.Main) {
                showError(
                    title = resourceManager.getString(R.string.signing_check_transaction),
                    message = text,
                    positiveButtonText = resourceManager.getString(R.string.common_close),
                    positiveClick = walletConnectRouter::back,
                    onBackClick = walletConnectRouter::back
                )
            }
            return
        }
        if (e is EvmBroadcastUnknown) {
            viewModelScope.launch(Dispatchers.Main) {
                showError(
                    title = resourceManager.getString(R.string.signing_check_transaction),
                    message = resourceManager.getString(R.string.signing_transaction_unconfirmed, e.transactionHash),
                    positiveButtonText = resourceManager.getString(R.string.common_ok)
                )
            }
            return
        }
        if (e is DappSigningPausedException) {
            // Paused while the request was shown: the dApp has been answered with an error.
            viewModelScope.launch(Dispatchers.Main) { showSigningPausedError() }
            return
        }
        if (e is WalletConnectRequestRejectedException) {
            // The dApp has been answered with an error, so this request is over: nothing to retry.
            viewModelScope.launch(Dispatchers.Main) { showRequestClosedError() }
            return
        }
        viewModelScope.launch(Dispatchers.Main) {
            showError(
                title = resourceManager.getString(R.string.common_error_general_title),
                message = resourceManager.getString(R.string.common_try_again) + "\n" + e.message.orEmpty(),
                positiveButtonText = resourceManager.getString(R.string.common_ok)
            )
        }
    }

    // The refusal of a request behind an unresolved earlier send of its account. On an EVM network it offers to cancel
    // that send of the account that signs here (EvmCancelPrompt); otherwise it only says so.
    private suspend fun showUnresolved(prompt: EvmCancelPrompt) {
        val chain = requestChainFlow.value?.takeIf { it.ecosystem == Ecosystem.Ethereum }
        val wallet = chain?.let { accountRepository.allMetaAccounts().walletFor(it, recentSession?.request?.address) }
        val sender = chain?.let { wallet?.accountId(it) }?.toHexString(withPrefix = true)
        if (chain == null || wallet == null || sender == null) {
            showError(
                title = resourceManager.getString(R.string.signing_check_transaction),
                message = resourceManager.getString(R.string.send_prior_unresolved),
                positiveButtonText = resourceManager.getString(R.string.common_close),
                positiveClick = walletConnectRouter::back,
                onBackClick = walletConnectRouter::back
            )
            return
        }
        val refusal = prompt.refusal(viewModelScope, EvmCancelPrompt.Account(chain, wallet.id, sender), ::showCancelDialog)
        // Closing the refusal leaves the request, as before; the cancel's own dialogs stay on it.
        showError(
            title = refusal.title,
            message = refusal.message,
            positiveButtonText = refusal.positive,
            negativeButtonText = refusal.negative,
            positiveClick = refusal.onPositive,
            negativeClick = walletConnectRouter::back,
            onBackClick = walletConnectRouter::back
        )
    }

    private fun showCancelDialog(dialog: EvmCancelPrompt.Dialog) = showError(
        title = dialog.title,
        message = dialog.message,
        positiveButtonText = dialog.positive,
        negativeButtonText = dialog.negative,
        positiveClick = dialog.onPositive
    )

    private fun showRequestClosedError() {
        showError(
            title = resourceManager.getString(R.string.common_error_general_title),
            message = resourceManager.getString(R.string.common_undefined_error_message),
            positiveButtonText = resourceManager.getString(R.string.common_close),
            positiveClick = walletConnectRouter::back,
            onBackClick = walletConnectRouter::back
        )
    }

    private fun showSigningPausedError() {
        showError(
            title = resourceManager.getString(R.string.signing_paused_title),
            message = resourceManager.getString(R.string.signing_refused_paused),
            positiveButtonText = resourceManager.getString(R.string.common_close),
            positiveClick = walletConnectRouter::back,
            onBackClick = walletConnectRouter::back
        )
    }

    override fun onTableItemClick(id: Int) {
        if (id == TRANSACTION_RAW_DATA_CLICK_ID) {
            recentSession?.request?.message?.let(walletConnectRouter::openRawData)
        }
    }

    override fun onTableRowClick(id: Int) {
        if (id == TRANSACTION_RAW_DATA_CLICK_ID) {
            recentSession?.request?.message?.let(walletConnectRouter::openRawData)
        }
    }

    companion object {
        private const val TRANSACTION_RAW_DATA_CLICK_ID = 1
    }
}
