package jp.co.soramitsu.app.root.presentation

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import co.jp.soramitsu.walletconnect.model.WalletConnectEvent
import co.jp.soramitsu.walletconnect.model.WalletConnectProposal
import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import dagger.hilt.android.lifecycle.HiltViewModel
import jp.co.soramitsu.app.R
import jp.co.soramitsu.app.root.domain.AppInitializer
import jp.co.soramitsu.app.root.domain.InitializationStep
import jp.co.soramitsu.app.root.domain.InitializeResult
import jp.co.soramitsu.app.root.domain.NotSupportedAppVersionException
import jp.co.soramitsu.app.root.domain.RootInteractor
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.sendGateMessage
import jp.co.soramitsu.common.utils.Event
import jp.co.soramitsu.core.runtime.ChainConnection
import jp.co.soramitsu.irohaconnect.api.IrohaConnectLinks
import jp.co.soramitsu.irohaconnect.impl.domain.IrohaConnectPhase
import jp.co.soramitsu.irohaconnect.impl.domain.IrohaConnectService
import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonMainnetChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonTestnetChainId
import jp.co.soramitsu.tonconnect.api.domain.TonConnectInteractor
import jp.co.soramitsu.tonconnect.api.domain.connectFromLink
import jp.co.soramitsu.tonconnect.api.model.BridgeError
import jp.co.soramitsu.tonconnect.api.model.BridgeMethod
import jp.co.soramitsu.tonconnect.api.model.DappModel
import jp.co.soramitsu.tonconnect.api.model.TonConnectLink
import jp.co.soramitsu.walletconnect.impl.presentation.WCDelegate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Date
import java.util.Timer
import java.util.TimerTask
import javax.inject.Inject
import kotlin.concurrent.timerTask
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.DurationUnit
import kotlin.time.toDuration

@HiltViewModel
class RootViewModel @Inject constructor(
    private val appInitializer: AppInitializer,
    private val interactor: RootInteractor,
    private val rootRouter: RootRouter,
    private val externalConnectionRequirementFlow: MutableStateFlow<ChainConnection.ExternalRequirement>,
    private val resourceManager: ResourceManager,
    private val tonConnectInteractor: TonConnectInteractor,
    private val irohaConnectService: IrohaConnectService
) : BaseViewModel() {

    companion object {
        private const val IDLE_MINUTES: Long = 20
    }

    private var willBeClearedForLanguageChange = false
    private var connectionsObserved = false
    private var timeInBackground: Date? = null

    private val _showUnsupportedAppVersionAlert = MutableLiveData<Event<Unit>>()
    val showUnsupportedAppVersionAlert: LiveData<Event<Unit>> = _showUnsupportedAppVersionAlert

    private val _showNoInternetConnectionAlert = MutableLiveData<Event<InitializationStep>>()
    val showNoInternetConnectionAlert: LiveData<Event<InitializationStep>> = _showNoInternetConnectionAlert

    private val _openPlayMarket = MutableLiveData<Event<Unit>>()
    val openPlayMarket: LiveData<Event<Unit>> = _openPlayMarket

    private val _closeApp = MutableLiveData<Event<Unit>>()
    val closeApp: LiveData<Event<Unit>> = _closeApp

    private var timer = Timer()
    private var timerTask: TimerTask? = null

    private val tonConnectLinksInFlight = mutableSetOf<String>()

    init {
        viewModelScope.launch {
            startAppInitializer()
        }
    }

    private suspend fun startAppInitializer(startFrom: InitializationStep = InitializationStep.All) {
        val result = appInitializer.invoke(startFrom)
        if (result !is InitializeResult.ErrorCanRetry && !connectionsObserved) {
            connectionsObserved = true
            observeWalletConnectEvents()
            observeTonConnectEvents()
            observeIrohaConnectEvents()
        }
        when(result) {
            is InitializeResult.ErrorCanRetry -> {
                if(result.error is NotSupportedAppVersionException) {
                    _showUnsupportedAppVersionAlert.value = Event(Unit)
                } else {
                    _showNoInternetConnectionAlert.value = Event(result.step)
                }
            }
            InitializeResult.Success -> Unit
            is InitializeResult.ReadyWithWarnings -> {
                if (result.unsupportedVersion) {
                    _showUnsupportedAppVersionAlert.value = Event(Unit)
                } else {
                    result.failedSteps.firstOrNull()?.let { _showNoInternetConnectionAlert.value = Event(it) }
                }
            }
        }
    }

    override fun onCleared() {
        timerTask?.cancel()
        timerTask = null
        timer.cancel()
        timer.purge()

        super.onCleared()

        externalConnectionRequirementFlow.value = ChainConnection.ExternalRequirement.FORBIDDEN
    }

    fun noticeInBackground() {
        if (!willBeClearedForLanguageChange) {
            externalConnectionRequirementFlow.value = ChainConnection.ExternalRequirement.STOPPED
        }
        timeInBackground = Date()
    }

    fun noticeInForeground() {
        if (externalConnectionRequirementFlow.value == ChainConnection.ExternalRequirement.STOPPED) {
            externalConnectionRequirementFlow.value = ChainConnection.ExternalRequirement.ALLOWED
        }
        timeInBackground?.let {
            if (idleTimePassedFrom(it)) {
                timerTask?.cancel()
                WalletSessionLock.lock()
                rootRouter.openPincodeCheck()
            }
        }
        timeInBackground = null
    }

    private fun idleTimePassedFrom(timeInBackground: Date): Boolean {
        return Date().time - timeInBackground.time >= IDLE_MINUTES.toDuration(DurationUnit.MINUTES).inWholeMilliseconds
    }

    fun noticeLanguageLanguage() {
        willBeClearedForLanguageChange = true
    }

    fun restoredAfterConfigChange() {
        if (willBeClearedForLanguageChange) {
            rootRouter.returnToWallet()

            willBeClearedForLanguageChange = false
        }
    }

    fun externalUrlOpened(uri: String) {
        if (TonConnectLink.isCandidate(uri)) {
            tonConnectLinkOpened(uri)
            return
        }
        if (interactor.isBuyProviderRedirectLink(uri)) {
            showMessage(resourceManager.getString(R.string.buy_completed))
        }
        if (IrohaConnectLinks.isConnectLink(uri)) {
            // A dApp's same-device "Open wallet" link: joined only after the PIN, on the session screen.
            viewModelScope.launch {
                awaitDappScreens()
                rootRouter.openIrohaConnect(uri)
            }
        }
    }

    // The IrohaConnect session runs in the background; what needs the person (the dApp's Open, a transaction to
    // review) brings its screen back once the wallet is unlocked.
    private fun observeIrohaConnectEvents() {
        irohaConnectService.snapshot
            .map { snapshot ->
                when (snapshot.phase) {
                    IrohaConnectPhase.SESSION_APPROVAL -> "session:${snapshot.session?.networkId}:${snapshot.session?.appName}"
                    IrohaConnectPhase.REQUEST_APPROVAL -> "request:${snapshot.request?.requestId}"
                    else -> null
                }
            }
            .distinctUntilChanged()
            .filterNotNull()
            .onEach {
                awaitDappScreens()
                rootRouter.openIrohaConnect(null)
            }
            .launchIn(viewModelScope)
    }

    fun updateAppClicked() {
        _openPlayMarket.value = Event(Unit)
    }

    fun onUserInteractedWithApp() {
        timerTask?.cancel()
        timer.purge()
        timerTask = createTimerTask()
        timer.schedule(timerTask, IDLE_MINUTES.toDuration(DurationUnit.MINUTES).inWholeMilliseconds)
    }

    private fun createTimerTask() = timerTask {
        viewModelScope.launch(Dispatchers.Main) {
            timeInBackground = null
            WalletSessionLock.lock()
            rootRouter.openNavGraph()
        }
    }

    fun retryLoadConfigClicked(step: InitializationStep) {
        viewModelScope.launch {
            startAppInitializer(step)
        }
    }

    private val _showConnectingBar = MutableStateFlow<Boolean>(false)
    val showConnectingBar: StateFlow<Boolean> = _showConnectingBar

    fun onNetworkAvailable() {
        _showConnectingBar.update { false }
        // todo this code triggers redundant requests and balance updates. Needs research
//        viewModelScope.launch {
//            checkAppVersion()
//        }
    }

    fun onConnectionLost() {
        _showConnectingBar.update { true }
    }

    // Each bridge request reaches this collector at most once (see TonConnectInteractor.eventsFlow).
    // Requests wait in the buffer while the wallet is locked, so no sign screen opens over the PIN.
    private fun observeTonConnectEvents() {
        tonConnectInteractor.eventsFlow().buffer(Channel.UNLIMITED).onEach { event ->
            awaitDappScreens()
            try {
                when(event.method) {
                    BridgeMethod.SEND_TRANSACTION -> {
                        // A request that is malformed, for another network or wallet, or expired is
                        // answered with BAD_REQUEST and never shown.
                        val signRequest = try {
                            tonConnectInteractor.prepareSignRequest(event.message.params, event.connection.metaId, event.connection.source.isTestnet)
                        } catch (rejected: BridgeError.Exception) {
                            tonConnectInteractor.respondDappError(event, rejected.error)
                            return@onEach
                        }

                        rootRouter.openTonSignRequestWithResult(DappModel(event.connection), event.method.title, signRequest)
                            .onSuccess { (boc, hex) ->
                                runCatching { tonConnectInteractor.sendBlockchainMessage(tonConnectInteractor.getChain(event.connection.source.isTestnet), boc) }
                                    .onSuccess {
                                        kotlin.runCatching {
                                            tonConnectInteractor.sendDappMessage(event, boc)
                                        }.onFailure {
                                            // The dApp was not told, but the message was sent.
                                            showMessage(resourceManager.getString(R.string.success_message_transaction_sent), hex)
                                            showError(it)
                                        }.onSuccess {
                                            rootRouter.openOperationSuccess(
                                                hex,
                                                if (event.connection.source.isTestnet) tonTestnetChainId else tonMainnetChainId,
                                                resourceManager.getString(R.string.success_message_transaction_sent),
                                                resourceManager.getString(jp.co.soramitsu.feature_tonconnect_impl.R.string.all_done)
                                            )
                                        }
                                    }
                                    // A message a node did not take is in doubt: its hash is shown, and the wallet's record
                                    // lets only that message go out again until its seqno settles it.
                                    .onFailure { error -> resourceManager.sendGateMessage(error)?.let { showMessage(it) } ?: showError(error) }
                            }
                            .onFailure {
                                tonConnectInteractor.respondDappError(event, BridgeError.UNKNOWN)
                            }
                    }
                    BridgeMethod.DISCONNECT -> {
                        tonConnectInteractor.disconnect(event.connection.identity())
                    }
                    BridgeMethod.UNKNOWN -> {}
                }
            } catch (e: Exception){
                showError(e)
            }
        }.launchIn(this)
    }

    // A dApp's connect link opened in the app (the universal link or tc://) takes the scanner's connect flow, but
    // only once the wallet is unlocked: nothing is fetched for it before the PIN, and an invalid link is reported
    // over the wallet, not the PIN screen. A link delivered again while its approval is open is ignored.
    private fun tonConnectLinkOpened(uri: String) {
        val link = runCatching { TonConnectLink.parse(uri) }
        val clientId = link.getOrNull()?.clientId
        if (clientId != null && !tonConnectLinksInFlight.add(clientId)) return

        viewModelScope.launch {
            try {
                awaitDappScreens()
                val parsed = link.getOrElse {
                    showError(resourceManager.getString(R.string.ton_connect_invalid_link))
                    return@launch
                }
                tonConnectInteractor.connectFromLink(parsed) { app, proofPayload ->
                    // Reading the manifest can outlast the unlock; the approval never opens over the PIN.
                    awaitDappScreens()
                    rootRouter.openTonConnectionAndWaitForResult(app, proofPayload)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showError(failure)
            } finally {
                clientId?.let(tonConnectLinksInFlight::remove)
            }
        }
    }

    private fun observeWalletConnectEvents() {
        WCDelegate.registerDelegatesIfReady()
            .onSuccess { WCDelegate.refreshConnections() }

        WCDelegate.walletEvents.buffer(Channel.UNLIMITED).onEach {
            awaitDappScreens()
            when (it) {
                is WalletConnectEvent.SessionProposal -> {
                    handleSessionProposal(it.proposal)
                }

                is WalletConnectEvent.SessionRequest -> {
                    handleSessionRequest(it.request)
                }

                else -> {}
            }
        }.stateIn(this, SharingStarted.Eagerly, null)
    }

    // A dApp request opens only once the wallet is unlocked and the PIN screen has been replaced: unlocking
    // resumes these handlers before the PIN screen navigates away, and the request screens cannot be reached
    // from it. A wallet that locks again meanwhile waits for the PIN again.
    private suspend fun awaitDappScreens() {
        do {
            WalletSessionLock.awaitUnlocked()
            rootRouter.awaitDappRoutes()
        } while (WalletSessionLock.isLocked())
    }

    private suspend fun handleSessionRequest(sessionRequest: WalletConnectRequest) {
        val pendingListOfSessionRequests =
            interactor.getPendingListOfSessionRequests(sessionRequest.topic)
        if (pendingListOfSessionRequests.isEmpty()) {
            return
        }
        rootRouter.openWalletConnectSessionRequest(sessionRequest.topic)
    }

    private fun handleSessionProposal(sessionProposal: WalletConnectProposal) {
        rootRouter.openWalletConnectSessionProposal(sessionProposal.pairingTopic)
    }
}
