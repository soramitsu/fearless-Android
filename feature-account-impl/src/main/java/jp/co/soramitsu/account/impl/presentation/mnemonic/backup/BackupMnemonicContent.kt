package jp.co.soramitsu.account.impl.presentation.mnemonic.backup

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import jp.co.soramitsu.backup.GoogleSignInResult
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.compose.component.AccentButton
import jp.co.soramitsu.common.compose.component.AdvancedExpandableText
import jp.co.soramitsu.common.compose.component.B0
import jp.co.soramitsu.common.compose.component.B1
import jp.co.soramitsu.common.compose.component.DropDown
import jp.co.soramitsu.common.compose.component.DropDownViewState
import jp.co.soramitsu.common.compose.component.GrayButton
import jp.co.soramitsu.common.compose.component.GoogleButton
import jp.co.soramitsu.common.compose.component.MarginVertical
import jp.co.soramitsu.common.compose.component.MnemonicWordModel
import jp.co.soramitsu.common.compose.component.MnemonicWords
import jp.co.soramitsu.common.compose.component.TextInput
import jp.co.soramitsu.common.compose.component.TextInputViewState
import jp.co.soramitsu.common.compose.component.Toolbar
import jp.co.soramitsu.common.compose.component.ToolbarViewState
import jp.co.soramitsu.common.compose.theme.FearlessAppTheme
import jp.co.soramitsu.common.compose.theme.customColors
import jp.co.soramitsu.common.model.WalletEcosystem
import jp.co.soramitsu.fearless_utils.encrypt.EncryptionType

data class BackupMnemonicState(
    val mnemonicWords: List<MnemonicWordModel>,
    val selectedEncryptionType: String,
    val accountTypes: List<WalletEcosystem>,
    val substrateDerivationPath: String,
    val ethereumDerivationPath: String,
    val isFromGoogleBackup: Boolean,
    val showFileBackup: Boolean = false,
    val fileWalletCommitted: Boolean = false
) {
    companion object {
        val Empty = BackupMnemonicState(
            mnemonicWords = emptyList(),
            selectedEncryptionType = "",
            accountTypes = emptyList(),
            substrateDerivationPath = "",
            ethereumDerivationPath = "",
            isFromGoogleBackup = false
        )
    }
}

interface BackupMnemonicCallback {

    fun onNextClick(launcher: ActivityResultLauncher<Intent>)

    fun onEncryptedFileClick()

    fun finishWithoutFile()

    fun onBackClick()

    fun onGoogleSignInFailed(result: GoogleSignInResult)

    fun onGoogleSignInSuccess()

    fun onSubstrateDerivationPathChange(path: String)

    fun onEthereumDerivationPathChange(path: String)

    fun chooseEncryptionClicked()

    fun onBackupWithGoogleClick(
        launcher: ActivityResultLauncher<Intent>
    )
}

@Composable
fun BackupMnemonicContent(
    state: BackupMnemonicState,
    isGoogleAvailable: Boolean,
    callback: BackupMnemonicCallback
) {
    Column {
        Toolbar(
            modifier = Modifier.padding(bottom = 12.dp),
            state = ToolbarViewState(
                title = stringResource(if (state.fileWalletCommitted) R.string.wallet_file_create_action else R.string.backup_mnemonic_title),
                navigationIcon = R.drawable.ic_arrow_back_24dp
            ),
            onNavigationClick = callback::onBackClick
        )

        if (state.fileWalletCommitted) {
            BackHandler(onBack = callback::finishWithoutFile)
            Column(modifier = Modifier.padding(16.dp)) {
                B0(text = stringResource(R.string.wallet_file_backup_pending))
                MarginVertical(16.dp)
                AccentButton(text = stringResource(R.string.wallet_file_resume), modifier = Modifier.fillMaxWidth(),
                    onClick = callback::onEncryptedFileClick)
                MarginVertical(8.dp)
                GrayButton(text = stringResource(R.string.wallet_file_continue_without), modifier = Modifier.fillMaxWidth(),
                    onClick = callback::finishWithoutFile)
            }
            return@Column
        }

        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            B0(
                text = stringResource(R.string.backup_mnemonic_description),
                color = MaterialTheme.customColors.colorGreyText,
                textAlign = TextAlign.Center
            )

            MarginVertical(margin = 16.dp)

            MnemonicWords(
                mnemonicWords = state.mnemonicWords
            )

            MarginVertical(margin = 16.dp)

            if (state.isFromGoogleBackup.not()) {
                AdvancedExpandableText(
                    title = stringResource(id = R.string.common_advanced),
                    initialState = false,
                    content = {
                        DropDown(
                            state = DropDownViewState(
                                text = state.selectedEncryptionType,
                                hint = stringResource(R.string.substrate_crypto_type)
                            ),
                            onClick = callback::chooseEncryptionClicked
                        )
                        MarginVertical(margin = 12.dp)
                        TextInput(
                            state = TextInputViewState(
                                text = state.substrateDerivationPath,
                                hint = stringResource(R.string.substrate_secret_derivation_path)
                            ),
                            onInput = callback::onSubstrateDerivationPathChange
                        )
                        MarginVertical(margin = 8.dp)
                        B1(
                            text = stringResource(R.string.onboarding_substrate_derivation_path_hint),
                            color = MaterialTheme.customColors.colorGreyText
                        )
                        MarginVertical(margin = 12.dp)
                        DropDown(
                            state = DropDownViewState(
                                text = stringResource(R.string.ECDSA_crypto_type),
                                hint = stringResource(R.string.ethereum_crypto_type),
                                isActive = false
                            ),
                            onClick = {}
                        )
                        MarginVertical(margin = 12.dp)
                        TextInput(
                            state = TextInputViewState(
                                text = state.ethereumDerivationPath,
                                hint = stringResource(R.string.ethereum_secret_derivation_path)
                            ),
                            onInput = callback::onEthereumDerivationPathChange
                        )
                        MarginVertical(margin = 8.dp)
                        B1(
                            text = stringResource(R.string.onboarding_ethereum_derivation_path_hint),
                            color = MaterialTheme.customColors.colorGreyText
                        )
                        MarginVertical(margin = 24.dp)
                    }
                )
            }
        }

        val launcher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                callback.onGoogleSignInSuccess()
            } else {
                callback.onGoogleSignInFailed(GoogleSignInResult.parse(result.resultCode, result.data))
            }
        }

        val buttonText = if (state.isFromGoogleBackup) {
            stringResource(R.string.common_continue)
        } else {
            stringResource(R.string.account_confirmation_title)
        }
        AccentButton(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .height(48.dp)
                .fillMaxWidth(),
            text = buttonText,
            onClick = {
                callback.onNextClick(launcher)
            }
        )

        if (state.showFileBackup) {
            MarginVertical(8.dp)
            GrayButton(
                text = stringResource(R.string.wallet_file_create_action),
                modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
                onClick = callback::onEncryptedFileClick
            )
        }
        if (isGoogleAvailable && state.isFromGoogleBackup.not()) {
            MarginVertical(8.dp)
            GoogleButton(
                modifier = Modifier
                    .padding(horizontal = 16.dp),
                text = stringResource(id = R.string.btn_backup_with_google),
                onClick = {
                    callback.onBackupWithGoogleClick(launcher)
                }
            )
        }
        MarginVertical(12.dp)
    }
}

@Preview
@Composable
private fun PreviewBackupMnemonicContent() {
    FearlessAppTheme {
        BackupMnemonicContent(
            state = BackupMnemonicState(
                mnemonicWords = listOf(MnemonicWordModel("1", "one"), MnemonicWordModel("2", "two"), MnemonicWordModel("3", "three")),
                selectedEncryptionType = EncryptionType.ECDSA.rawName,
                accountTypes = listOf(WalletEcosystem.Substrate),
                substrateDerivationPath = "",
                ethereumDerivationPath = "",
                isFromGoogleBackup = false
            ),
            isGoogleAvailable = true,
            callback = object : BackupMnemonicCallback {
                override fun onNextClick(launcher: ActivityResultLauncher<Intent>) {}
                override fun onEncryptedFileClick() {}
                override fun finishWithoutFile() {}
                override fun onBackClick() {}
                override fun onGoogleSignInFailed(result: GoogleSignInResult) {}
                override fun onGoogleSignInSuccess() {}
                override fun onSubstrateDerivationPathChange(path: String) {}
                override fun onEthereumDerivationPathChange(path: String) {}
                override fun chooseEncryptionClicked() {}
                override fun onBackupWithGoogleClick(launcher: ActivityResultLauncher<Intent>) {}
            }
        )
    }
}
