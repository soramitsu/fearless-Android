package jp.co.soramitsu.wallet.impl.presentation.cross_chain.setup

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import javax.inject.Inject
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.common.address.AddressIconGenerator
import jp.co.soramitsu.common.address.AddressModel
import jp.co.soramitsu.common.address.createAddressIcon
import jp.co.soramitsu.common.address.createAddressModel
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.base.errors.ValidationException
import jp.co.soramitsu.common.base.errors.ValidationWarning
import jp.co.soramitsu.common.compose.component.AddressInputState
import jp.co.soramitsu.common.compose.component.AmountInputViewState
import jp.co.soramitsu.common.compose.component.ButtonViewState
import jp.co.soramitsu.common.compose.component.FeeInfoViewState
import jp.co.soramitsu.common.compose.component.SelectorState
import jp.co.soramitsu.common.compose.component.ToolbarViewState
import jp.co.soramitsu.common.compose.component.WarningInfoState
import jp.co.soramitsu.common.data.network.runtime.binding.cast
import jp.co.soramitsu.common.resources.ClipboardManager
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.utils.Event
import jp.co.soramitsu.common.utils.applyFiatRate
import jp.co.soramitsu.common.utils.combine
import jp.co.soramitsu.common.utils.formatCrypto
import jp.co.soramitsu.common.utils.formatCryptoDetail
import jp.co.soramitsu.common.utils.formatFiat
import jp.co.soramitsu.common.utils.isNotZero
import jp.co.soramitsu.common.utils.orZero
import jp.co.soramitsu.common.utils.requireValue
import jp.co.soramitsu.core.models.ChainId
import jp.co.soramitsu.core.utils.utilityAsset
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.wallet.api.domain.ExistentialDepositUseCase
import jp.co.soramitsu.wallet.api.domain.TransferValidationResult
import jp.co.soramitsu.wallet.api.domain.ValidateTransferUseCase
import jp.co.soramitsu.wallet.api.domain.fromValidationResult
import jp.co.soramitsu.wallet.api.domain.model.XcmChainType
import jp.co.soramitsu.wallet.impl.domain.CurrentAccountAddressUseCase
import jp.co.soramitsu.wallet.impl.domain.ReviewedPolkaswapBridgeInteractor
import jp.co.soramitsu.wallet.impl.domain.XcmInteractor
import jp.co.soramitsu.wallet.impl.domain.interfaces.QuickInputsUseCase
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletConstants
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletInteractor
import jp.co.soramitsu.wallet.impl.domain.model.Asset
import jp.co.soramitsu.wallet.impl.domain.model.PhishingType
import jp.co.soramitsu.wallet.impl.domain.model.WalletAccount
import jp.co.soramitsu.wallet.impl.domain.model.amountFromPlanks
import jp.co.soramitsu.wallet.impl.domain.model.planksFromAmount
import jp.co.soramitsu.wallet.impl.presentation.AssetPayload
import jp.co.soramitsu.wallet.impl.presentation.WalletRouter
import jp.co.soramitsu.wallet.impl.presentation.balance.walletselector.light.WalletSelectionMode
import jp.co.soramitsu.wallet.impl.presentation.cross_chain.CrossChainTransferDraft
import jp.co.soramitsu.xcm.ReviewedBridgeQuote
import jp.co.soramitsu.xcm.domain.CrossChainFeeQuote
import jp.co.soramitsu.xcm.domain.CrossChainProviderContext
import jp.co.soramitsu.xcm.domain.CrossChainRouteCapability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val SLIPPAGE_TOLERANCE = 1.35
private const val CURRENT_ICON_SIZE = 16
private const val CROSS_CHAIN_ED_SAFE_TRANSFER_MULTIPLIER = 1.1
private const val QUICK_AMOUNT_DECIMALS = 5

@HiltViewModel
class CrossChainSetupViewModel @Inject constructor(
    val savedStateHandle: SavedStateHandle,
    private val accountInteractor: AccountInteractor,
    private val resourceManager: ResourceManager,
    private val walletInteractor: WalletInteractor,
    private val walletConstants: WalletConstants,
    private val router: WalletRouter,
    private val clipboardManager: ClipboardManager,
    private val addressIconGenerator: AddressIconGenerator,
    private val currentAccountAddress: CurrentAccountAddressUseCase,
    private val validateTransferUseCase: ValidateTransferUseCase,
    private val chainAssetsManager: ChainAssetsManager,
    private val xcmInteractor: XcmInteractor,
    private val reviewedBridgeInteractor: ReviewedPolkaswapBridgeInteractor,
    private val existentialDepositUseCase: ExistentialDepositUseCase,
    private val quickInputsUseCase: QuickInputsUseCase
) : BaseViewModel(), CrossChainSetupScreenInterface {

    private val _openScannerEvent = MutableSharedFlow<Unit>()
    val openScannerEvent = _openScannerEvent.asSharedFlow()

    private val _openValidationWarningEvent =
        MutableLiveData<Event<Pair<TransferValidationResult, ValidationWarning>>>()
    val openValidationWarningEvent: LiveData<Event<Pair<TransferValidationResult, ValidationWarning>>> = _openValidationWarningEvent

    private val payload: AssetPayload? = savedStateHandle[CrossChainSetupFragment.KEY_PAYLOAD]
    private val selectedWalletIdFlow = MutableStateFlow<Long?>(null)

    private val initialAmount = BigDecimal.ZERO
    private val confirmedValidations = mutableListOf<TransferValidationResult>()

    private val assetIdFlow: StateFlow<String?> = chainAssetsManager.assetIdFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialValue = null)
    private val assetFlow: StateFlow<Asset?> = chainAssetsManager.assetFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialValue = null)
    private val originChainIdFlow: StateFlow<ChainId?> = chainAssetsManager.originChainIdFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialValue = null)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val walletIconFlow = originChainIdFlow.flatMapConcat { chainId ->
        if (chainId == null) return@flatMapConcat flowOf(null)

        walletInteractor.selectedAccountFlow(chainId)
            .map { generateAddressModel(it, CURRENT_ICON_SIZE) }
    }
        .map { it?.image }
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialValue = null)

    private val quickInputsStateFlow = MutableStateFlow<Map<Double, BigDecimal>?>(null)
    private val assetId: String? get() = assetIdFlow.value
    private val originChainId: String? get() = originChainIdFlow.value
    private val destinationChainId: String? get() = chainAssetsManager.destinationChainIdFlow.value

    private val defaultAddressInputState = AddressInputState(
        title = resourceManager.getString(R.string.send_fund),
        "",
        R.drawable.ic_address_placeholder
    )

    private val defaultAmountInputState = AmountInputViewState(
        tokenName = "...",
        tokenImage = "",
        totalBalance = resourceManager.getString(R.string.common_transferable_format, "..."),
        fiatAmount = "",
        tokenAmount = initialAmount,
        allowAssetChoose = false
    )

    private val defaultButtonState = ButtonViewState(
        resourceManager.getString(R.string.common_continue),
        false
    )

    private val toolbarViewState = ToolbarViewState(
        resourceManager.getString(R.string.send_fund),
        R.drawable.ic_arrow_left_24
    )

    private val defaultState = CrossChainSetupViewState(
        toolbarViewState,
        defaultAddressInputState,
        defaultAmountInputState,
        SelectorState.default,
        SelectorState.default,
        FeeInfoViewState.default,
        destinationFeeInfoState = null,
        warningInfoState = null,
        defaultButtonState,
        walletIcon = null,
        isSoftKeyboardOpen = false,
        routeCapabilityMessage = resourceManager.getString(R.string.cross_chain_route_checking),
        routeCapability = null,
        routeInventory = emptyList()
    )
    private val routeCapabilityMessageFlow = MutableStateFlow(
        resourceManager.getString(R.string.cross_chain_route_checking)
    )
    private val routeActionsEnabledFlow = MutableStateFlow(false)
    private val routeCapabilityFlow = MutableStateFlow<CrossChainRouteCapability?>(null)
    private val routeInventoryFlow = MutableStateFlow<List<CrossChainRouteInventoryItem>>(emptyList())
    private val reviewedBridgeQuoteFlow = MutableStateFlow<ReviewedBridgeQuote?>(null)

    private val amountInputFocusFlow = MutableStateFlow(false)
    private val addressInputFlow = MutableStateFlow("")

    private val enteredAmountBigDecimalFlow = MutableStateFlow(initialAmount)
    private val visibleAmountFlow = MutableStateFlow(initialAmount)

    private val amountInputViewState: Flow<AmountInputViewState> = combine(
        visibleAmountFlow,
        assetFlow,
        amountInputFocusFlow
    ) { amount, asset, isAmountInputFocused ->
        if (asset == null) {
            defaultAmountInputState
        } else {
            val available = asset.transferable
            val depositResult = existentialDepositUseCase(asset.token.configuration)
            (depositResult.exceptionOrNull() as? kotlinx.coroutines.CancellationException)?.let { throw it }
            val existentialDepositWithExtra = depositResult.getOrNull()?.let {
                asset.token.configuration.amountFromPlanks(it) * CROSS_CHAIN_ED_SAFE_TRANSFER_MULTIPLIER.toBigDecimal()
            }
            val transferable = if (available != null && existentialDepositWithExtra != null) {
                maxOf(BigDecimal.ZERO, available - existentialDepositWithExtra)
            } else null
            val tokenBalance = transferable?.formatCrypto(asset.token.configuration.symbol)
                ?: resourceManager.getString(R.string.portfolio_balance_unavailable)

            val fiatAmount = amount.applyFiatRate(asset.token.fiatRate)?.formatFiat(asset.token.fiatSymbol)

            AmountInputViewState(
                tokenName = asset.token.configuration.symbol,
                tokenImage = asset.token.configuration.iconUrl,
                totalBalance = resourceManager.getString(
                    R.string.common_transferable_format,
                    tokenBalance
                ),
                fiatAmount = fiatAmount,
                tokenAmount = amount,
                isActive = true,
                isFocused = isAmountInputFocused,
                allowAssetChoose = true,
                precision = asset.token.configuration.precision
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, defaultAmountInputState)

    private val hasDestinationFeeAmountFlow = MutableStateFlow(false)
    private val destinationFeeAmountFlow: StateFlow<BigDecimal?> = combine(
        chainAssetsManager.originChainIdFlow,
        chainAssetsManager.destinationChainIdFlow,
        assetFlow,
        routeCapabilityFlow
    ) { _originChainId, _destinationChainId, _asset, capability ->
        hasDestinationFeeAmountFlow.value = false
        val originChainId = _originChainId ?: return@combine null
        val destinationChainId = _destinationChainId ?: return@combine null
        val tokenConfiguration = _asset?.token?.configuration ?: return@combine null
        if (capability?.providerContext != null) {
            return@combine capability.destinationFee?.amount?.toBigDecimal()
                ?: BigDecimal.ZERO
        }
        val fee = xcmInteractor.getDestinationFee(
            originChainId = originChainId,
            destinationChainId = destinationChainId,
            tokenConfiguration = tokenConfiguration
        )
        fee
    }
        .catch {
            emit(null)
        }
        .onEach { fee -> hasDestinationFeeAmountFlow.value = fee != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val hasOriginFeeAmountFlow = MutableStateFlow(false)
    private val originFeeAmountFlow = combine(
        chainAssetsManager.originChainIdFlow,
        chainAssetsManager.destinationChainIdFlow,
        destinationFeeAmountFlow,
        enteredAmountBigDecimalFlow,
        assetFlow.mapNotNull { it },
        routeCapabilityFlow,
        addressInputFlow
    ) { nullableOriginChainId, nullableDestinationChainId, nullableDestinationFeeAmount, amount, asset,
        capability, recipientAddress ->
        hasOriginFeeAmountFlow.value = false
        val originChainId = nullableOriginChainId ?: return@combine null
        val destinationChainId = nullableDestinationChainId ?: return@combine null
        val destinationAmount = nullableDestinationFeeAmount ?: BigDecimal.ZERO

        val providerContext = capability?.providerContext
        if (providerContext != null) {
            reviewedBridgeQuoteFlow.value = null
            if (amount.signum() <= 0 || recipientAddress.isBlank()) return@combine null
            val quote = runCatching {
                reviewedBridgeInteractor.quote(
                    providerId = providerContext.providerId,
                    routeId = providerContext.routeId,
                    originChainId = originChainId,
                    destinationChainId = destinationChainId,
                    asset = asset.token.configuration,
                    recipientAddress = recipientAddress,
                    amount = amount
                )
            }.getOrNull() ?: return@combine null
            if (quote.runtimeFingerprint != providerContext.runtimeFingerprint) return@combine null
            reviewedBridgeQuoteFlow.value = quote
            val utilityPrecision = requireNotNull(walletInteractor.getChain(originChainId).utilityAsset).precision
            return@combine BigDecimal(quote.originFeeInPlanks, utilityPrecision)
        }
        reviewedBridgeQuoteFlow.value = null

        xcmInteractor.getOriginFee(
            originNetworkId = originChainId,
            destinationNetworkId = destinationChainId,
            asset = asset.token.configuration,
            amount = amount + destinationAmount
        )
    }
        .catch {
            emit(null)
        }
        .onEach { fee -> hasOriginFeeAmountFlow.value = fee != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val utilityAssetFlow = assetFlow.filterNotNull()
        .flatMapLatest { asset ->
            val chain = walletInteractor.getChain(asset.token.configuration.chainId)
            val utilityAsset = chain.utilityAsset
            if (utilityAsset == null) {
                flowOf(null)
            } else {
                walletInteractor.assetFlow(chain.id, utilityAsset.id).mapNotNull {
                    it
                }
            }
        }

    private val originFeeInPlanksFlow = combine(originFeeAmountFlow, utilityAssetFlow) { fee, asset ->
        fee ?: return@combine null
        asset ?: return@combine null
        asset.token.planksFromAmount(fee)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val originFeeInfoViewStateFlow: Flow<FeeInfoViewState> = combine(
        hasOriginFeeAmountFlow,
        originFeeAmountFlow,
        utilityAssetFlow
    ) { hasOriginFeeAmount, feeAmount, utilityAsset ->
        val feeFormatted = feeAmount?.formatCryptoDetail(utilityAsset?.token?.configuration?.symbol)
            ?.takeIf { hasOriginFeeAmount }
        val feeFiat = feeAmount?.applyFiatRate(utilityAsset?.token?.fiatRate)
            ?.formatFiat(utilityAsset?.token?.fiatSymbol)
            ?.takeIf { hasOriginFeeAmount }

        FeeInfoViewState(
            caption = resourceManager.getString(R.string.common_origin_network_fee),
            feeAmount = feeFormatted,
            feeAmountFiat = feeFiat
        )
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, FeeInfoViewState.default)

    private val disclosedRouteCapabilityFlow = combine(
        routeCapabilityFlow,
        originFeeAmountFlow,
        destinationFeeAmountFlow,
        utilityAssetFlow,
        assetFlow
    ) { capability, originFee, destinationFee, utilityAsset, routeAsset ->
        capability?.copy(
            originFee = originFee?.let { amount ->
                utilityAsset?.token?.configuration?.symbol?.let { symbol ->
                    CrossChainFeeQuote(
                        amount = amount.stripTrailingZeros().toPlainString(),
                        assetSymbol = symbol,
                        live = true
                    )
                }
            },
            destinationFee = destinationFee?.let { amount ->
                routeAsset?.token?.configuration?.symbol?.let { symbol ->
                    CrossChainFeeQuote(
                        amount = amount.stripTrailingZeros().toPlainString(),
                        assetSymbol = symbol,
                        live = true
                    )
                }
            }
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // A fee-included route reports a zero destination fee although the destination deducts its fee from the amount.
    private val destinationFeeIncludedFlow: StateFlow<Boolean> = combine(
        chainAssetsManager.originChainIdFlow,
        chainAssetsManager.destinationChainIdFlow,
        assetFlow,
        routeCapabilityFlow
    ) { originChainId, destinationChainId, asset, capability ->
        if (originChainId == null || destinationChainId == null || asset == null || capability?.providerContext != null) {
            return@combine false
        }
        xcmInteractor.isDestinationFeeIncluded(originChainId, destinationChainId, asset.token.configuration)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val destinationFeeInfoViewStateFlow: Flow<FeeInfoViewState?> = combine(
        hasDestinationFeeAmountFlow,
        destinationFeeAmountFlow,
        assetFlow,
        destinationFeeIncludedFlow
    ) { hasDestinationFeeAmount, feeAmount, asset, feeIncluded ->
        if (asset == null) return@combine null

        val feeFormatted = if (feeIncluded) {
            resourceManager.getString(R.string.cross_chain_destination_fee_included)
        } else {
            feeAmount?.formatCryptoDetail(asset.token.configuration.symbol)
        }?.takeIf { hasDestinationFeeAmount }
        val feeFiat = feeAmount?.takeIf { !feeIncluded }
            ?.applyFiatRate(asset.token.fiatRate)
            ?.formatFiat(asset.token.fiatSymbol)
            ?.takeIf { hasDestinationFeeAmount }

        FeeInfoViewState(
            caption = resourceManager.getString(R.string.common_destination_network_fee),
            feeAmount = feeFormatted,
            feeAmountFiat = feeFiat
        )
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, FeeInfoViewState.default)

    private val isWarningExpanded = MutableStateFlow(false)
    private val phishingModelFlow = addressInputFlow.map {
        walletInteractor.getPhishingInfo(it)
    }
    private val warningInfoStateFlow = combine(
        phishingModelFlow,
        isWarningExpanded
    ) { phishing, isExpanded ->
        phishing?.let {
            WarningInfoState(
                message = getPhishingMessage(phishing.type),
                extras = listOf(
                    phishing.name?.let { resourceManager.getString(R.string.username_setup_choose_title) to it },
                    phishing.type.let { resourceManager.getString(R.string.reason) to it.capitalizedName },
                    phishing.subtype?.let { resourceManager.getString(R.string.scam_additional_stub) to it }
                ).mapNotNull { it },
                isExpanded = isExpanded,
                color = phishing.color
            )
        }
    }

    private val buttonStateFlow = combine(
        visibleAmountFlow,
        assetFlow,
        chainAssetsManager.originChainIdFlow,
        chainAssetsManager.destinationChainIdFlow,
        hasOriginFeeAmountFlow,
        hasDestinationFeeAmountFlow,
        addressInputFlow,
        routeActionsEnabledFlow
    ) { amount, asset, originChainId, destinationChainId, hasOriginFeeAmount, hasDestinationFeeAmount, addressInput,
        routeActionsEnabled ->
        val amountInPlanks = asset?.token?.planksFromAmount(amount).orZero()
        val isAllChainsSelected = originChainId != null && destinationChainId != null
        val isAllFeesCalculated = hasOriginFeeAmount && hasDestinationFeeAmount
        val isAddressExists = addressInput.isNotBlank()
        ButtonViewState(
            text = resourceManager.getString(R.string.common_continue),
            enabled = routeActionsEnabled && amountInPlanks.isNotZero() && isAllChainsSelected &&
                isAllFeesCalculated && isAddressExists
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, defaultButtonState)

    private val contentState = combine(
        chainAssetsManager.originSelectedChain,
        chainAssetsManager.destinationSelectedChainFlow,
        addressInputFlow,
        chainAssetsManager.originChainSelectorStateFlow,
        chainAssetsManager.destinationChainSelectorStateFlow,
        amountInputViewState,
        originFeeInfoViewStateFlow,
        destinationFeeInfoViewStateFlow,
        warningInfoStateFlow,
        buttonStateFlow,
        walletIconFlow,
        isSoftKeyboardOpenFlow
    ) { originSelectedChain, destinationSelectedChain, address, originChainSelectorState,
        destinationChainSelectorState, amountInputState,
        originFeeInfoState, destinationFeeInfoState,
        warningInfoState, buttonState, walletIcon,
        isSoftKeyboardOpen ->
        val isAddressValid = if (destinationSelectedChain == null) {
            false
        } else {
            walletInteractor.validateSendAddress(destinationSelectedChain.id, address)
        }

        confirmedValidations.clear()

        CrossChainSetupViewState(
            toolbarState = toolbarViewState,
            addressInputState = AddressInputState(
                title = resourceManager.getString(R.string.send_to),
                input = address,
                image = if (isAddressValid) {
                    addressIconGenerator.createAddressIcon(
                        originSelectedChain?.isEthereumBased == true,
                        address,
                        AddressIconGenerator.SIZE_BIG
                    )
                } else {
                    R.drawable.ic_address_placeholder
                },
                editable = false
            ),
            originChainSelectorState = originChainSelectorState,
            destinationChainSelectorState = destinationChainSelectorState,
            amountInputState = amountInputState,
            originFeeInfoState = originFeeInfoState,
            destinationFeeInfoState = destinationFeeInfoState,
            warningInfoState = warningInfoState,
            buttonState = buttonState,
            walletIcon = walletIcon,
            isSoftKeyboardOpen = isSoftKeyboardOpen,
            routeCapabilityMessage = routeCapabilityMessageFlow.value,
            routeCapability = disclosedRouteCapabilityFlow.value,
            routeInventory = routeInventoryFlow.value
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, defaultState)

    val state = combine(
        contentState,
        routeCapabilityMessageFlow,
        disclosedRouteCapabilityFlow,
        routeInventoryFlow
    ) { content, capabilityMessage, capability, routeInventory ->
        content.copy(
            routeCapabilityMessage = capabilityMessage,
            routeCapability = capability,
            routeInventory = routeInventory
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, defaultState)

    init {
        combine(
            chainAssetsManager.originChainIdFlow,
            chainAssetsManager.destinationChainIdFlow,
            assetFlow
        ) { _, _, _ -> chainAssetsManager.routeCapability() }
            .onEach { capability ->
                routeCapabilityFlow.value = capability
                routeActionsEnabledFlow.value = capability.canExecute
                routeCapabilityMessageFlow.value = capability.userFacingReason
                    ?: "Protocol: ${capability.protocol.displayName}"
                refreshRouteInventory()
            }
            .catch {
                routeCapabilityFlow.value = null
                routeActionsEnabledFlow.value = false
                routeCapabilityMessageFlow.value = resourceManager.getString(R.string.cross_chain_no_supported_route)
            }
            .launchIn(viewModelScope)
        refreshRouteInventory()
        setInitialChainsAndAssetIds()
        observeDestinationChainFlow()

        combine(
            chainAssetsManager.originChainIdFlow.filterNotNull(),
            chainAssetsManager.destinationChainIdFlow.filterNotNull()
        ) { originChainId, destinationChainId ->
            originChainId to destinationChainId
        }
            .onEach { (originChainId, destinationChainId) ->
                xcmInteractor.prepareDataForChains(originChainId, destinationChainId)
            }
            .launchIn(viewModelScope)

        combine(
            chainAssetsManager.originChainIdFlow,
            chainAssetsManager.destinationChainIdFlow,
            assetIdFlow
        ) { originChainId, destinationChainId, assetId ->
            if (originChainId == null || destinationChainId == null || assetId == null) {
                return@combine
            }
            val quickInputs = quickInputsUseCase.calculateXcmTransfersQuickInputs(
                originChainId,
                destinationChainId,
                assetId
            )
            quickInputsStateFlow.update { quickInputs }

        }.launchIn(this)
    }

    private fun refreshRouteInventory() {
        viewModelScope.launch {
            runCatching { chainAssetsManager.routeInventory() }
                .onSuccess { inventory -> routeInventoryFlow.value = inventory }
        }
    }

    private fun setInitialChainsAndAssetIds() {
        if (payload == null) return
        viewModelScope.launch {
            chainAssetsManager.setInitialIds(
                chainId = payload.chainId,
                assetId = payload.chainAssetId
            )
        }
    }

    private fun observeDestinationChainFlow() {
        chainAssetsManager.destinationSelectedChainFlow
            .onEach {
                val selectedWalletId = selectedWalletIdFlow.value
                if (selectedWalletId != null) {
                    setAddressByMetaAccountId(selectedWalletId)
                } else {
                    addressInputFlow.value = ""
                }
            }
            .launchIn(viewModelScope)
    }

    private fun getPhishingMessage(type: PhishingType): String {
        return when (type) {
            PhishingType.SCAM -> resourceManager.getString(R.string.scam_warning_message, "DOT")
            PhishingType.EXCHANGE -> resourceManager.getString(R.string.exchange_warning_message)
            PhishingType.DONATION -> resourceManager.getString(R.string.donation_warning_message_format, "DOT")
            PhishingType.SANCTIONS -> resourceManager.getString(R.string.sanction_warning_message)
            else -> resourceManager.getString(R.string.scam_warning_message, "DOT")
        }
    }

    private suspend fun generateAddressModel(account: WalletAccount, sizeInDp: Int): AddressModel {
        return addressIconGenerator.createAddressModel(account.address, sizeInDp, account.name)
    }

    override fun onAmountInput(input: BigDecimal?) {
        visibleAmountFlow.value = input.orZero()
        enteredAmountBigDecimalFlow.value = input.orZero()
    }

    override fun onAddressInput(input: String) {
        selectedWalletIdFlow.value = null
        addressInputFlow.value = input
    }

    override fun onAddressInputClear() {
        selectedWalletIdFlow.value = null
        addressInputFlow.value = ""
    }

    override fun onNextClick() {
        viewModelScope.launch {
            val routeCapability = chainAssetsManager.routeCapability()
            if (!routeCapability.canExecute) {
                routeActionsEnabledFlow.value = false
                routeCapabilityMessageFlow.value = routeCapability.userFacingReason
                    ?: resourceManager.getString(R.string.cross_chain_no_supported_route)
                return@launch
            }

            val asset = assetFlow.value ?: return@launch
            // The wallet these balances belong to; the confirmation lets only this wallet sign.
            val walletId = accountInteractor.selectedMetaAccount().id

            val amount = enteredAmountBigDecimalFlow.value
            val inPlanks = asset.token.planksFromAmount(amount).orZero()
            val recipientAddress = addressInputFlow.value
            val selfAddress = currentAccountAddress(asset.token.configuration.chainId) ?: return@launch
            val fee = originFeeInPlanksFlow.value
            val destinationFeeAmount = destinationFeeAmountFlow.value ?: BigDecimal.ZERO

            val providerContext = routeCapability.providerContext
            if (providerContext != null) {
                val confirmedQuote = runCatching {
                    reviewedBridgeInteractor.quote(
                        providerId = providerContext.providerId,
                        routeId = providerContext.routeId,
                        originChainId = requireNotNull(originChainId),
                        destinationChainId = requireNotNull(destinationChainId),
                        asset = asset.token.configuration,
                        recipientAddress = recipientAddress,
                        amount = amount
                    )
                }.getOrElse { error ->
                    showError(error)
                    return@launch
                }
                if (confirmedQuote.runtimeFingerprint != providerContext.runtimeFingerprint) {
                    showError(IllegalStateException("cross_chain_runtime_fingerprint_changed"))
                    return@launch
                }
                reviewedBridgeQuoteFlow.value = confirmedQuote
                onNextStep(walletId, providerContext, confirmedQuote)
                return@launch
            }

            // Each chain sync clears the discovery snapshot, so the route can disappear after the capability check.
            val minLimitInPlanks = try {
                xcmInteractor.getAmountMinLimit(
                    requireNotNull(originChainId),
                    requireNotNull(destinationChainId),
                    asset.token.configuration
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                showError(resourceManager.getString(R.string.cross_chain_no_supported_route))
                return@launch
            }
            val minLimit = minLimitInPlanks?.let { asset.token.configuration.amountFromPlanks(it) }
            if(minLimit != null && amount < minLimit && minLimit != BigDecimal.ZERO) {
                showError(
                    title = resourceManager.getString(R.string.common_attention),
                    message = resourceManager.getString(R.string.sora_bridge_low_amount_format_alert_2, minLimit.formatCrypto(asset.token.configuration.symbol) ),
                    negativeButtonText = resourceManager.getString(R.string.common_cancel)
                )
                return@launch
            }

            val destinationChainId = chainAssetsManager.destinationChainId ?: return@launch
            val validationProcessResult = validateTransferUseCase.validateXcmTransfer(
                amountInPlanks = inPlanks,
                originAsset = asset,
                destinationChainId = destinationChainId,
                destinationAddress = recipientAddress,
                originAddress = selfAddress,
                originFee = fee,
                confirmedValidations = confirmedValidations,
                transferMyselfAvailable = true,
                destinationFee = destinationFeeAmount
            )

            // error occurred inside validation
            validationProcessResult.exceptionOrNull()?.let {
                showError(it)
                return@launch
            }
            val validationResult = validationProcessResult.requireValue()

            ValidationException.fromValidationResult(validationResult, resourceManager)?.let {
                if (it is ValidationWarning) {
                    _openValidationWarningEvent.value = Event(validationResult to it)
                } else {
                    showError(it)
                }
                return@launch
            }
            // all checks have passed - go to next step

            onNextStep(walletId)
        }
    }

    private fun onNextStep(
        walletId: Long,
        providerContext: CrossChainProviderContext? = null,
        bridgeQuote: ReviewedBridgeQuote? = null
    ) {
        viewModelScope.launch {
            val transferDraft = buildTransferDraft(walletId, providerContext, bridgeQuote) ?: return@launch
            val phishingType = phishingModelFlow.firstOrNull()?.type

            router.openCrossChainSendConfirm(transferDraft, phishingType)
            return@launch
        }
    }

    private val tipFlow = chainAssetsManager.originChainIdFlow.map { it?.let { walletConstants.tip(it) } }
    private val tipAmountFlow = combine(tipFlow, assetFlow) { tip: BigInteger?, asset: Asset? ->
        tip?.let {
            asset?.token?.amountFromPlanks(it)
        }
    }

    private suspend fun buildTransferDraft(
        walletId: Long,
        providerContext: CrossChainProviderContext?,
        bridgeQuote: ReviewedBridgeQuote?
    ): CrossChainTransferDraft? {
        val recipientAddress = addressInputFlow.value
        val originChainId = originChainId ?: return null
        val destinationChainId = chainAssetsManager.destinationChainId ?: return null
        val assetId = assetId ?: return null
        val asset = assetFlow.value?.token?.configuration ?: return null
        require((providerContext == null) == (bridgeQuote == null)) {
            "Cross-chain bridge confirmation context must be complete"
        }
        val originFeeAmount = if (bridgeQuote == null) {
            originFeeAmountFlow.value ?: return null
        } else {
            val utilityAsset = walletInteractor.getChain(originChainId).assets.filter { it.isUtility }.single()
            BigDecimal(bridgeQuote.originFeeInPlanks, utilityAsset.precision)
        }
        val destinationFeeAmount = if (bridgeQuote == null) {
            destinationFeeAmountFlow.value ?: BigDecimal.ZERO
        } else {
            BigDecimal(bridgeQuote.destinationFeeInPlanks, asset.precision)
        }
        val amount = enteredAmountBigDecimalFlow.value
        val tip = tipAmountFlow.firstOrNull()

        return CrossChainTransferDraft(
            amount,
            originChainId,
            destinationChainId,
            originFeeAmount,
            destinationFeeAmount,
            assetId,
            recipientAddress,
            tip,
            asset.symbol,
            metaAccountId = walletId,
            destinationFeeIncluded = bridgeQuote == null && destinationFeeIncludedFlow.value,
            providerId = providerContext?.providerId,
            routeId = providerContext?.routeId,
            runtimeFingerprint = bridgeQuote?.runtimeFingerprint,
            executionFingerprint = bridgeQuote?.executionFingerprint,
            originFeeInPlanks = bridgeQuote?.originFeeInPlanks?.toString(),
            destinationFeeInPlanks = bridgeQuote?.destinationFeeInPlanks?.toString(),
            effectiveMinimumInPlanks = bridgeQuote?.effectiveMinimumInPlanks?.toString()
        )
    }

    override fun onDestinationChainClick() {
        chainAssetsManager.observeChainIdAndAssetIdResult(
            scope = viewModelScope,
            chainType = ChainType.Destination,
            onError = { showError(it) }
        )

        router.openSelectChainForXcm(
            selectedChainId = chainAssetsManager.destinationChainId,
            xcmChainType = XcmChainType.Destination,
            selectedOriginChainId = originChainId,
            xcmOriginAssetId = assetId,
            xcmAssetSymbol = chainAssetsManager.assetSymbol
        )
    }

    override fun onOriginChainClick() {
        chainAssetsManager.observeChainIdAndAssetIdResult(
            scope = viewModelScope,
            chainType = ChainType.Origin,
            onError = { showError(it) }
        )

        router.openSelectChainForXcm(
            selectedChainId = originChainId,
            xcmChainType = XcmChainType.Origin,
            selectedOriginChainId = null,
            xcmOriginAssetId = null,
            xcmAssetSymbol = null
        )
    }

    override fun onAssetClick() {
        val originChainId = originChainId ?: return

        chainAssetsManager.observeChainIdAndAssetIdResult(
            scope = viewModelScope,
            chainType = ChainType.Origin,
            onError = { showError(it) }
        )
        router.openSelectAsset(
            chainId = originChainId,
            selectedAssetId = assetId,
            isFilterXcmAssets = true
        )
    }

    override fun onNavigationClick() {
        router.back()
    }

    override fun onQrClick() {
        viewModelScope.launch {
            _openScannerEvent.emit(Unit)
        }
    }

    override fun onHistoryClick() {
        originChainId?.let {
            router.openAddressHistoryWithResult(it)
                .onEach { address ->
                    selectedWalletIdFlow.value = null
                    addressInputFlow.value = address
                }
                .launchIn(viewModelScope)
        }
    }

    override fun onPasteClick() {
        clipboardManager.getFromClipboard()?.let { buffer ->
            selectedWalletIdFlow.value = null
            addressInputFlow.value = buffer
        }
    }

    override fun onAmountFocusChanged(isFocused: Boolean) {
        amountInputFocusFlow.value = isFocused
    }

    fun qrCodeScanned(content: String) {
        viewModelScope.launch {
            val result = walletInteractor.tryReadAddressFromSoraFormat(content) ?: content

            selectedWalletIdFlow.value = null
            addressInputFlow.value = result
        }
    }

    override fun onQuickAmountInput(input: Double) {
        launch {
            val valuesMap = quickInputsStateFlow.first { !it.isNullOrEmpty() }.cast<Map<Double, BigDecimal>>()
            val amount = valuesMap[input] ?: return@launch

            // The field shows five decimals, and the transfer must send exactly what it shows.
            // Rounding down never sends more than the share the button computed.
            val shown = amount.setScale(QUICK_AMOUNT_DECIMALS, RoundingMode.DOWN).stripTrailingZeros()
            visibleAmountFlow.value = shown
            enteredAmountBigDecimalFlow.value = shown
        }
    }

    override fun onMyWalletsClick() {
        router.openWalletSelectorForResult(
            selectedWalletId = selectedWalletIdFlow.value,
            walletSelectionMode = WalletSelectionMode.ExternalSelectedWallet
        )
            .onEach(::setAddressByMetaAccountId)
            .launchIn(viewModelScope)
    }

    private fun setAddressByMetaAccountId(metaId: Long) {
        viewModelScope.launch {
            selectedWalletIdFlow.value = metaId
            val metaAccount = accountInteractor.getMetaAccount(metaId)
            val destinationChainId = chainAssetsManager.destinationChainId ?: return@launch
            val destinationChain = walletInteractor.getChain(destinationChainId)
            val address = metaAccount.address(destinationChain) ?: return@launch
            addressInputFlow.value = address
        }
    }

    override fun onWarningInfoClick() {
        isWarningExpanded.value = !isWarningExpanded.value
    }

    fun warningConfirmed(validationResult: TransferValidationResult) {
        confirmedValidations.add(validationResult)
        onNextClick()
    }

    fun setSoftKeyboardOpen(isOpen: Boolean) {
        isSoftKeyboardOpenFlow.value = isOpen
    }
}
