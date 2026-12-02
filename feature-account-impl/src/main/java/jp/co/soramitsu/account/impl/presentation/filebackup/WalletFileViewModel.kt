package jp.co.soramitsu.account.impl.presentation.filebackup

import android.app.Activity
import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import javax.inject.Inject
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.account.impl.data.repository.AndroidFileWalletStore
import jp.co.soramitsu.account.impl.data.repository.withPortablePlaintextOnIo
import jp.co.soramitsu.account.impl.presentation.AccountRouter
import jp.co.soramitsu.backup.file.WalletBackupFile
import jp.co.soramitsu.backup.file.WalletBackupNfc
import jp.co.soramitsu.common.base.BaseViewModel
import jp.co.soramitsu.common.data.storage.encrypt.PinHealth
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.feature_account_impl.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class WalletFileViewModel @Inject internal constructor(
    handle: SavedStateHandle,
    private val store: AndroidFileWalletStore,
    private val interactor: AccountInteractor,
    private val router: AccountRouter,
    @ApplicationContext private val context: Context
) : BaseViewModel() {
    private val walletId = handle.get<Long>(WalletFileFragment.WALLET_ID)
    private val onboarding = handle.get<Boolean>(WalletFileFragment.ONBOARDING) == true
    val exporting = walletId != null
    private var draft = if (exporting) WalletBackupFile.create() else null
    private var file: WalletBackupFile? = null
    private var sourceUri: Uri? = null
    private var pendingPassword: CharArray? = null
    private data class SavedFile(val uri: Uri, val fileHash: ByteArray, val walletHash: ByteArray)
    private var savedFile: SavedFile? = null
    private var job: Job? = null
    var keyCount by mutableStateOf(0)
        private set
    var hasPassphrase by mutableStateOf(false)
        private set
    var savedPassphraseAvailable by mutableStateOf(false)
        private set
    var fileChosen by mutableStateOf(false)
        private set
    var addingSpare by mutableStateOf(false)
        private set
    var editingFile by mutableStateOf(false)
        private set
    val hasNewKey get() = editingFile && keyCount > (file?.credentialIds?.size ?: 0)
    var done by mutableStateOf(false)
        private set
    var retrySave by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var scanning by mutableStateOf(false)
        private set
    var message by mutableStateOf<Int?>(null)
        private set
    var inputGeneration by mutableStateOf(0)
        private set

    init {
        viewModelScope.launch {
            combine(WalletSessionLock.locked, WalletViewOnlyAccess.enabled) { locked, viewOnly -> locked || viewOnly }
                .distinctUntilChanged().drop(1).collect { if (it && !done) discard() }
        }
    }

    fun readFile(uri: Uri) = action(R.string.file_backup_read_error) {
        addingSpare = false
        editingFile = false
        draft?.close()
        draft = null
        file = null
        fileChosen = false
        val parsed = withContext(Dispatchers.IO) {
            WalletBackupFile.parse(WalletFileDocuments.read(checkNotNull(context.contentResolver.openInputStream(uri))))
        }
        file = parsed
        sourceUri = uri
        keyCount = parsed.credentialIds.size
        hasPassphrase = parsed.hasPassphrase
        savedPassphraseAvailable = parsed.hasPassphrase && withContext(Dispatchers.IO) {
            // Other recovery methods remain usable during a device keystore failure.
            try { store.hasSavedPassphrase(parsed.salt) } catch (_: Exception) { false }
        }
        fileChosen = true
        inputGeneration++
    }

    fun chooseSpareMode(value: Boolean) {
        if (!busy && !editingFile && !exporting) addingSpare = value
    }

    fun addPassphrase(password: CharArray, remember: Boolean) = withInput(password, R.string.file_backup_password_error) {
        check(!WalletSessionLock.isLocked())
        val current = checkNotNull(draft)
        withContext(Dispatchers.Default) { synchronized(current) { current.addPassphrase(password) } }
        if (remember) pendingPassword = password.copyOf()
        hasPassphrase = true
    }

    fun scan(activity: Activity, pin: CharArray) = withInput(pin, R.string.file_backup_key_error) {
        scanning = true
        val keyPin = pin.takeIf { it.isNotEmpty() }
        if (exporting || editingFile) {
            if (exporting) check(!WalletSessionLock.isLocked())
            val current = checkNotNull(draft)
            WalletBackupNfc.enroll(activity, current.salt, current.credentialIds, keyPin).use { result ->
                if (exporting) check(!WalletSessionLock.isLocked())
                current.addKey(result.credentialId, result.secret)
                keyCount = current.credentialIds.size
            }
        } else {
            val selected = checkNotNull(file)
            WalletBackupNfc.unlock(activity, selected.salt, selected.credentialIds, keyPin).use { result ->
                if (addingSpare) {
                    startEditing(selected.draftWithKey(result.credentialId, result.secret))
                } else restore(selected.unlockKey(result.credentialId, result.secret))
            }
        }
    }

    fun unlock(password: CharArray) = withInput(password, R.string.file_backup_unlock_error) {
        val selected = checkNotNull(file)
        unlockWithPassword(selected, password)
    }

    fun unlockSaved() = action(R.string.file_backup_saved_password_error) {
        val selected = checkNotNull(file)
        var saved: CharArray? = null
        try {
            withContext(Dispatchers.IO) { saved = store.readPassphrase(selected.salt) }
            unlockWithPassword(selected, checkNotNull(saved))
        } finally { saved?.fill(0.toChar()) }
    }

    private suspend fun unlockWithPassword(selected: WalletBackupFile, password: CharArray) {
        if (addingSpare) {
            var opened: WalletBackupFile.Draft? = null
            try {
                withContext(Dispatchers.Default) { opened = selected.draftWithPassphrase(password) }
                startEditing(checkNotNull(opened))
                opened = null
            } finally { opened?.close() }
        } else restore(withPortablePlaintextOnIo { selected.unlockPassphrase(password) })
    }

    private fun startEditing(opened: WalletBackupFile.Draft) {
        draft = opened
        editingFile = true
    }

    private suspend fun restore(bytes: ByteArray) {
        try {
            store.restore(bytes)
            done = true
            file = null
            inputGeneration++
        } finally { bytes.fill(0) }
    }

    fun save(uri: Uri) = action(R.string.file_backup_write_error) {
        val current = checkNotNull(draft)
        if (editingFile) {
            check(hasNewKey && uri != sourceUri)
            withContext(Dispatchers.IO) { writeVerified(uri, current.sealOriginal()) }
            current.close()
            draft = null
            done = true
            return@action
        }
        val id = checkNotNull(walletId)
        val bytes = store.capture(id)
        try {
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            savedFile = withContext(Dispatchers.IO) {
                val sealed = current.seal(bytes)
                check(!WalletSessionLock.isLocked())
                writeVerified(uri, sealed)
                SavedFile(uri, MessageDigest.getInstance("SHA-256").digest(sealed), hash)
            }
            retrySave = true
            finishSave(id, current)
        } finally { bytes.fill(0) }
    }

    private fun writeVerified(uri: Uri, bytes: ByteArray) {
        WalletFileDocuments.writeVerified(bytes,
            { context.contentResolver.openOutputStream(uri, "wt") }, { context.contentResolver.openInputStream(uri) })
    }

    fun retry() = action(R.string.file_backup_write_error) {
        val saved = checkNotNull(savedFile)
        try {
            withContext(Dispatchers.IO) {
                val bytes = WalletFileDocuments.read(checkNotNull(context.contentResolver.openInputStream(saved.uri)))
                check(MessageDigest.isEqual(saved.fileHash, MessageDigest.getInstance("SHA-256").digest(bytes)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            savedFile = null
            retrySave = false
            throw failure
        }
        finishSave(checkNotNull(walletId), checkNotNull(draft))
    }

    private suspend fun finishSave(id: Long, current: WalletBackupFile.Draft) {
        val hash = checkNotNull(savedFile).walletHash
        var verifyingWallet = false
        try {
            pendingPassword?.let { password ->
                withContext(Dispatchers.IO) { store.savePassphrase(current.salt, password) }
            }
            verifyingWallet = true
            store.markVerified(id, hash)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            if (verifyingWallet) {
                // The wallet may have gained a signer while the document picker was open.
                savedFile = null
                retrySave = false
                message = R.string.file_backup_update_error
            } else message = R.string.file_backup_keystore_error
            return
        }
        pendingPassword?.fill(0.toChar())
        pendingPassword = null
        current.close()
        draft = null
        savedFile = null
        done = true
        retrySave = false
    }

    fun finish() {
        if (busy) return
        if (exporting && onboarding || !exporting && done && !editingFile) {
            action(R.string.file_backup_update_error, allowDone = true) {
                if (interactor.getPinHealth() == PinHealth.ABSENT) router.openCreatePincode() else router.openMain()
            }
        } else router.back()
    }

    fun cancelScan() { if (scanning) job?.cancel() }

    private fun withInput(input: CharArray, @StringRes error: Int, block: suspend () -> Unit) {
        if (busy || done) { input.fill('\u0000'); return }
        action(error) { try { block() } finally { input.fill('\u0000'); inputGeneration++ } }
    }

    private fun action(@StringRes error: Int, allowDone: Boolean = false, block: suspend () -> Unit) {
        if (busy || done && !allowDone) return
        busy = true
        message = null
        job = viewModelScope.launch {
            try { block() }
            catch (_: TimeoutCancellationException) { message = error }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = error }
            finally { busy = false; scanning = false }
        }
    }

    private fun discard() {
        job?.cancel()
        draft?.let { synchronized(it) { it.close() } }
        draft = if (exporting && !done) WalletBackupFile.create() else null
        pendingPassword?.fill('\u0000')
        pendingPassword = null
        savedFile = null
        file = null
        sourceUri = null
        retrySave = false
        hasPassphrase = false
        fileChosen = false
        savedPassphraseAvailable = false
        editingFile = false
        addingSpare = false
        keyCount = 0
        inputGeneration++
    }

    override fun onCleared() {
        discard()
        draft?.close()
        super.onCleared()
    }
}
