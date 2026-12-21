package jp.co.soramitsu.staking.impl.presentation.staking.controller.confirm

import jp.co.soramitsu.staking.impl.presentation.common.StakingSeal
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.liveData
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import jp.co.soramitsu.account.api.presentation.actions.ExternalAccountActions
import jp.co.soramitsu.common.address.AddressIconGenerator
import jp.co.soramitsu.common.address.createAddressModel
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.mixin.api.Validatable
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.utils.flowOf
import jp.co.soramitsu.common.utils.inBackground
import jp.co.soramitsu.common.utils.requireException
import jp.co.soramitsu.common.utils.requireValue
import jp.co.soramitsu.common.validation.ValidationExecutor
import jp.co.soramitsu.feature_staking_impl.R
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.model.getSupportedAddressExplorers
import jp.co.soramitsu.staking.impl.domain.StakingInteractor
import jp.co.soramitsu.staking.impl.domain.staking.controller.ControllerInteractor
import jp.co.soramitsu.staking.impl.domain.validations.controller.SetControllerValidationPayload
import jp.co.soramitsu.staking.impl.domain.validations.controller.SetControllerValidationSystem
import jp.co.soramitsu.staking.impl.presentation.StakingRouter
import jp.co.soramitsu.staking.impl.presentation.staking.controller.set.bondSetControllerValidationFailure
import jp.co.soramitsu.wallet.api.data.mappers.mapFeeToFeeModel
import jp.co.soramitsu.wallet.api.presentation.mixin.fee.FeeStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@HiltViewModel
class ConfirmSetControllerViewModel @Inject constructor(
    private val router: StakingRouter,
    private val controllerInteractor: ControllerInteractor,
    private val addressIconGenerator: AddressIconGenerator,
    private val interactor: StakingInteractor,
    private val resourceManager: ResourceManager,
    private val chainRegistry: ChainRegistry,
    private val externalActions: ExternalAccountActions.Presentation,
    private val validationExecutor: ValidationExecutor,
    private val validationSystem: SetControllerValidationSystem,
    private val savedStateHandle: SavedStateHandle
) : BaseViewModel(),
    Validatable by validationExecutor,
    ExternalAccountActions by externalActions {

    private val payload = savedStateHandle.get<ConfirmSetControllerPayload>(PAYLOAD_KEY)!!

    private val assetFlow = if (payload.chainId.isNullOrEmpty()) {
        interactor.currentAssetFlow()
    } else {
        flowOf { requireNotNull(interactor.getUtilityAsset(payload.chainId)) }
    }.share()

    val feeStatusLiveData = assetFlow.map { asset ->
        val feeModel = mapFeeToFeeModel(payload.fee, asset.token)

        FeeStatus.Loaded(feeModel)
    }
        .inBackground()
        .asLiveData()

    val stashAddressLiveData = liveData {
        emit(generateIcon(payload.stashAddress))
    }
    val controllerAddressLiveData = liveData {
        emit(generateIcon(payload.controllerAddress))
    }

    fun confirmClicked() {
        maybeConfirm()
    }

    fun openStashExternalActions() {
        viewModelScope.launch {
            val chainId = assetFlow.first().token.configuration.chainId
            val chain = chainRegistry.getChain(chainId)
            val supportedExplorers = chain.explorers.getSupportedAddressExplorers(payload.stashAddress)
            val externalActionsPayload = ExternalAccountActions.Payload(
                value = payload.stashAddress,
                explorers = supportedExplorers
            )

            externalActions.showExternalActions(externalActionsPayload)
        }
    }

    fun openControllerExternalActions() {
        viewModelScope.launch {
            val chainId = assetFlow.first().token.configuration.chainId
            val chain = chainRegistry.getChain(chainId)
            val supportedExplorers = chain.explorers.getSupportedAddressExplorers(payload.controllerAddress)
            val externalActionsPayload = ExternalAccountActions.Payload(
                value = payload.controllerAddress,
                explorers = supportedExplorers
            )

            externalActions.showExternalActions(externalActionsPayload)
        }
    }

    private fun maybeConfirm() = launch {
        val payload = SetControllerValidationPayload(
            stashAddress = payload.stashAddress,
            controllerAddress = payload.controllerAddress,
            fee = payload.fee,
            transferable = payload.transferable
        )

        validationExecutor.requireValid(
            validationSystem = validationSystem,
            payload = payload,
            validationFailureTransformer = { bondSetControllerValidationFailure(it, resourceManager) }
        ) {
            sendTransaction()
        }
    }

    private fun sendTransaction() = launch {
        val result = StakingSeal.submit {
            controllerInteractor.setController(
                stashAccountAddress = payload.stashAddress,
                controllerAccountAddress = payload.controllerAddress
            )
        }

        if (result.isSuccess) {
            showMessage(resourceManager.getString(R.string.staking_controller_change_success), result.requireValue())

            router.returnToMain()
        } else {
            showError(result.requireException())
        }
    }

    private suspend fun generateIcon(address: String) = addressIconGenerator
        .createAddressModel(
            address,
            AddressIconGenerator.SIZE_SMALL,
            interactor.getProjectedAccount(address).name
        )

    fun back() {
        router.back()
    }
}
