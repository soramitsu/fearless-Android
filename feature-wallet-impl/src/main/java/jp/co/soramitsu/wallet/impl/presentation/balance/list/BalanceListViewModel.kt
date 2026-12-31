package jp.co.soramitsu.wallet.impl.presentation.balance.list

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinPaymentRequest
import jp.co.soramitsu.common.data.network.ton.TonPaymentRequest
import jp.co.soramitsu.runtime.ext.universalWalletBitcoinIndexerNetwork
import jp.co.soramitsu.common.feedback.TransferSeal
import android.util.Log
import android.widget.LinearLayout
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.SwipeableState
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import co.jp.soramitsu.walletconnect.domain.WalletConnectInteractor
import co.jp.soramitsu.walletconnect.model.WalletConnectPairingExpiredException
import co.jp.soramitsu.walletconnect.model.WalletConnectUriException
import dagger.hilt.android.lifecycle.HiltViewModel
import java.math.BigDecimal
import java.math.BigInteger
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import jp.co.soramitsu.account.api.domain.PendulumPreInstalledAccountsScenario
import jp.co.soramitsu.account.api.domain.UniversalWalletPasswordNotice
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.account.api.domain.interfaces.TotalBalanceUseCase
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.account.api.domain.model.TotalBalance
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.account.api.domain.model.supportedEcosystemWithIconAddress
import jp.co.soramitsu.account.api.domain.model.supportedEcosystems
import jp.co.soramitsu.account.api.presentation.account.CapturedPortfolioHeader
import jp.co.soramitsu.account.api.presentation.account.capturedPortfolioHeaderFlow
import jp.co.soramitsu.account.api.presentation.account.portfolioBalanceCaption
import jp.co.soramitsu.account.api.presentation.account.presentTotalBalance
import jp.co.soramitsu.androidfoundation.coroutine.CoroutineManager
import jp.co.soramitsu.common.BuildConfig
import jp.co.soramitsu.common.address.AddressIconGenerator
import jp.co.soramitsu.common.address.AddressModel
import jp.co.soramitsu.common.address.createAddressModel
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.compose.component.ActionItemType
import jp.co.soramitsu.common.compose.component.AssetBalanceViewState
import jp.co.soramitsu.common.compose.component.ChainSelectorViewStateWithFilters
import jp.co.soramitsu.common.compose.component.MainToolbarViewStateWithFilters
import jp.co.soramitsu.common.compose.component.MultiToggleButtonState
import jp.co.soramitsu.common.compose.component.SwipeState
import jp.co.soramitsu.common.compose.component.ToolbarHomeIconState
import jp.co.soramitsu.common.compose.models.LoadableListPage
import jp.co.soramitsu.common.compose.models.ScreenLayout
import jp.co.soramitsu.common.compose.utils.PageScrollingCallback
import jp.co.soramitsu.common.compose.viewstate.AssetListItemShimmerViewState
import jp.co.soramitsu.common.compose.viewstate.AssetListItemViewState
import jp.co.soramitsu.common.data.network.coingecko.FiatChooserEvent
import jp.co.soramitsu.common.data.network.coingecko.FiatCurrency
import jp.co.soramitsu.common.data.network.config.ProductFeatureToggleStore
import jp.co.soramitsu.common.data.storage.UpdateSecurityNoticeTracker
import jp.co.soramitsu.common.domain.FiatCurrencies
import jp.co.soramitsu.common.domain.GetAvailableFiatCurrencies
import jp.co.soramitsu.common.domain.SelectedFiat
import jp.co.soramitsu.common.domain.model.NetworkIssueType
import jp.co.soramitsu.common.feedback.ArrivalDetector
import jp.co.soramitsu.common.feedback.FeedbackCue
import jp.co.soramitsu.common.feedback.TransferFeedback
import jp.co.soramitsu.common.feedback.TransferMoments
import jp.co.soramitsu.common.model.AssetMetadataDescriptorStore
import jp.co.soramitsu.common.model.AssetMetadataTrust
import jp.co.soramitsu.common.model.NetworkScanKey
import jp.co.soramitsu.common.model.PriceTrust
import jp.co.soramitsu.common.model.WalletEcosystem
import jp.co.soramitsu.common.resources.ClipboardManager
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.utils.Event
import jp.co.soramitsu.common.utils.combine
import jp.co.soramitsu.common.utils.formatFiat
import jp.co.soramitsu.common.utils.formatting.shortenAddress
import jp.co.soramitsu.common.utils.greaterThanOrEquals
import jp.co.soramitsu.common.utils.inBackground
import jp.co.soramitsu.common.utils.lessThan
import jp.co.soramitsu.common.utils.orZero
import jp.co.soramitsu.common.view.bottomSheet.list.dynamic.DynamicListBottomSheet
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.coredb.dao.emptyAccountIdValue
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.nft.data.pagination.PaginationRequest
import jp.co.soramitsu.nft.domain.NFTInteractor
import jp.co.soramitsu.nft.domain.models.NFTCollection
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.ChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.defaultChainSort
import jp.co.soramitsu.runtime.multiNetwork.chain.model.pendulumChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraMainChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraTestChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonMainnetChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonTestnetChainId
import jp.co.soramitsu.runtime.multiNetwork.tokengroups.PortfolioVisibility
import jp.co.soramitsu.irohaconnect.api.IrohaConnectLinks
import jp.co.soramitsu.tonconnect.api.domain.TonConnectInteractor
import jp.co.soramitsu.tonconnect.api.domain.connectFromLink
import jp.co.soramitsu.tonconnect.api.model.TonConnectLink
import jp.co.soramitsu.wallet.api.presentation.WalletRouter as WalletRouterApi
import jp.co.soramitsu.wallet.impl.data.network.blockchain.balance.NetworkScanStateStore
import jp.co.soramitsu.wallet.impl.data.network.blockchain.updaters.BalanceUpdateTrigger
import jp.co.soramitsu.wallet.impl.domain.ChainInteractor
import jp.co.soramitsu.wallet.impl.domain.CurrentAccountAddressUseCase
import jp.co.soramitsu.wallet.impl.domain.QR_PREFIX_WALLET_CONNECT
import jp.co.soramitsu.wallet.impl.domain.SendPausePolicy
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletInteractor
import jp.co.soramitsu.wallet.impl.domain.model.amountFromPlanks
import jp.co.soramitsu.wallet.impl.domain.model.AssetWithStatus
import jp.co.soramitsu.wallet.impl.presentation.AssetListHelper
import jp.co.soramitsu.wallet.impl.presentation.AssetPayload
import jp.co.soramitsu.wallet.impl.presentation.WalletRouter
import jp.co.soramitsu.wallet.impl.presentation.balance.assetActions.buy.BuyMixin
import jp.co.soramitsu.wallet.impl.presentation.balance.chainselector.toChainItemState
import jp.co.soramitsu.wallet.impl.presentation.balance.list.model.AssetType
import jp.co.soramitsu.wallet.impl.presentation.balance.list.model.BalanceListItemModel
import jp.co.soramitsu.wallet.impl.presentation.balance.list.model.toAssetState
import jp.co.soramitsu.wallet.impl.presentation.balance.nft.list.models.NFTCollectionsScreenModel
import jp.co.soramitsu.wallet.impl.presentation.balance.nft.list.models.NFTCollectionsScreenView
import jp.co.soramitsu.wallet.impl.presentation.balance.nft.list.models.ScreenModel
import jp.co.soramitsu.wallet.impl.presentation.model.ControllerDeprecationWarningModel
import jp.co.soramitsu.wallet.impl.presentation.model.toModel
import jp.co.soramitsu.wallet.impl.presentation.send.showSendPausedSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val CURRENT_ICON_SIZE = 40

/** Both the header and network chips must allow switching between TON networks. */
internal fun isNetworkSelectionAllowed(selectedChainId: ChainId?, chainCount: Int): Boolean =
    selectedChainId != null || chainCount > 1

internal fun forcedPortfolioChainId(
    isPendulumMode: Boolean,
    supportedEcosystems: Set<WalletEcosystem>,
    savedChainId: ChainId?
): ChainId? = when {
    isPendulumMode -> pendulumChainId
    supportedEcosystems == setOf(WalletEcosystem.Ton) ->
        if (savedChainId == tonTestnetChainId) tonTestnetChainId else tonMainnetChainId
    else -> null
}

@HiltViewModel
class BalanceListViewModel @Inject constructor(
    private val interactor: WalletInteractor,
    private val chainInteractor: ChainInteractor,
    private val addressIconGenerator: AddressIconGenerator,
    private val router: WalletRouter,
    private val getAvailableFiatCurrencies: GetAvailableFiatCurrencies,
    private val selectedFiat: SelectedFiat,
    private val accountInteractor: AccountInteractor,
    private val resourceManager: ResourceManager,
    private val clipboardManager: ClipboardManager,
    private val currentAccountAddress: CurrentAccountAddressUseCase,
    private val getTotalBalance: TotalBalanceUseCase,
    private val pendulumPreInstalledAccountsScenario: PendulumPreInstalledAccountsScenario,
    private val nftInteractor: NFTInteractor,
    private val walletConnectInteractor: WalletConnectInteractor,
    private val coroutineManager: CoroutineManager,
    private val tonConnectInteractor: TonConnectInteractor,
    private val networkScanStateStore: NetworkScanStateStore,
    private val assetMetadataDescriptorStore: AssetMetadataDescriptorStore,
    private val featureToggleStore: ProductFeatureToggleStore,
    private val sendPausePolicy: SendPausePolicy,
    private val portfolioVisibility: PortfolioVisibility,
    private val portfolioPreferences: PortfolioPresentationPreferences,
    private val tokenGroupRegistry: jp.co.soramitsu.runtime.multiNetwork.tokengroups.TokenGroupRegistry,
    private val updateSecurityNotice: UpdateSecurityNoticeTracker,
    private val universalPasswordNotice: UniversalWalletPasswordNotice = UniversalWalletPasswordNotice.NONE,
    private val buyMixin: BuyMixin.Presentation = NoBuyProviders,
) : BaseViewModel(), WalletScreenInterface, BuyMixin by buyMixin {

    private var awaitAssetsJob: Job? = null

    private val _showFiatChooser = MutableLiveData<FiatChooserEvent>()
    val showFiatChooser: LiveData<FiatChooserEvent> = _showFiatChooser

    private val _showUnsupportedChainAlert = MutableLiveData<Event<Unit>>()
    val showUnsupportedChainAlert: LiveData<Event<Unit>> = _showUnsupportedChainAlert

    private val _showUpdateSecurityNotice = MutableLiveData<Event<Unit>>()
    val showUpdateSecurityNotice: LiveData<Event<Unit>> = _showUpdateSecurityNotice

    private val _showUniversalPasswordNotice = MutableLiveData<Event<UniversalPasswordNoticeState>>()
    val showUniversalPasswordNotice: LiveData<Event<UniversalPasswordNoticeState>> = _showUniversalPasswordNotice

    private val _universalPasswordSwitchResult = MutableLiveData<Event<UniversalPasswordNoticeState>>()
    val universalPasswordSwitchResult: LiveData<Event<UniversalPasswordNoticeState>> = _universalPasswordSwitchResult

    // Declared before init, which starts the notice observer.
    private val universalPasswordNoticeCheck = MutableStateFlow(0)

    // Tokens arriving (brand kit SPEC part 2): token amounts compared with values already known for
    // the same wallet and asset, only while the wallet is on screen. It reads the list the wallet
    // already loads; it adds no request.
    private val arrivalDetector = ArrivalDetector()
    private val _arrivalPulse = MutableStateFlow(0)
    val arrivalPulse: StateFlow<Int> = _arrivalPulse
    private val _tokensArrived = MutableLiveData<Event<List<String>>>()
    val tokensArrived: LiveData<Event<List<String>>> = _tokensArrived

    @Volatile
    private var screenVisible = false

    fun onScreenVisibilityChanged(visible: Boolean) {
        screenVisible = visible
    }

    private fun observeArrivals(walletId: Long, assets: List<AssetWithStatus>) {
        val holdings = assets.map { (asset, _, _) ->
            ArrivalDetector.Holding(
                assetKey = PortfolioPresentationPreferences.assetKey(asset.token.configuration.chainId, asset.token.configuration.id),
                amount = asset.total,
                hidden = asset.enabled == false,
                symbol = asset.token.configuration.symbol.uppercase()
            )
        }
        val arrival = arrivalDetector.observe(walletId, holdings, System.nanoTime() / NANOS_PER_MILLI, screenVisible) ?: return
        _arrivalPulse.update { it + 1 }
        _tokensArrived.postValue(Event(arrival.symbols))
    }

    /**
     * Debug builds only (a device walk without real funds): shows the arrival effect as a real
     * arrival would, or opens the success screen as a submitted transfer would. Nothing is sent
     * or received; no balance changes.
     */
    fun debugSimulateFeedback(sent: Boolean) {
        if (sent) {
            TransferMoments.markSent(System.nanoTime() / NANOS_PER_MILLI)
            TransferFeedback.cue(FeedbackCue.Sent)
            router.openOperationSuccess(null, null)
        } else {
            _arrivalPulse.update { it + 1 }
            _tokensArrived.postValue(Event(listOf("TEST")))
        }
    }

    private val _openPlayMarket = MutableLiveData<Event<Unit>>()
    val openPlayMarket: LiveData<Event<Unit>> = _openPlayMarket

    private val mutableScreenLayoutFlow = MutableStateFlow(ScreenLayout.Grid)

    private val mutableNFTPaginationRequestFlow = MutableSharedFlow<PaginationRequest>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val pageScrollingCallback = object : PageScrollingCallback {
        override fun onAllPrevPagesScrolled() {
            mutableNFTPaginationRequestFlow.tryEmit(PaginationRequest.Prev)
        }

        override fun onAllNextPagesScrolled() {
            mutableNFTPaginationRequestFlow.tryEmit(PaginationRequest.Next(100))
        }
    }

    private val currentMetaAccountFlow = accountInteractor.selectedLightMetaAccountFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val currentWalletRecoveryStateFlow = currentMetaAccountFlow.flatMapLatest { metaAccount ->
        accountInteractor.walletRecoveryRequiredFlow(metaAccount.id).map { isRecoveryRequired ->
            metaAccount to isRecoveryRequired
        }
    }

    private val chainsFlow = chainInteractor.getChainsFlow()
        .map { chains -> chains.map { it.toChainItemState() } }
        .inBackground()

    private val selectedChainId = MutableStateFlow<ChainId?>(null)
    private val allowSelectChain = MutableStateFlow(false)

    // The home search (one list, web 4.2.9 parity); another wallet starts with an empty one.
    private val portfolioSearch = MutableStateFlow("")
    private var portfolioSearchWalletId: Long? = null

    private val selectedChainItemFlow =
        combine(selectedChainId, chainsFlow) { selectedChainId, chains ->
            allowSelectChain.value = isNetworkSelectionAllowed(selectedChainId, chains.size)
            selectedPortfolioChainItem(selectedChainId, chains)
        }

    private val networkIssueStateFlow = MutableStateFlow<WalletAssetsState.NetworkIssue?>(null)

    private val assetTypeSelectorState = MutableStateFlow(
        MultiToggleButtonState(
            currentSelection = AssetType.Currencies,
            toggleStates = AssetType.entries
        )
    )

    private val showNetworkIssues = MutableStateFlow(false)

    private val currentAssetsFlow = MutableStateFlow<List<AssetWithStatus>>(emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    private val showTestnetsFlow = currentMetaAccountFlow
        .map { it.id }
        .distinctUntilChanged()
        .flatMapLatest(portfolioPreferences::observeShowTestnets)

    private val baseAssetStates = combine(
        interactor.assetsFlowAndAccount(),
        chainInteractor.getChainsFlow(),
        selectedChainId,
        interactor.selectedMetaAccountFlow(),
        interactor.observeSelectedAccountChainSelectFilter(),
        showTestnetsFlow
    )  { (walletId: Long, assets: List<AssetWithStatus>),
        chains: List<Chain>,
        selectedChainId: ChainId?,
        currentMetaAccount: MetaAccount,
        filter: ChainSelectorViewStateWithFilters.Filter,
        showTestnets: Boolean ->

        if (currentMetaAccount.id != walletId) {
            return@combine AssetsLoadingState.Loading()
        }

        observeArrivals(walletId, assets)

        // The first list of a wallet in this version holds exactly what earlier versions left hidden.
        portfolioPreferences.rememberLegacyHiddenAssets(walletId) {
            assets.filter { it.asset.enabled == false }.mapTo(mutableSetOf()) { (asset, _, _) ->
                PortfolioPresentationPreferences.assetKey(asset.token.configuration.chainId, asset.token.configuration.id)
            }
        }

        val selectedAccountFavoriteChains = currentMetaAccount.favoriteChains
        val chainsById = chains.associateBy(Chain::id)

        val chainsWithFavoriteInfo = chains.map { chain ->
            chain to (selectedAccountFavoriteChains[chain.id]?.isFavorite == true)
        }

        val filteredChains = when {
            selectedChainId != null -> chains.filter { it.id == selectedChainId }
            filter == ChainSelectorViewStateWithFilters.Filter.All -> chainsWithFavoriteInfo.map { it.first }

            filter == ChainSelectorViewStateWithFilters.Filter.Favorite ->
                chainsWithFavoriteInfo.filter { (_, isFavorite) -> isFavorite }.map { it.first }

            filter == ChainSelectorViewStateWithFilters.Filter.Popular ->
                chainsWithFavoriteInfo.filter { (chain, _) ->
                    chain.rank != null && !portfolioVisibility.isTestnet(chain)
                }.sortedBy { (chain, _) ->
                    chain.rank
                }.map { it.first }

            else -> emptyList()
        }

        val scopedAssets = assets.filter { (asset, _, _) ->
            (selectedChainId == null && filter == ChainSelectorViewStateWithFilters.Filter.All) ||
                asset.token.configuration.chainId == selectedChainId ||
                filteredChains.any { it.id == asset.token.configuration.chainId }
        }

        val filteredAssets = scopedAssets.filter { (asset, _, _) ->
            val chainId = asset.token.configuration.chainId
            val chain = chainsById[chainId] ?: return@filter false

            portfolioVisibility.isVisible(
                enabled = asset.enabled,
                total = asset.total,
                chain = chain,
                asset = asset.token.configuration,
                isFavourite = selectedAccountFavoriteChains[chainId]?.isFavorite == true,
                isOnlySelectedNetwork = chainId == selectedChainId,
                isSendVetoed = sendPausePolicy.isPaused(chain),
                showTestnets = showTestnets
            )
        }

        currentAssetsFlow.update { filteredAssets }

        val filteredAssetsIncludingUnavailable = filteredAssets

        // Subtotals, network order and the header total count the same set: every holding that is
        // neither hidden nor on a testnet, independent of the network display filter.
        val accountingAssets = assets.filter {
            val chain = chainsById[it.asset.token.configuration.chainId]
            chain != null && portfolioVisibility.isCountedInTotals(it.asset.enabled, chain)
        }
        val accountingItems = AssetListHelper.processAssets(
            assets = accountingAssets,
            filteredChains = chains,
            metadataDescriptor = assetMetadataDescriptorStore::get,
            isTestnet = portfolioVisibility::isTestnet,
            hasTrustedPrice = portfolioVisibility::hasTrustedPrice
        )
        val accountingItemsByNetwork = accountingItems.groupBy { it.canonicalIdentity.chainId }

        val balanceListItems = AssetListHelper.processAssets(
            assets = filteredAssetsIncludingUnavailable,
            filteredChains = filteredChains,
            selectedChainId = selectedChainId,
            metadataDescriptor = assetMetadataDescriptorStore::get,
            isTestnet = portfolioVisibility::isTestnet,
            hasTrustedPrice = portfolioVisibility::hasTrustedPrice
        )

        val presentedItems = AssetListHelper.filterForPortfolioPresentation(
            assets = balanceListItems,
            assetDiscoveryShadowEnabled = featureToggleStore.assetDiscoveryShadowEnabled
        )
        val networkOrderedItems = AssetListHelper.sortByNetwork(presentedItems, accountingItems)
        val itemsByNetwork = networkOrderedItems.groupBy { it.canonicalIdentity.chainId }

        val assetStates: List<AssetListItemViewState> = networkOrderedItems
            .mapIndexed { index, item ->
                val networkItems = itemsByNetwork.getValue(item.canonicalIdentity.chainId)
                val accountingNetworkItems = accountingItemsByNetwork[item.canonicalIdentity.chainId].orEmpty()
                val networkFiatSubtotal = AssetListHelper.trustedFiatSubtotal(accountingNetworkItems)
                    ?.formatFiat(item.token.fiatSymbol)
                val networkAccountLabel = item.chain
                    ?.let(currentMetaAccount::address)
                    ?.shortenAddress()
                    ?: item.chainAccountName
                if (currentMetaAccount.id == walletId) {
                    item.toAssetState(index, networkFiatSubtotal, networkItems.size, resourceManager.getString(R.string.portfolio_balance_unavailable))
                        .copy(networkAccountLabel = networkAccountLabel)
                } else {
                    // invoke shimmers
                    item.toAssetState(index, networkFiatSubtotal, networkItems.size, resourceManager.getString(R.string.portfolio_balance_unavailable))
                        .copy(
                            assetTransferableBalance = null,
                            assetTotalBalance = null,
                            networkAccountLabel = networkAccountLabel
                        )
                }
            }

        // What the total leaves out is wallet-wide like the total, whatever the network filter.
        val hiddenItems = AssetListHelper.processAssets(
            assets = assets.filter { (asset, _, _) ->
                val chain = chainsById[asset.token.configuration.chainId]
                asset.enabled == false && chain != null && !portfolioVisibility.isTestnet(chain)
            },
            filteredChains = chains,
            metadataDescriptor = assetMetadataDescriptorStore::get,
            isTestnet = portfolioVisibility::isTestnet,
            hasTrustedPrice = portfolioVisibility::hasTrustedPrice
        )

        val portfolioAssets = networkOrderedItems.zip(assetStates).map { (raw, state) ->
            PortfolioAsset(state, raw.total, raw.fiatAmount, raw.token.fiatSymbol, raw.chain?.rank)
        }
        val availableAssets = PortfolioGroupMembers.includeUnfunded(
            holdings = (accountingItems + hiddenItems).map { raw ->
                PortfolioAsset(raw.toAssetState(unavailableText = resourceManager.getString(R.string.portfolio_balance_unavailable)).copy(networkAccountLabel = raw.chain?.let(currentMetaAccount::address)?.shortenAddress()),
                    raw.total, raw.fiatAmount, raw.token.fiatSymbol, raw.chain?.rank)
            }, chains = chains, groups = tokenGroupRegistry.resolve(chains),
            hasAccount = { chain -> currentMetaAccount.accountId(chain)?.let { !it.contentEquals(emptyAccountIdValue) } == true },
            accountLabel = { chain -> currentMetaAccount.address(chain)?.shortenAddress() }
        )

        AssetsLoadingState.Loaded(
            assetStates,
            allAssetsHidden = areAllPortfolioAssetsHidden(scopedAssets.map { it.asset.enabled }),
            exclusions = AssetListHelper.portfolioExclusions(
                countedItems = accountingItems,
                hiddenItems = hiddenItems
            ),
            walletId = walletId,
            selectedNetwork = selectedChainId,
            portfolioAssets = portfolioAssets,
            availableAssets = availableAssets,
            // Chips: every network the wallet holds something on (whatever the filter), the selected one kept.
            networkOptions = PortfolioDiscovery.networks(
                availableAssets + portfolioAssets,
                selectedChainId?.let { id -> chainsById[id]?.let { PortfolioNetworkOption(id, it.name) } }
            ),
            networkGroup = filter.takeIf { selectedChainId == null && it != ChainSelectorViewStateWithFilters.Filter.All },
            networkFilterAvailable = isNetworkSelectionAllowed(selectedChainId, chains.size),
            walletHasPositiveBalance = accountingItems.any {
                it.total?.signum() == 1 && it.metadataTrust == AssetMetadataTrust.Verified
            },
            walletHasUnknownBalance = AssetListHelper.hasUnknownCountedBalance(accountingAssets)
        )
    }.distinctUntilChanged()
        .onStart { emit(buildInitialAssetsList()) }
    .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AssetsLoadingState.Loading()
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val reviewedHiddenFundedAssetsFlow = currentMetaAccountFlow
        .map { it.id }
        .distinctUntilChanged()
        .flatMapLatest(portfolioPreferences::observeReviewedHiddenFundedAssets)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val hiddenFundedDismissalFlow = currentMetaAccountFlow.map { it.id }.distinctUntilChanged()
        .flatMapLatest(portfolioPreferences::observeHiddenFundedDismissal)

    private val freshAssetStates = combine(
        baseAssetStates,
        currentMetaAccountFlow,
        networkScanStateStore.states,
        reviewedHiddenFundedAssetsFlow,
        hiddenFundedDismissalFlow
    ) { state, wallet, scanStates, reviewedHiddenFundedAssets, dismissedFingerprint ->
        if (state !is AssetsLoadingState.Loaded || state.walletId != wallet.id) return@combine AssetsLoadingState.Loading()

        state.with(
            // Announced once: again only when another hidden asset holds funds.
            hiddenFundedNoticeCount = portfolioPreferences.hiddenFundedNoticeCount(state.exclusions.hiddenFundedAssetKeys, reviewedHiddenFundedAssets, dismissedFingerprint),
            assets = state.assets.map { asset ->
                val scanState = scanStates[NetworkScanKey(wallet.id, asset.chainId)]
                asset.copy(
                    networkLastSuccessMillis = scanState?.lastSuccessMillis,
                    networkIsStale = scanState?.isStale == true,
                    networkSyncError = scanState?.errorMessage,
                    networkScanCoverage = scanState?.coverage?.name ?: when (asset.ecosystemId) {
                        "bitcoin" -> "Limited"
                        "solana", "iroha", "ton" -> "Complete"
                        else -> "CatalogOnly"
                    }
                )
            }
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AssetsLoadingState.Loading()
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val portfolioUiFlow = currentMetaAccountFlow.map { it.id }.distinctUntilChanged()
        .flatMapLatest { id -> portfolioPreferences.observeUi(id).map { id to it } }

    private val assetStates = combine(
        freshAssetStates, portfolioUiFlow, tokenGroupRegistry.observeResolvedGroups(), portfolioSearch
    ) { state, preference, groups, query ->
        if (state !is AssetsLoadingState.Loaded || state.walletId != preference.first) return@combine AssetsLoadingState.Loading()
        val states = state.assets.associateBy { it.rowKey }
        // Search narrows exact holdings before they are grouped; zero balances it finds are listed (builder).
        val searching = query.isNotBlank()
        val visible = state.portfolioAssets.map { it.copy(state = states[it.key] ?: it.state) }
            .filter { PortfolioDiscovery.matches(it, query) }
        state.with(
            assets = if (searching) visible.map { it.state } else state.assets,
            portfolioItems = PortfolioListBuilder.build(visible, state.availableAssets.filter { it.state.isHidden },
                groups, preference.second, state.selectedNetwork, state.walletHasPositiveBalance, state.walletHasUnknownBalance,
                searching),
            portfolioUi = preference.second, tokenGroups = groups, searchQuery = query
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AssetsLoadingState.Loading())

    @OptIn(FlowPreview::class)
    private fun createNFTCollectionScreenViewsFlow(): Flow<Pair<LoadableListPage<NFTCollectionsScreenView>, ScreenLayout>> {
        return channelFlow {
            val isLoadingCompleted = AtomicBoolean(true)

            val pullToRefreshHelperFlow = BalanceUpdateTrigger.observe()
                .map { PaginationRequest.Start(100) }

            val paginationRequestHelperFlow =
                merge(mutableNFTPaginationRequestFlow, pullToRefreshHelperFlow)
                    .onStart { emit(PaginationRequest.Start(100)) }
                    .onEach { request ->
                        val screenModel = when (request) {
                            is PaginationRequest.Start -> ScreenModel.Reloading

                            is PaginationRequest.Prev -> ScreenModel.PreviousPageLoading

                            is PaginationRequest.Next -> ScreenModel.NextPageLoading

                            is PaginationRequest.ProceedFromLastPage -> ScreenModel.NextPageLoading
                        }

                        send(screenModel to mutableScreenLayoutFlow.value)
                    }.debounce(300L)
                    .filter { isLoadingCompleted.get() }
                    .onEach { isLoadingCompleted.set(false) }
                    .shareIn(viewModelScope, SharingStarted.Eagerly, 1)

            nftInteractor.collectionsFlow(
                paginationRequestFlow = paginationRequestHelperFlow,
                // Network filters are presentation-only. Keeping discovery on the all-network
                // stream prevents a selected filter from pausing background NFT synchronization.
                chainSelectionFlow = flowOf(null)
            ).onEach {
                isLoadingCompleted.set(true)
            }.combine(mutableScreenLayoutFlow) { allNFTCollectionsData, screenLayout ->
                allNFTCollectionsData to screenLayout
            }.combine(selectedChainId) { (allNFTCollectionsData, screenLayout), selectedNetworkId ->
                val chainsWithFailedRequests = mutableSetOf<String>()

                val successfulCollections = ArrayDeque<NFTCollection.Loaded.Result>()
                    .apply {
                        allNFTCollectionsData.forEach {
                            if (selectedNetworkId != null && it is NFTCollection.Loaded && it.chainId != selectedNetworkId) {
                                return@forEach
                            }
                            if (it is NFTCollection.Reloading) {
                                send(ScreenModel.Reloading to screenLayout)
                                return@combine
                            }

                            if (it is NFTCollection.Loaded.WithFailure) {
                                chainsWithFailedRequests.add(it.chainName)
                            }

                            if (it is NFTCollection.Loaded.Result) {
                                addLast(it)
                            }
                        }
                    }

                val screenModel =
                    if (successfulCollections.isEmpty() && chainsWithFailedRequests.isNotEmpty()) {
                        // todo move error state to the ndt list screen
//                        withContext(Dispatchers.Main.immediate) {
//                            showError(resourceManager.getString(R.string.nft_load_error))
//                        }

                        ScreenModel.ReadyToRender(
                            result = successfulCollections,
                            screenLayout = screenLayout,
                            onItemClick = {}
                        )
                    } else {
                        // todo move error state to the ndt list screen
//                        if (successfulCollections.isNotEmpty() && chainsWithFailedRequests.isNotEmpty()) {
//                            withContext(Dispatchers.Main.immediate) {
//                                showError("${resourceManager.getString(R.string.nft_load_error)} (${chainsWithFailedRequests.joinToString(", ")})")
//                            }
//                        }

                        ScreenModel.ReadyToRender(
                            result = successfulCollections,
                            screenLayout = screenLayout,
                            onItemClick = ::onNFTCollectionClick
                        )
                    }

                send(screenModel to screenLayout)
            }.launchIn(this)
        }.distinctUntilChangedBy { (screenModel, screenLayout) ->
            "${screenModel::class.simpleName}::${screenLayout.name}"
        }.flowOn(coroutineManager.default)
    }

    private fun onNFTCollectionClick(collection: NFTCollection.Loaded.Result.Collection) {
        router.openNftCollection(
            collection.chainId,
            collection.contractAddress,
            collection.collectionName
        )
    }

    private val assetTypeState: Flow<WalletAssetsState> = combine(
        assetTypeSelectorState,
        assetStates,
        nftInteractor.nftFiltersFlow(),
        createNFTCollectionScreenViewsFlow(),
        networkIssueStateFlow
    ) { selectorState, assetStates, filters, (pageViews, screenLayout), networkIssueState ->
        when (selectorState.currentSelection) {
            AssetType.Currencies -> {
                val isSelectedChainHasIssues = networkIssueState != null
                if (isSelectedChainHasIssues) {
                    requireNotNull(networkIssueState)
                } else {
                    // Rows are network-scoped, so Hide acts on exactly one (chainId, assetId).
                    WalletAssetsState.Assets(
                        assets = assetStates,
                        isHideVisible = true
                    )
                }
            }

            AssetType.NFTs -> {
                WalletAssetsState.NftAssets(
                    NFTCollectionsScreenModel(
                        areFiltersApplied = filters.any { (_, isEnabled) -> isEnabled },
                        screenLayout = screenLayout,
                        loadableListPage = pageViews,
                        onFiltersIconClick = { router.openNFTFilter() },
                        onScreenLayoutChanged = { mutableScreenLayoutFlow.value = it },
                        pageScrollingCallback = pageScrollingCallback
                    )
                )
            }
        }
    }

    private fun observeFiatSymbolChange() {
        combine(
            selectedFiat.flow(),
            getAvailableFiatCurrencies.flow()
        ) { selectedFiat: String, fiatCurrencies: FiatCurrencies ->
            fiatCurrencies.associateBy { it.id }[selectedFiat]?.symbol
        }
            .mapNotNull { it }
            .onEach {
                sync()
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, initialValue = null)
    }

    private fun observeToolbarStates() {
        currentAddressModelFlow().onEach { addressModel ->
            toolbarState.update { prevState ->
                val newWalletIconState = when (prevState.homeIconState) {
                    is ToolbarHomeIconState.Navigation -> ToolbarHomeIconState.Wallet(walletIcon = addressModel.image)
                    is ToolbarHomeIconState.Wallet -> (prevState.homeIconState as ToolbarHomeIconState.Wallet).copy(
                        walletIcon = addressModel.image
                    )
                }
                prevState.copy(
                    title = addressModel.nameOrAddress,
                    homeIconState = newWalletIconState,
                )
            }
        }.launchIn(viewModelScope)

        combine(
            interactor.observeSelectedAccountChainSelectFilter(),
            selectedChainItemFlow,
            allowSelectChain
        ) { filter, chain, allowChainSelect ->
            toolbarState.update { prevState ->
                prevState.copy(
                    selectorViewState = ChainSelectorViewStateWithFilters(
                        selectedChainName = chain?.title,
                        selectedChainId = chain?.id,
                        selectedChainImageUrl = chain?.imageUrl,
                        filterApplied = filter,
                        allowChainSelection = allowChainSelect
                    )
                )
            }
        }.launchIn(viewModelScope)
    }

    private fun observeNetworkIssues() {
        combine(
            currentAssetsFlow,
            interactor.networkIssuesFlow(),
            selectedChainId
        ) { currentAssets, networkIssues, selectedChainId ->
            if (selectedChainId == null) return@combine null

            val isAllAssetsWithProblems =
                currentAssets.isNotEmpty() && currentAssets.filter { it.asset.token.configuration.chainId == selectedChainId }
                    .all {
                        it.asset.freeInPlanks == null || it.asset.freeInPlanks.lessThan(
                            BigInteger.ZERO
                        )
                    }
            if (isAllAssetsWithProblems.not()) return@combine null

            val selectedChainIssue = networkIssues[selectedChainId] ?: NetworkIssueType.Network

            WalletAssetsState.NetworkIssue(
                selectedChainId,
                selectedChainIssue,
                false
            )
        }.onEach { newState ->
            networkIssueStateFlow.update { newState }
        }.launchIn(viewModelScope)
    }

    // we open screen - no assets in the list
    private suspend fun buildInitialAssetsList(): AssetsLoadingState {
        return withContext(coroutineManager.default) {
            val currentMetaAccount = accountInteractor.selectedLightMetaAccount()
            val assets = chainInteractor.getChainAssets()

            val shimmers = when {
                currentMetaAccount.supportedEcosystems() == setOf(WalletEcosystem.Ton) -> {
                    // An empty catalog (first start offline) shows no placeholder rather than failing the home screen.
                    val tonAsset = assets.firstOrNull {
                        it.chainId == (selectedChainId.value ?: tonMainnetChainId) && it.isUtility
                    }
                    listOfNotNull(
                        tonAsset?.let {
                            AssetListItemShimmerViewState(
                                assetIconUrl = it.iconUrl,
                                assetChainUrls = listOf(it.chainIcon ?: it.iconUrl)
                            )
                        }
                    )
                }
                else -> {
                    assets
                        .asSequence()
                        .sortedWith(defaultChainAssetListSort())
                        .take(10)
                        .map { chainAsset ->
                            chainAsset.chainId to AssetListItemShimmerViewState(
                                assetIconUrl = chainAsset.iconUrl,
                                assetChainUrls = listOf(chainAsset.chainIcon ?: chainAsset.iconUrl)
                            )
                        }
                        .filter { selectedChainId.value == null || selectedChainId.value == it.first }
                        .map { it.second }
                        .toList()
                }
            }

            AssetsLoadingState.Loading(shimmers)
        }
    }

    /**
     * Debug builds only (a device walk without real funds): drives the seal's stages over the wallet
     * (brand kit SPEC v4 part 3). `accepted` also opens the success screen, as a real acceptance does,
     * so the figure can be seen continuing there. Nothing is signed or sent.
     */
    fun debugSeal(stage: String) {
        val now = TransferSeal.nowMs()
        when (stage) {
            "ready" -> TransferSeal.ready(now, shownOver = true)
            "signed" -> TransferSeal.signed(now)
            "sent" -> TransferSeal.sent(now)
            "accepted" -> {
                TransferSeal.accepted(now)
                TransferMoments.markSent(System.nanoTime() / NANOS_PER_MILLI)
                TransferFeedback.cue(FeedbackCue.Sent)
                TransferSeal.set(TransferSeal.record.value.copy(shownOver = false))
                router.openOperationSuccess(null, null)
            }
            "failed" -> {
                TransferSeal.failed(now)
                TransferFeedback.cue(FeedbackCue.Failed)
            }
            "clear" -> TransferSeal.clear()
        }
    }

    private fun defaultChainAssetListSort() = compareBy<Asset> { it.isTestNet }
        .thenBy { it.chainId.defaultChainSort() }
        .thenBy { it.chainName }

    val state = MutableStateFlow(WalletState.default)

    /** When the current sync began (SPEC v4 part 2): the app's start, then each refresh, wallet or network-filter change. */
    private val syncEpochMillis = MutableStateFlow(processStartWallMillis())

    private fun subscribeScreenState() {
        var syncWalletId: Long? = null
        var syncFilter: ChainId? = null
        var syncFilterSeen = false
        combine(
            networkScanStateStore.states,
            syncEpochMillis,
            currentMetaAccountFlow.map { it.id }.distinctUntilChanged(),
            selectedChainId
        ) { scans, epoch, walletId, chainFilter ->
            // A wallet or network-filter change after the first starts a new sync.
            val walletChanged = syncWalletId != null && syncWalletId != walletId
            val filterChanged = syncFilterSeen && syncFilter != chainFilter
            syncWalletId = walletId
            syncFilter = chainFilter
            syncFilterSeen = true
            if (walletChanged || filterChanged) {
                val now = System.currentTimeMillis()
                syncEpochMillis.value = now
                walletSyncCounts(scans, walletId, chainFilter, now)
            } else {
                walletSyncCounts(scans, walletId, chainFilter, epoch)
            }
        }.distinctUntilChanged().onEach {
            state.value = state.value.copy(syncCounts = it)
        }.launchIn(viewModelScope)

        assetTypeState.onEach {
            state.value = state.value.copy(assetsState = it)
        }.launchIn(viewModelScope)

        assetTypeSelectorState.onEach {
            state.value = state.value.copy(multiToggleButtonState = it)
        }.launchIn(viewModelScope)

        currentWalletRecoveryStateFlow.distinctUntilChanged().onEach { (metaAccount, isRecoveryRequired) ->
            if (portfolioSearchWalletId != metaAccount.id) {
                portfolioSearch.value = ""
                portfolioSearchWalletId = metaAccount.id
            }
            val showCurrenciesOrNftSelector =
                metaAccount.supportedEcosystems().contains(WalletEcosystem.Ethereum) || metaAccount.supportedEcosystems()
                    .contains(WalletEcosystem.Substrate)

            state.value = state.value.copy(
                isBackedUp = metaAccount.isBackedUp,
                isRecoveryRequired = isRecoveryRequired,
                scrollToTopEvent = Event(Unit),
                showCurrenciesOrNftSelector = showCurrenciesOrNftSelector
            )


            val savedChainId = interactor.getSavedChainId(metaAccount.id)
            val customChainId = forcedPortfolioChainId(
                isPendulumMode = pendulumPreInstalledAccountsScenario.isPendulumMode(metaAccount.id),
                supportedEcosystems = metaAccount.supportedEcosystems(),
                savedChainId = savedChainId
            )

            if (customChainId != null && customChainId != savedChainId) {
                interactor.saveChainId(metaAccount.id, customChainId)
            }
            selectedChainId.value = customChainId ?: savedChainId
        }.launchIn(viewModelScope)

        showNetworkIssues.onEach {
            state.value = state.value.copy(hasNetworkIssues = it)
        }.launchIn(viewModelScope)
        subscribeTotalBalance()

        if (interactor.getAssetManagementIntroPassed().not()) {
            startManageAssetsIntroAnimation()
        }

        accountInteractor.lightMetaAccountsFlow().map { wallets ->
            val hasTonAccounts = wallets.any { it.tonPublicKey != null }
            val hasSubAccounts = wallets.any { it.substratePublicKey != null }
            val hasEthAccounts = wallets.any { it.ethereumPublicKey != null }
            hasTonAccounts to (hasSubAccounts || hasEthAccounts)
        }.distinctUntilChanged().onEach { (hasTon, hasSubOrEvm) ->
            state.value = state.value.copy(
                hasTonAccounts = hasTon,
                hasSubOrEvmAccounts = hasSubOrEvm
            )
        }.launchIn(viewModelScope)
    }

    @OptIn(FlowPreview::class)
    private fun startManageAssetsIntroAnimation() {
        awaitAssetsJob?.cancel()
        awaitAssetsJob = assetStates.filterIsInstance<AssetsLoadingState.Loaded>().filter { it.assets.isNotEmpty() }
            .map { it.assets.size }
            .distinctUntilChanged()
            .debounce(200L)
            .onEach {
                state.value = state.value.copy(scrollToBottomEvent = Event(Unit))
                interactor.saveAssetManagementIntroPassed()
                awaitAssetsJob?.cancel()
            }
            .catch {
                Log.d("BalanceListViewModel", it.message, it)
            }
            .launchIn(this)
        awaitAssetsJob?.start()
    }

    private fun subscribeTotalBalance() {
        capturedPortfolioHeaderFlow(
            balances = getTotalBalance.observe(),
            selectedChainIds = selectedChainId
        ).catch { failure ->
            if (failure is CancellationException) throw failure
            emit(CapturedPortfolioHeader(TotalBalance.Unavailable, null, null))
        }.onEach { header ->
            val presentation = presentTotalBalance(header.source, includeHidden = false)
            val balance = AssetBalanceViewState(
                transferableBalance = presentation.value,
                address = header.address.orEmpty(),
                changeViewState = presentation.change,
                balanceCaption = portfolioBalanceCaption(presentation, resourceManager)
            )
            state.update { it.copy(balance = balance) }
        }.launchIn(viewModelScope)
    }

    val toolbarState: MutableStateFlow<MainToolbarViewStateWithFilters> =
        MutableStateFlow(MainToolbarViewStateWithFilters(title = null, selectorViewState = null))

    init {
        if (updateSecurityNotice.isPending) {
            _showUpdateSecurityNotice.value = Event(Unit)
        }
        subscribeScreenState()
        observeToolbarStates()
        observeNetworkIssues()
        observeFiatSymbolChange()
        observeUniversalPasswordNotice()
        viewModelScope.launch {
            withContext(coroutineManager.io) {
            }
        }
//        sync()

        router.chainSelectorPayloadFlow.map { chainId ->
            val walletId = interactor.getSelectedMetaAccount().id
            interactor.saveChainId(walletId, chainId)

            selectedChainId.value = chainId
        }.launchIn(this)

        selectedChainId.onEach { chainId ->
            BalanceUpdateTrigger.invoke(chainId = chainId)
        }.launchIn(this)

    }

    /** It counts as shown only once closed; one that was not closed is shown at the next launch. */
    fun onUpdateSecurityNoticeClosed() {
        updateSecurityNotice.acknowledge()
        universalPasswordNoticeCheck.value += 1
    }

    // Once per wallet, when a password wallet still holds addresses its words alone open;
    // never on top of the update security notice.
    private fun observeUniversalPasswordNotice() {
        combine(currentMetaAccountFlow.map { it.id }.distinctUntilChanged(), universalPasswordNoticeCheck) { metaId, _ -> metaId }
            .onEach { metaId ->
                if (updateSecurityNotice.isPending || universalPasswordNotice.isDismissed(metaId)) return@onEach
                val rows = withContext(coroutineManager.default) { universalPasswordRowsOrEmpty { rows(metaId) } }
                if (rows.isNotEmpty()) _showUniversalPasswordNotice.value = Event(UniversalPasswordNoticeState(metaId, rows))
            }.launchIn(viewModelScope)
    }

    fun onUniversalPasswordSwitch(metaId: Long) {
        viewModelScope.launch {
            val rows = withContext(coroutineManager.default) { universalPasswordRowsOrEmpty { switch(metaId) } }
            _universalPasswordSwitchResult.value = Event(UniversalPasswordNoticeState(metaId, rows))
            BalanceUpdateTrigger.invoke()
        }
    }

    // The notice is optional: a wallet it cannot read simply shows none.
    private suspend fun universalPasswordRowsOrEmpty(
        read: suspend UniversalWalletPasswordNotice.() -> List<UniversalWalletPasswordNotice.Row>
    ): List<UniversalWalletPasswordNotice.Row> = try {
        universalPasswordNotice.read()
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: Exception) {
        emptyList()
    }

    /** Shown automatically once; the wallet's options keep it reachable. */
    fun onUniversalPasswordNoticeClosed(metaId: Long) = universalPasswordNotice.dismiss(metaId)

    override fun onRefresh() {
        syncEpochMillis.value = System.currentTimeMillis()
        sync()
        viewModelScope.launch {
            BalanceUpdateTrigger.invoke()
        }
        refreshUniversalPasswordNotice()
    }

    // Re-checks the addresses this wallet's slots left; funds that reached one show the notice again.
    private fun refreshUniversalPasswordNotice() {
        viewModelScope.launch {
            val metaId = currentMetaAccountFlow.first().id
            withContext(coroutineManager.default) { universalPasswordRowsOrEmpty { refresh(metaId); emptyList() } }
            universalPasswordNoticeCheck.value += 1
        }
    }

    /** Closing the one-list note makes the token list this wallet's own: the note is not shown again. */
    override fun onPortfolioLayoutNoticeDismiss() {
        currentPortfolio()?.walletId?.let { portfolioPreferences.setLens(it, PortfolioLens.ByToken) }
    }

    override fun onPortfolioSearch(query: String) {
        portfolioSearch.value = query
    }

    override fun onPortfolioMoreNetworks() = openSelectChain()

    /**
     * A chip is the header's network filter, saved per wallet: it replaces a Popular or Favorite group, and
     * picking the selected network again (or All networks) shows every network. The search is kept.
     */
    override fun onPortfolioNetworkSelect(chainId: String?) {
        val walletId = currentPortfolio()?.walletId ?: return
        val next = PortfolioDiscovery.toggleNetwork(selectedChainId.value, chainId)
        launch {
            interactor.saveChainSelectFilter(walletId, ChainSelectorViewStateWithFilters.Filter.All.name)
            interactor.saveChainId(walletId, next)
            if (interactor.getSelectedMetaAccount().id == walletId) selectedChainId.value = next
        }
    }
    override fun onPortfolioGroupToggle(id: String) { currentPortfolio()?.walletId?.let { portfolioPreferences.toggleGroup(it, id) } }
    override fun onPortfolioZeroToggle(id: String?) {
        val loaded = currentPortfolio() ?: return
        val walletId = loaded.walletId ?: return
        if (id == null) portfolioPreferences.setZeroSummaryExpanded(walletId, !loaded.portfolioUi.zeroSummaryExpanded)
        else portfolioPreferences.toggleZeroGroup(walletId, id)
    }
    override fun onPortfolioValueNoticeDismiss() = portfolioPreferences.acknowledgeValueNotice()
    private fun currentPortfolio() = (state.value.assetsState as? WalletAssetsState.Assets)?.assets as? AssetsLoadingState.Loaded

    override fun onPortfolioMemberAction(walletId: Long, chainId: String, assetId: String, action: ActionItemType) {
        launch {
            val loaded = currentPortfolio() ?: return@launch
            if (loaded.walletId != walletId || interactor.getSelectedMetaAccount().id != walletId) return@launch
            val member = loaded.availableAssets.firstOrNull { it.state.chainId == chainId && it.state.chainAssetId == assetId } ?: return@launch
            if (member.state.metadataTrust != "verified" || member.state.isTestnet) return@launch
            when (action) {
                ActionItemType.SEND -> sendClicked(AssetPayload(chainId, assetId), walletId)
                ActionItemType.RECEIVE -> receiveClicked(AssetPayload(chainId, assetId))
                ActionItemType.HIDE -> hideAsset(chainId, assetId, walletId)
                else -> Unit
            }
        }
    }

    override fun onPortfolioHideGroup(walletId: Long, groupId: String) {
        launch {
            val loaded = currentPortfolio() ?: return@launch
            if (loaded.walletId != walletId) return@launch
            val members = loaded.availableAssets.filter { !it.state.isHidden && !it.state.isTestnet &&
                it.state.metadataTrust == "verified" && loaded.tokenGroups?.groupOf(it.state.chainId, it.state.chainAssetId)?.id == groupId }
            interactor.updateAssetsHiddenState(members.map { jp.co.soramitsu.common.model.AssetBooleanState(it.state.chainId, it.state.chainAssetId, false) }, walletId)
            portfolioPreferences.markHiddenFundedAssetsReviewed(walletId, members.filter { it.total?.signum() == 1 }
                .mapTo(mutableSetOf()) { PortfolioPresentationPreferences.assetKey(it.state.chainId, it.state.chainAssetId) })
        }
    }

    override fun onManageAssetClick() {
        router.openManageAssets()
    }

    // Manage assets lists hidden assets that hold funds first, with their amounts.
    override fun onHiddenFundsReviewClick() {
        router.openManageAssets("Hidden")
    }

    override fun onHiddenFundsKeepHiddenClick() {
        val loaded = (state.value.assetsState as? WalletAssetsState.Assets)?.assets as? AssetsLoadingState.Loaded
        val hiddenFundedAssetKeys = loaded?.exclusions?.hiddenFundedAssetKeys.orEmpty()
        launch {
            val walletId = loaded?.walletId ?: return@launch
            if (interactor.getSelectedMetaAccount().id == walletId) portfolioPreferences.dismissHiddenFundedNotice(walletId, hiddenFundedAssetKeys)
        }
    }

    override fun onRetry() {
        val (chainId, issueType, _) = networkIssueStateFlow.value ?: return

        if (issueType != NetworkIssueType.Account) {
            viewModelScope.launch {
                networkIssueStateFlow.update { it?.copy(retryButtonLoading = true) }
                interactor.retryChainSync(chainId)
                networkIssueStateFlow.update { it?.copy(retryButtonLoading = false) }
            }
        }
    }

    fun onResume() {
        viewModelScope.launch {
            interactor.selectedMetaAccountFlow().collect {
                checkControllerDeprecations()
            }
            checkControllerDeprecations()
        }
    }

    private suspend fun checkControllerDeprecations() {
        // Advice over the home page: reading it must never close the app (229: Staking left the relay chains).
        val warnings = try {
            withContext(coroutineManager.default) { interactor.checkControllerDeprecations() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            emptyList()
        }
        warnings.firstOrNull()?.let { warning ->
            val model = warning.toModel(resourceManager)
            showError(
                title = model.title,
                message = model.message,
                positiveButtonText = model.buttonText,
                negativeButtonText = null,
                positiveClick = {
                    when (model.action) {
                        ControllerDeprecationWarningModel.Action.ChangeController -> {
                            router.openManageControllerAccount(model.chainId)
                        }

                        ControllerDeprecationWarningModel.Action.ImportStash -> {
                            router.openImportAccountScreenFromWallet(0)
                        }
                    }
                }
            )
        }
    }

    private fun sync() {
        viewModelScope.launch {
            withContext(coroutineManager.default) {
//                getAvailableFiatCurrencies.sync()
                interactor.syncAssetsRates().onFailure {
                    withContext(coroutineManager.main) {
                        selectedFiat.notifySyncFailed()
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalMaterialApi::class)
    override fun actionItemClicked(
        actionType: ActionItemType,
        chainId: ChainId,
        chainAssetId: String,
        swipeableState: SwipeableState<SwipeState>
    ) {
        val payload = AssetPayload(chainId, chainAssetId)
        launch {
            swipeableState.snapTo(SwipeState.INITIAL)
        }
        when (actionType) {
            ActionItemType.SEND -> {
                sendClicked(payload)
            }

            ActionItemType.RECEIVE -> {
                receiveClicked(payload)
            }

            ActionItemType.HIDE -> {
                launch { hideAsset(chainId, chainAssetId) }
            }

            ActionItemType.SHOW -> {
                launch { showAsset(chainId, chainAssetId) }
            }

            else -> {}
        }
    }

    private suspend fun hideAsset(chainId: ChainId, chainAssetId: String, expectedWalletId: Long? = null) {
        // Hiding a funded asset here is the user's own decision; the notice must not question it.
        val isFunded = currentAssetsFlow.value.any { (asset, _, _) ->
            asset.token.configuration.chainId == chainId &&
                asset.token.configuration.id == chainAssetId &&
                asset.total.orZero() > BigDecimal.ZERO
        }
        if (isFunded) {
            portfolioPreferences.markHiddenFundedAssetsReviewed(
                metaId = expectedWalletId ?: interactor.getSelectedMetaAccount().id,
                assetKeys = setOf(PortfolioPresentationPreferences.assetKey(chainId, chainAssetId))
            )
        }
        if (expectedWalletId == null) interactor.markAssetAsHidden(chainId, chainAssetId)
        else interactor.updateAssetsHiddenState(listOf(jp.co.soramitsu.common.model.AssetBooleanState(chainId, chainAssetId, false)), expectedWalletId)
    }

    private suspend fun showAsset(chainId: ChainId, chainAssetId: String) {
        interactor.markAssetAsShown(chainId, chainAssetId)
    }

    private fun sendClicked(assetPayload: AssetPayload, expectedWalletId: Long? = null) {
        launch {
            if (expectedWalletId != null && interactor.getSelectedMetaAccount().id != expectedWalletId) return@launch
            // The transfer service enforces the veto again, so a failed lookup may proceed.
            val chain = runCatching { interactor.getChain(assetPayload.chainId) }.getOrNull()
            if (chain != null && sendPausePolicy.isPaused(chain)) {
                showSendPausedSheet(
                    resourceManager = resourceManager,
                    error = sendPausePolicy.pausedError(chain),
                    onReceive = {
                        if (expectedWalletId == null) receiveClicked(assetPayload)
                        else onPortfolioMemberAction(expectedWalletId, assetPayload.chainId, assetPayload.chainAssetId, ActionItemType.RECEIVE)
                    }
                )
            } else {
                if (expectedWalletId != null && interactor.getSelectedMetaAccount().id != expectedWalletId) return@launch
                router.openSend(assetPayload)
            }
        }
    }

    private fun receiveClicked(assetPayload: AssetPayload) {
        router.openReceive(assetPayload)
    }

    override fun assetClicked(state: AssetListItemViewState) {
        launch {
            if (state.isSupported.not()) {
                _showUnsupportedChainAlert.value = Event(Unit)
                return@launch
            }
            // Portfolio rows are canonical, network-scoped assets. Never route through the
            // legacy ticker-group detail because it can combine unrelated same-symbol assets.
            val payload = AssetPayload(
                chainId = state.chainId,
                chainAssetId = state.chainAssetId
            )
            router.openAssetDetails(payload)
        }
    }

    private fun currentAddressModelFlow(): Flow<AddressModel> {
        return currentMetaAccountFlow.map {
            addressIconGenerator.createAddressModel(it.supportedEcosystemWithIconAddress(), CURRENT_ICON_SIZE, it.name)
        }
    }

    override fun onBalanceClicked() {
        viewModelScope.launch {
            val currencies = getAvailableFiatCurrencies()
            if (currencies.isEmpty()) return@launch
            val selected = selectedFiat.get()
            val selectedItem = currencies.first { it.id == selected }
            _showFiatChooser.value =
                FiatChooserEvent(DynamicListBottomSheet.Payload(currencies, selectedItem))
        }
    }

    override fun onWalletRecoveryClick() {
        router.openRecoveryCenter()
    }

    override fun onBackupClicked() {
        launch {
            val selectedMetaAccount = accountInteractor.selectedLightMetaAccount()
            router.openBackupWalletScreen(selectedMetaAccount.id)
        }
    }

    override fun onBackupCloseClick() {
        showError(
            title = resourceManager.getString(jp.co.soramitsu.feature_account_impl.R.string.backup_not_backed_up_title),
            message = resourceManager.getString(jp.co.soramitsu.feature_account_impl.R.string.backup_not_backed_up_message),
            positiveButtonText = resourceManager.getString(jp.co.soramitsu.feature_account_impl.R.string.backup_not_backed_up_confirm),
            negativeButtonText = resourceManager.getString(jp.co.soramitsu.feature_account_impl.R.string.common_cancel),
            buttonsOrientation = LinearLayout.HORIZONTAL,
            positiveClick = { considerWalletBackedUp() }
        )
    }

    override fun onJoinSubOrEvmClicked() {
        router.openCreateSubstrateOrEvmAccountScreen()
    }

    override fun onJoinSubOrEvmCloseClick() {
        state.update { prevState ->
            prevState.copy(hasSubOrEvmAccounts = true)
        }
    }

    override fun onJoinTonClicked() {
        router.openCreateTonAccountScreen()
    }

    override fun onJoinTonCloseClick() {
        state.update { prevState ->
            prevState.copy(hasTonAccounts = true)
        }
    }

    private fun considerWalletBackedUp() {
        launch {
            val meta = accountInteractor.selectedLightMetaAccount()
            accountInteractor.updateWalletBackedUp(meta.id)
        }
    }

    override fun onAddressClick() {
        state.value.balance.address.takeIf { it.isNotEmpty() }?.let(::copyToClipboard)
    }

    private var heroPickJob: Job? = null

    /** Wallet-level actions of the sun-lit hero: the same routes the asset rows use. */
    override fun onHeroAction(action: ActionItemType) {
        when (action) {
            // Send without an asset opens Send with its own asset choice (as a scanned address does).
            ActionItemType.SEND -> router.openSend(null)
            ActionItemType.RECEIVE -> {
                // TON shares one asset ID across networks. Preserve an explicit network choice
                // even when the wallet normally hides testnets in the all-network picker.
                val tonChain = selectedChainId.value?.takeIf { it == tonMainnetChainId || it == tonTestnetChainId }
                pickAssetThen(
                    filterChainId = tonChain,
                    openPicker = { router.openSelectAssetForReceive(tonChain) }
                ) { payload -> receiveClicked(payload) }
            }
            ActionItemType.BUY -> pickAssetThen(openPicker = router::openSelectAssetForBuy) { payload -> buyOrDetails(payload) }
            ActionItemType.SWAP -> router.openSwapTokensScreen(chainId = null, assetIdFrom = null, assetIdTo = null)
            else -> Unit
        }
    }

    private fun pickAssetThen(
        filterChainId: ChainId? = null,
        openPicker: () -> Unit,
        action: suspend (AssetPayload) -> Unit
    ) {
        heroPickJob?.cancel()
        // Results are read from this screen's entry, so observe them before the picker opens.
        val chainResult = router.observeResult<String>(WalletRouterApi.KEY_CHAIN_ID)
        val assetResult = router.observeResult<String>(WalletRouterApi.KEY_ASSET_ID)
        openPicker()
        heroPickJob = launch {
            val (chainId, assetId) = combine(chainResult, assetResult) { chain, asset -> chain to asset }.first()
            if (filterChainId == null || chainId == filterChainId) {
                action(AssetPayload(chainId, assetId))
            }
        }
    }

    private suspend fun buyOrDetails(payload: AssetPayload) {
        val address = interactor.selectedAccountFlow(payload.chainId).firstOrNull()?.address
        if (address != null && buyMixin.isBuyEnabled(payload.chainId, payload.chainAssetId)) {
            buyMixin.buyClicked(payload.chainId, payload.chainAssetId, address)
        } else {
            // No provider sells this asset: its details list what can be done with it instead.
            router.openAssetDetails(payload)
        }
    }


    fun onFiatSelected(item: FiatCurrency) {
        viewModelScope.launch {
            selectedFiat.set(item.id)
        }
    }

    fun updateAppClicked() {
        _openPlayMarket.value = Event(Unit)
    }

    override fun assetTypeChanged(type: AssetType) {
        assetTypeSelectorState.value = assetTypeSelectorState.value.copy(currentSelection = type)
    }

    fun qrCodeScanned(content: String) {
        viewModelScope.launch {
            when {
                IrohaConnectLinks.isConnectLink(content) -> router.openIrohaConnect(content)

                content.startsWith(QR_PREFIX_WALLET_CONNECT) -> {
                    sendWalletConnectPair(pairingUri = content)
                }

                TonConnectLink.isCandidate(content) -> {
                    readTonQrContent(qrContent = content)
                }

                else -> {
                    val bitcoin = BitcoinPaymentRequest.parse(content)
                    if (bitcoin != null || BitcoinPaymentRequest.isLink(content)) {
                        val chain = bitcoin?.let { request ->
                            interactor.getChains().first().singleOrNull { it.universalWalletBitcoinIndexerNetwork() == request.network }
                        }
                        val asset = chain?.assets?.singleOrNull { it.isNative == true && it.precision == 8 }
                        if (bitcoin == null || chain == null || asset == null) {
                            showError(resourceManager.getString(R.string.error_invalid_address))
                        } else if (interactor.getSelectedMetaAccount().address(chain) == null) {
                            showError(resourceManager.getString(R.string.send_unsupported_account))
                        } else if (sendPausePolicy.isPaused(chain)) {
                            sendClicked(AssetPayload(chain.id, asset.id))
                        } else {
                            router.openSend(AssetPayload(chain.id, asset.id), initialSendToAddress = bitcoin.address, amount = bitcoin.amount)
                        }
                        return@launch
                    }
                    if (TonPaymentRequest.isLink(content)) {
                        openTonPayment(content)
                        return@launch
                    }
                    val soraFormat =
                        interactor.tryReadSoraFormat(content)
                    if (soraFormat != null) {
                        val amount =
                            soraFormat.amount?.let { runCatching { BigDecimal(it) }.getOrNull() }
                        openSendSoraTokenTo(soraFormat.tokenId, soraFormat.address, amount)
                        return@launch
                    }
                    // todo check if it's OK to use the amount from QR code for evm chains/assets
                    val amount = null //interactor.tryReadAmountFromQrContent(content)

                    val tonKeeperFormat = interactor.extractTonAddress(content)
                    if(tonKeeperFormat != null) {
                        router.openSend(
                            assetPayload = null,
                            initialSendToAddress = tonKeeperFormat,
                            amount = amount
                        )
                        return@launch
                    }

                    val ethFormat = interactor.extractEthAddress(content)
                    if (ethFormat != null) {
                        router.openSend(
                            assetPayload = null,
                            initialSendToAddress = ethFormat,
                            amount = amount
                        )
                        return@launch
                    }

                    router.openSend(
                        assetPayload = null,
                        initialSendToAddress = content,
                        amount = amount
                    )
                }
            }
        }
    }

    /**
     * The send screen gets the whole link: its memo must reach the payment together with the address. A link with an
     * amount but no jetton asks for Toncoin. One with neither leaves the choice of asset open, as exchanges use such links
     * for jetton deposits too.
     */
    private suspend fun openTonPayment(link: String) {
        val request = TonPaymentRequest.parse(link)
        val assets = interactor.getChains().first().firstOrNull { it.ecosystem == Ecosystem.Ton && !it.isTestNet }?.assets.orEmpty()
        val asset = when {
            request?.jetton != null -> assets.firstOrNull { it.id == request.jetton }
            request?.units != null -> assets.firstOrNull { it.isUtility }
            else -> null
        }
        if (request == null || asset == null && (request.jetton != null || request.units != null)) {
            showError(resourceManager.getString(R.string.send_ton_link_unsupported))
            return
        }
        router.openSend(
            assetPayload = asset?.let { AssetPayload(it.chainId, it.id) },
            initialSendToAddress = link,
            amount = request.units?.let { units -> asset?.amountFromPlanks(units) }
        )
    }

    private suspend fun readTonQrContent(qrContent: String) {
        val link = runCatching { TonConnectLink.parse(qrContent) }.getOrElse {
            showError(resourceManager.getString(R.string.ton_connect_invalid_link))
            return
        }
        try {
            tonConnectInteractor.connectFromLink(link, router::openTonConnectionAndWaitForResult)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            showError(failure)
        }
    }

    private fun sendWalletConnectPair(pairingUri: String) {
        walletConnectInteractor.pair(
            pairingUri = pairingUri,
            onError = { error ->
                viewModelScope.launch(coroutineManager.main.immediate) {
                    when (error) {
                        is WalletConnectUriException -> showError(
                            title = resourceManager.getString(R.string.connection_invalid_url_error_title),
                            message = resourceManager.getString(R.string.connection_invalid_url_error_message),
                            positiveButtonText = resourceManager.getString(R.string.common_close)
                        )
                        is WalletConnectPairingExpiredException -> showError(resourceManager.getString(R.string.walletconnect_link_expired))
                        else -> showError(error.message ?: "WalletConnect pairing error")
                    }
                }
            }
        )
    }

    private suspend fun openSendSoraTokenTo(
        qrTokenId: String,
        soraAddress: String,
        amount: BigDecimal?
    ) {
        val soraChainId = if (BuildConfig.DEBUG) soraTestChainId else soraMainChainId
        val soraChain = interactor.getChains().first().firstOrNull {
            it.id == soraChainId
        }
        val soraAsset = soraChain?.assets?.firstOrNull {
            it.currencyId == qrTokenId
        }
        val payloadFromQr = soraAsset?.let {
            AssetPayload(it.chainId, it.id)
        }

        router.openLockedAmountSend(
            assetPayload = payloadFromQr,
            initialSendToAddress = soraAddress,
            currencyId = qrTokenId,
            amount = amount
        )
    }

    fun openWalletSelector() {
        router.openSelectWallet()
    }

    fun openSearchAssets() {
        router.openSearchAssets()
    }

    fun openSelectChain() {
        router.openSelectChain(selectedChainId.value, isFilteringEnabled = true)
    }

    private fun copyToClipboard(text: String) {
        clipboardManager.addToClipboard(text)

        val message = resourceManager.getString(R.string.common_copied)
        showMessage(message)
    }

    fun onServiceButtonClick() {
        router.openServiceScreen()
    }
}

/** Used where no buy provider registry is injected (tests); the hero then opens asset details. */
private object NoBuyProviders : BuyMixin.Presentation {
    override val showProviderChooserEvent = androidx.lifecycle.MutableLiveData<jp.co.soramitsu.common.utils.Event<BuyMixin.ProviderChooserPayload>>()
    override val integrateWithBuyProviderEvent = androidx.lifecycle.MutableLiveData<jp.co.soramitsu.common.utils.Event<BuyMixin.IntegrationPayload>>()
    override fun providerChosen(provider: jp.co.soramitsu.wallet.impl.domain.model.BuyTokenRegistry.Provider<*>, chainAsset: jp.co.soramitsu.core.models.Asset, accountAddress: String) = Unit
    override suspend fun buyClicked(chainId: jp.co.soramitsu.runtime.multiNetwork.chain.model.ChainId, chainAssetId: String, accountAddress: String) = Unit
    override suspend fun isBuyEnabled(chainId: jp.co.soramitsu.runtime.multiNetwork.chain.model.ChainId, chainAssetId: String) = false
}

private const val NANOS_PER_MILLI = 1_000_000L
