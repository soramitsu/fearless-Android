package jp.co.soramitsu.account.impl.presentation.mnemonic.backup

import android.app.Activity
import android.content.Intent
import android.widget.LinearLayout
import androidx.activity.result.ActivityResultLauncher
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.account.api.domain.model.AddAccountPayload
import jp.co.soramitsu.account.api.presentation.backup.GoogleBackupIssue
import jp.co.soramitsu.account.api.presentation.backup.showGoogleBackupIssue
import jp.co.soramitsu.account.api.presentation.backup.toGoogleBackupIssue
import jp.co.soramitsu.account.api.presentation.create_backup_password.SaveBackupPayload
import jp.co.soramitsu.account.impl.presentation.AccountRouter
import jp.co.soramitsu.account.impl.presentation.create_backup_password.CreateBackupPasswordDialog
import jp.co.soramitsu.account.impl.presentation.common.mixin.api.CryptoTypeChooserMixin
import jp.co.soramitsu.account.impl.presentation.mnemonic.backup.exceptions.NotValidDerivationPath
import jp.co.soramitsu.account.impl.presentation.mnemonic.confirm.ConfirmMnemonicPayload
import jp.co.soramitsu.account.impl.presentation.mnemonic.confirm.ConfirmMnemonicPayload.CreateExtras
import jp.co.soramitsu.backup.BackupService
import jp.co.soramitsu.backup.GoogleSignInResult
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.compose.component.MnemonicWordModel
import jp.co.soramitsu.common.compose.component.mapMnemonicToMnemonicWords
import jp.co.soramitsu.common.data.backup.WalletFileBackupAvailability
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.model.WalletEcosystem
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.utils.DEFAULT_DERIVATION_PATH
import jp.co.soramitsu.common.utils.Event
import jp.co.soramitsu.common.utils.requireException
import jp.co.soramitsu.feature_account_impl.R
import jp.co.soramitsu.fearless_utils.encrypt.junction.BIP32JunctionDecoder
import jp.co.soramitsu.fearless_utils.encrypt.mnemonic.Mnemonic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class BackupMnemonicViewModel @Inject constructor(
    private val interactor: AccountInteractor,
    private val router: AccountRouter,
    private val cryptoTypeChooserMixin: CryptoTypeChooserMixin,
    private val savedStateHandle: SavedStateHandle,
    private val backupService: BackupService,
    private val resourceManager: ResourceManager,
    walletFileBackup: WalletFileBackupAvailability = WalletFileBackupAvailability()
) : BaseViewModel(),
    BackupMnemonicCallback,
    CryptoTypeChooserMixin by cryptoTypeChooserMixin {

    private val payload =
        savedStateHandle.get<BackupMnemonicPayload>(BackupMnemonicScreenKeys.PAYLOAD_KEY)!!
    val walletId = payload.walletId
    val isFileBackupAvailable = walletFileBackup.isEnabled && walletId == null && !payload.isFromGoogleBackup
    private var creatingForFile = false
    val committedFileWallet = savedStateHandle.getStateFlow<Long?>("encrypted_backup_wallet_id", null)
    private val committedFileWalletId get() = committedFileWallet.value

    val isEthereumAccount = payload.accountTypes.contains(WalletEcosystem.Ethereum)
    val isSubstrateAccount = payload.accountTypes.contains(WalletEcosystem.Substrate)
    val isTonAccount = payload.accountTypes.contains(WalletEcosystem.Ton)
    val isSubstrateAndEthereumAccount = isSubstrateAccount && isEthereumAccount
    val isSubstrateOrEthereumAccount = isSubstrateAccount || isEthereumAccount

    val isShowAdvancedBlock =
        !payload.isFromGoogleBackup && isSubstrateOrEthereumAccount
    val isShowBackupWithGoogle =
        !payload.isFromGoogleBackup && walletId == null && isSubstrateOrEthereumAccount && backupService.isAvailable
    val isShowSkipButton = isTonAccount

    val mnemonic = committedFileWallet.map { id ->
        if (id == null) generateMnemonic(BackupMnemonicDefaults.mnemonicLengthForNewWallet(payload.accountTypes)) else emptyList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val selectedEncryptionType = selectedEncryptionTypeLiveData.asFlow()
    private val substrateDerivationPath = MutableStateFlow("")
    private val ethereumDerivationPath = MutableStateFlow("")

    val state = combine(
        mnemonic,
        selectedEncryptionType,
        substrateDerivationPath,
        ethereumDerivationPath,
        committedFileWallet
    ) { mnemonic,
        selectedEncryptionType,
        substrateDerivationPath,
        ethereumDerivationPath,
        committed ->
        BackupMnemonicState(
            mnemonicWords = if (committed == null) mnemonic else emptyList(),
            selectedEncryptionType = selectedEncryptionType.name,
            accountTypes = payload.accountTypes,
            substrateDerivationPath = substrateDerivationPath,
            ethereumDerivationPath = ethereumDerivationPath,
            isFromGoogleBackup = payload.isFromGoogleBackup,
            showFileBackup = isFileBackupAvailable,
            fileWalletCommitted = committed != null
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BackupMnemonicState.Empty.copy(fileWalletCommitted = committedFileWalletId != null))

    private val substrateDerivationPathRegex = Regex("(//?[^/]+)*(///[^/]+)?")

    private val _showInfoEvent = MutableLiveData<Event<Unit>>()
    val showInfoEvent: LiveData<Event<Unit>> = _showInfoEvent

    // The wallet the user reviewed when starting a Google backup. Only the sign-in this screen
    // started opens the password screen, once, for exactly this wallet.
    private var pendingGoogleBackup: AddAccountPayload? = null

    fun homeButtonClicked() {
        if (creatingForFile) return
        if (committedFileWalletId != null) finishWithoutFile() else router.backToCreateAccountScreen()
    }

    fun infoClicked() {
        _showInfoEvent.value = Event(Unit)
    }

    override fun onNextClick(launcher: ActivityResultLauncher<Intent>) {
        viewModelScope.launch {
            val substrateDerivationPath = substrateDerivationPath.value
            val ethereumDerivationPath =
                ethereumDerivationPath.value.ifEmpty { BIP32JunctionDecoder.DEFAULT_DERIVATION_PATH }

            if (payload.isFromGoogleBackup) {
                backupPhraseInGoogle(substrateDerivationPath, ethereumDerivationPath, launcher)
                return@launch
            }

            openConfirmMnemonicOnCreate(substrateDerivationPath, ethereumDerivationPath)
        }
    }

    override fun onEncryptedFileClick() {
        createEncryptedBackup(substrateDerivationPath.value, ethereumDerivationPath.value)
    }

    fun createEncryptedBackup(substratePath: String, ethereumPath: String) {
        if (!isFileBackupAvailable || creatingForFile) return
        if (committedFileWalletId == null && !substratePath.matches(substrateDerivationPathRegex)) {
            showError(NotValidDerivationPath(resourceManager))
            return
        }
        creatingForFile = true
        viewModelScope.launch {
            try {
                val id = committedFileWalletId ?: run {
                    val account = getAddAccountPayload(substratePath, ethereumPath) ?: return@launch
                    interactor.createAccount(account).getOrThrow().also { savedStateHandle["encrypted_backup_wallet_id"] = it }
                }
                router.openWalletFileExport(id, onboarding = true, createPin = !interactor.isCodeSet())
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showError(failure)
            } finally {
                creatingForFile = false
            }
        }
    }

    override fun onBackupWithGoogleClick(
        launcher: ActivityResultLauncher<Intent>
    ) {
        viewModelScope.launch {
            backupPhraseInGoogle(substrateDerivationPath.value, ethereumDerivationPath.value, launcher)
        }
    }

    override fun onSubstrateDerivationPathChange(path: String) {
        substrateDerivationPath.value = path
    }

    override fun onEthereumDerivationPathChange(path: String) {
        ethereumDerivationPath.value = path
    }

    fun onNextClick(
        substrateDerivationPath: String,
        ethereumDerivationPath: String,
        launcher: ActivityResultLauncher<Intent>
    ) {
        viewModelScope.launch {
            if (payload.isFromGoogleBackup) {
                backupPhraseInGoogle(substrateDerivationPath, ethereumDerivationPath, launcher)
                return@launch
            }

            openConfirmMnemonicOnCreate(substrateDerivationPath, ethereumDerivationPath)
        }
    }

    private fun openConfirmMnemonicOnCreate(
        substrateDerivationPath: String,
        ethereumDerivationPath: String
    ) {
        if (creatingForFile || committedFileWalletId != null) return
        val cryptoTypeModel = selectedEncryptionTypeLiveData.value ?: return

        val mnemonicWords = mnemonic.value

        val mnemonic = mnemonicWords.map(MnemonicWordModel::word)
        val isSubstrateDerivationPathValid =
            substrateDerivationPath.matches(substrateDerivationPathRegex)
        if (isSubstrateDerivationPathValid.not()) {
            showError(NotValidDerivationPath(resourceManager))
            return
        }

        val createExtras = CreateExtras(
                payload.accountName,
                cryptoTypeModel.cryptoType,
                substrateDerivationPath,
                ethereumDerivationPath
            )

        val payload = ConfirmMnemonicPayload(
            mnemonic = mnemonic,
            metaId = walletId,
            createExtras = createExtras,
            accountTypes = payload.accountTypes
        )

        router.openConfirmMnemonicOnCreate(payload)
    }

    fun onGoogleBackupClick(
        substrateDerivationPath: String,
        ethereumDerivationPath: String,
        launcher: ActivityResultLauncher<Intent>
    ) {
        viewModelScope.launch {
            backupPhraseInGoogle(substrateDerivationPath, ethereumDerivationPath, launcher)
        }
    }

    private suspend fun backupPhraseInGoogle(
        substrateDerivationPath: String,
        ethereumDerivationPath: String,
        launcher: ActivityResultLauncher<Intent>
    ) {
        if (creatingForFile || committedFileWalletId != null) return
        val isSubstrateDerivationPathValid =
            substrateDerivationPath.matches(substrateDerivationPathRegex)
        if (isSubstrateDerivationPathValid.not()) {
            showError(NotValidDerivationPath(resourceManager))
            return
        }

        if (!backupService.isAvailable) {
            showGoogleBackupIssue(resourceManager, GoogleBackupIssue.UNAVAILABLE)
            return
        }

        // Captured before signing in: the sign-in result arrives later, and the wallet it creates
        // must be the one on screen now, with the derivation paths the user entered.
        pendingGoogleBackup = getAddAccountPayload(substrateDerivationPath, ethereumDerivationPath) ?: return

        if (payload.isFromGoogleBackup.not()) {
            backupService.logout()
        }
        if (backupService.authorize(launcher)) {
            openCreateBackupPasswordDialog()
        }
    }

    override fun onGoogleSignInSuccess() {
        openCreateBackupPasswordDialog()
    }

    private fun openCreateBackupPasswordDialog() {
        if (creatingForFile || committedFileWalletId != null) return
        // A repeated or unrequested sign-in result finds nothing pending and opens nothing.
        val wallet = pendingGoogleBackup ?: return
        pendingGoogleBackup = null
        val createAndSavePayload = SaveBackupPayload(
            walletId = null,
            addAccountPayload = wallet
        )
        router.openCreateBackupPasswordDialogWithResult(createAndSavePayload)
            .onEach { resultCode ->
                // A skipped backup still created the wallet, so it continues not marked as backed up.
                if (resultCode == Activity.RESULT_OK || resultCode == CreateBackupPasswordDialog.RESULT_BACKUP_SKIPPED) {
                    continueBasedOnCodeStatus()
                }
            }
            .launchIn(viewModelScope)
    }

    override fun onGoogleSignInFailed(result: GoogleSignInResult) {
        pendingGoogleBackup = null
        val issue = result.toGoogleBackupIssue() ?: return
        showGoogleBackupIssue(resourceManager, issue)
    }

    private suspend fun generateMnemonic(length: Mnemonic.Length): List<MnemonicWordModel> {
        val mnemonic = interactor.generateMnemonic(length)

        return withContext(Dispatchers.Default) {
            mapMnemonicToMnemonicWords(mnemonic)
        }
    }

    override fun onBackClick() {
        if (creatingForFile) return
        if (committedFileWalletId != null) finishWithoutFile() else router.back()
    }

    override fun finishWithoutFile() {
        if (committedFileWalletId == null || creatingForFile) return
        creatingForFile = true
        viewModelScope.launch {
            try {
                when {
                    !interactor.isCodeSet() -> router.openCreatePincode()
                    WalletSessionLock.isLocked() -> router.openInitialCheckPincode()
                    else -> router.openMain()
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showError(failure)
            } finally {
                creatingForFile = false
            }
        }
    }

    fun skipClicked() {
        if (creatingForFile || committedFileWalletId != null) return
        showError(
            title = resourceManager.getString(R.string.backup_not_backed_up_title),
            message = resourceManager.getString(R.string.backup_not_backed_up_message),
            positiveButtonText = resourceManager.getString(R.string.backup_not_backed_up_confirm),
            negativeButtonText = resourceManager.getString(R.string.common_cancel),
            buttonsOrientation = LinearLayout.HORIZONTAL,
            positiveClick = {
                proceed()
            }
        )
    }

    private fun proceed() {
        if (creatingForFile || committedFileWalletId != null) return
        viewModelScope.launch {
            val result = createAccount()
            if (result.isSuccess) {
                continueBasedOnCodeStatus()
            } else {
                showError(result.requireException())
            }
        }
    }

    /** Null until the phrase and its key type are ready, so nothing is backed up with missing parts. */
    private fun getAddAccountPayload(
        substrateDerivationPath: String,
        ethereumDerivationPath: String
    ): AddAccountPayload? {
        val mnemonicWords = this@BackupMnemonicViewModel.mnemonic.value.map(MnemonicWordModel::word)
        if (mnemonicWords.isEmpty()) return null
        val mnemonicString = mnemonicWords.joinToString(" ")

        return when {
            isSubstrateOrEthereumAccount -> {
                val cryptoTypeModel = selectedEncryptionTypeLiveData.value ?: return null
                AddAccountPayload.SubstrateOrEvm(
                    payload.accountName,
                    mnemonicString,
                    cryptoTypeModel.cryptoType,
                    substrateDerivationPath,
                    ethereumDerivationPath.ifEmpty { BIP32JunctionDecoder.DEFAULT_DERIVATION_PATH },
                    null,
                    false,
                    freshlyGenerated = true
                )
            }

            isTonAccount -> AddAccountPayload.Ton(
                payload.accountName,
                mnemonicString,
                false
            )

            else -> error("AccountType not specified")
        }
    }

    private suspend fun createAccount(): Result<Long> {
        val mnemonicWords = this@BackupMnemonicViewModel.mnemonic.value.map(MnemonicWordModel::word)
        val mnemonicString = mnemonicWords.joinToString(" ")

        val addAccountPayload = when {
            isSubstrateOrEthereumAccount -> {
                val cryptoTypeModel = selectedEncryptionTypeLiveData.value ?: return Result.failure(
                    IllegalStateException("There must be encryption type selected for substrate ecosystem")
                )
                val substrateDerivationPath = substrateDerivationPath.value
                val ethereumDerivationPath =
                    ethereumDerivationPath.value.ifEmpty { BIP32JunctionDecoder.DEFAULT_DERIVATION_PATH }
                AddAccountPayload.SubstrateOrEvm(
                    payload.accountName,
                    mnemonicString,
                    cryptoTypeModel.cryptoType,
                    substrateDerivationPath,
                    ethereumDerivationPath,
                    null,
                    false,
                    freshlyGenerated = true
                )
            }

            isTonAccount -> AddAccountPayload.Ton(
                payload.accountName,
                mnemonicString,
                false
            )

            else -> return Result.failure(
                IllegalStateException("AccountType not specified")
            )
        }
        return interactor.createAccount(addAccountPayload)
    }

    private fun continueBasedOnCodeStatus() {
        launch(Dispatchers.Main) {
            if (interactor.isCodeSet()) {
                router.openMain()
            } else {
                router.openCreatePincode()
            }
        }
    }
}
