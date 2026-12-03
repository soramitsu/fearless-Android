package jp.co.soramitsu.account.impl.presentation.filebackup

import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Button
import androidx.compose.material.Checkbox
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import jp.co.soramitsu.backup.file.WalletBackupFile
import jp.co.soramitsu.backup.file.WalletBackupNfc
import jp.co.soramitsu.feature_account_impl.R

@Composable
internal fun WalletFileScreen(
    vm: WalletFileViewModel, scroll: ScrollState, nfc: Boolean, choose: () -> Unit, save: () -> Unit,
    confirmCopy: () -> Unit, scan: (CharArray, Boolean) -> Unit
) {
    var password by remember(vm.inputGeneration) { mutableStateOf("") }
    var confirmation by remember(vm.inputGeneration) { mutableStateOf("") }
    var pin by remember(vm.inputGeneration) { mutableStateOf("") }
    var confirmedPin by remember(vm.inputGeneration) { mutableStateOf("") }
    var rememberPassword by remember { mutableStateOf(false) }
    var addingPassword by remember(vm.inputGeneration) { mutableStateOf(false) }
    val enabled = !vm.busy
    val enrolling = vm.exporting || vm.editingFile
    Column(Modifier.verticalScroll(scroll).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(when { vm.editingFile -> R.string.file_backup_add_spare; vm.exporting -> R.string.file_backup_export; else -> R.string.file_backup_import }), style = MaterialTheme.typography.h5)
        if (vm.done) {
            Text(stringResource(if (enrolling) R.string.file_backup_complete else R.string.file_backup_restored))
            if (vm.unavailableChainIds.isNotEmpty()) {
                Text(stringResource(R.string.file_backup_networks_pending, vm.unavailableChainIds.joinToString(", ")))
            }
        } else if (vm.awaitingOffDeviceCopy) {
            Text(stringResource(R.string.file_backup_copy_explanation))
            FileAction(R.string.file_backup_save_another_copy, enabled, save)
            FileAction(R.string.file_backup_open_off_device, enabled, confirmCopy)
        } else {
            if (vm.exporting) Text(stringResource(R.string.file_backup_explanation))
            if (!enrolling) FileAction(R.string.file_backup_choose, enabled, choose)
            if (vm.exporting || vm.fileChosen) {
                Text(stringResource(R.string.file_backup_keys, vm.keyCount))
                if (!enrolling && nfc && vm.keyCount < WalletBackupFile.MAX_KEYS) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(vm.addingSpare, vm::chooseSpareMode, enabled = enabled)
                        Text(stringResource(R.string.file_backup_add_spare))
                    }
                }
                if (!enrolling && !vm.addingSpare && vm.mayConfirmRestoreCopy) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(vm.confirmedRestoreCopy, vm::confirmRestoreLocation, enabled = enabled)
                        Text(stringResource(R.string.file_backup_restore_location))
                    }
                }
                if (!vm.retrySave && (enrolling && vm.keyCount < WalletBackupFile.MAX_KEYS || !enrolling && vm.keyCount > 0)) {
                    if (nfc) {
                        val minimum = vm.minimumNewPinLength
                        if (minimum != null) {
                            Text(stringResource(R.string.file_backup_pin_setup, minimum))
                            SecretField(R.string.file_backup_new_pin, pin, enabled) { pin = it }
                            SecretField(R.string.file_backup_confirm_pin, confirmedPin, enabled) { confirmedPin = it }
                            FileAction(R.string.file_backup_set_pin,
                                enabled && pin.length in minimum..WalletBackupNfc.MAX_NEW_PIN_DIGITS && pin.all { it in '0'..'9' } && pin == confirmedPin) {
                                val input = pin.toCharArray()
                                pin = ""
                                confirmedPin = ""
                                scan(input, true)
                            }
                            TextButton(onClick = vm::cancelPinSetup, enabled = enabled) {
                                Text(stringResource(R.string.file_backup_cancel))
                            }
                        } else {
                            SecretField(R.string.file_backup_pin, pin, enabled) { pin = it }
                            FileAction(when { enrolling -> R.string.file_backup_add_key; vm.addingSpare -> R.string.file_backup_unlock_key; else -> R.string.file_backup_restore_key }, enabled) {
                                val input = pin.toCharArray()
                                pin = ""
                                scan(input, false)
                            }
                        }
                    } else Text(stringResource(R.string.file_backup_nfc_off))
                }
                if (vm.exporting && !vm.hasPassphrase && !vm.retrySave) {
                    if (!addingPassword) FileAction(R.string.file_backup_add_password, enabled) { addingPassword = true }
                    else {
                        SecretField(R.string.file_backup_password, password, enabled) { password = it }
                        SecretField(R.string.file_backup_confirm, confirmation, enabled) { confirmation = it }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(rememberPassword, { rememberPassword = it }, enabled = enabled)
                            Text(stringResource(R.string.file_backup_remember))
                        }
                        FileAction(R.string.file_backup_use_password, enabled && password.codePointCount(0, password.length) >= 12 && password == confirmation) {
                            val input = password.toCharArray()
                            password = ""
                            confirmation = ""
                            vm.addPassphrase(input, rememberPassword)
                        }
                    }
                }
                if (vm.exporting && vm.hasPassphrase) Text(stringResource(R.string.file_backup_password_added))
                if (!enrolling && vm.hasPassphrase) {
                    SecretField(R.string.file_backup_enter_password, password, enabled) { password = it }
                    FileAction(if (vm.addingSpare) R.string.file_backup_unlock_password else R.string.file_backup_restore_password, enabled && password.isNotEmpty()) {
                        val input = password.toCharArray()
                        password = ""
                        vm.unlock(input)
                    }
                    if (vm.savedPassphraseAvailable) FileAction(R.string.file_backup_use_saved, enabled, vm::unlockSaved)
                }
                if (vm.editingFile) FileAction(R.string.file_backup_save_copy, enabled && vm.hasNewKey, save)
                if (vm.exporting && (vm.keyCount > 0 || vm.hasPassphrase)) {
                    FileAction(if (vm.retrySave) R.string.file_backup_retry else R.string.file_backup_save, enabled,
                        if (vm.retrySave) vm::retry else save)
                }
            }
        }
        vm.message?.let { Text(stringResource(it)) }
        if (vm.scanning) {
            Text(stringResource(R.string.file_backup_tap))
            FileAction(R.string.file_backup_stop_scan, true, vm::cancelScan)
        } else if (vm.busy) Text(stringResource(R.string.file_backup_working))
        TextButton(onClick = vm::finish, enabled = enabled) {
            Text(stringResource(if (vm.done) R.string.file_backup_finish else R.string.file_backup_cancel))
        }
    }
}

@Composable
private fun FileAction(@StringRes label: Int, enabled: Boolean, action: () -> Unit) {
    Button(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(label)) }
}

@Composable
private fun SecretField(@StringRes label: Int, value: String, enabled: Boolean, change: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = { if (it.length <= 1024) change(it) }, enabled = enabled,
        label = { Text(stringResource(label)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
}
