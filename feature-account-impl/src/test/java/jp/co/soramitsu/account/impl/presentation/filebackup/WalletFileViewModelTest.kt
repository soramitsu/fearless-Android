package jp.co.soramitsu.account.impl.presentation.filebackup

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.Runs
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.IOException
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.account.impl.data.repository.AndroidFileWalletStore
import jp.co.soramitsu.account.impl.data.repository.WalletFileRestoreResult
import jp.co.soramitsu.account.impl.presentation.AccountRouter
import jp.co.soramitsu.backup.file.WalletBackupFile
import jp.co.soramitsu.backup.file.WalletBackupNfc
import jp.co.soramitsu.common.data.storage.encrypt.PinHealth
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.feature_account_impl.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WalletFileViewModelTest {
    private val store = mockk<AndroidFileWalletStore>(relaxed = true)
    private val interactor = mockk<AccountInteractor>()
    private val router = mockk<AccountRouter>(relaxed = true)
    private val context = mockk<Context>()
    private val resolver = mockk<ContentResolver>()
    private val uri = mockk<Uri>()
    private val remote = mockk<Uri>()
    private val destination = ByteArrayOutputStream()
    private val payload = "sample wallet payload".encodeToByteArray()
    private val password = "test-only passphrase".toCharArray()
    private lateinit var model: WalletFileViewModel

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        WalletSessionLock.unlock()
        every { context.contentResolver } returns resolver
        every { resolver.openOutputStream(uri, "wt") } returns destination
        every { resolver.openInputStream(uri) } answers { destination.toByteArray().inputStream() }
        every { uri.scheme } returns "content"
        every { uri.authority } returns "com.android.providers.downloads.documents"
        every { remote.scheme } returns "content"
        every { remote.authority } returns "cloud.documents"
        every { resolver.openInputStream(remote) } answers { destination.toByteArray().inputStream() }
        coEvery { store.capture(7L) } answers { payload.copyOf() }
        coEvery { interactor.getPinHealth() } returns PinHealth.ABSENT
    }

    @After fun tearDown() {
        model.viewModelScope.cancel()
        WalletSessionLock.lock()
        Dispatchers.resetMain()
    }

    @Test fun failedDeviceSaveRetriesWithoutRewritingTheDocumentOrMarkingEarly() = runBlocking {
        model = WalletFileViewModel(SavedStateHandle(mapOf(WalletFileFragment.WALLET_ID to 7L,
            WalletFileFragment.ONBOARDING to true)), store, interactor, router, context)
        every { store.savePassphrase(any(), any()) } throws IOException("device storage unavailable")
        val typed = password.copyOf()
        model.addPassphrase(typed, remember = true)
        waitForAction()
        assertTrue(typed.all { it == 0.toChar() })
        model.save(uri)
        waitForAction()
        assertTrue(model.awaitingOffDeviceCopy)
        assertFalse(model.retrySave)
        coVerify(exactly = 0) { store.markVerified(any(), any()) }
        verify(exactly = 0) { store.savePassphrase(any(), any()) }
        model.confirmOffDeviceCopy(uri)
        waitForAction()
        assertEquals(R.string.file_backup_copy_on_phone, model.message)
        assertTrue(model.awaitingOffDeviceCopy)
        model.confirmOffDeviceCopy(remote)
        waitForAction()
        assertEquals(R.string.file_backup_keystore_error, model.message)
        assertFalse(model.done)
        assertTrue(model.retrySave)
        coVerify(exactly = 0) { store.markVerified(any(), any()) }
        assertArrayEquals(payload, WalletBackupFile.parse(destination.toByteArray()).unlockPassphrase(password))

        every { store.savePassphrase(any(), any()) } just Runs
        model.retry()
        waitForAction()
        assertTrue(model.done)
        coVerify(exactly = 1) { store.markVerified(7L, any()) }
        verify(exactly = 1) { resolver.openOutputStream(uri, "wt") }
        model.finish()
        verify { router.openCreatePincode() }
    }

    @Test fun replacedFileAfterKeystoreFailureRequiresAnotherExport() = runBlocking {
        model = WalletFileViewModel(SavedStateHandle(mapOf(WalletFileFragment.WALLET_ID to 7L)),
            store, interactor, router, context)
        every { store.savePassphrase(any(), any()) } throws IOException("device storage unavailable")
        model.addPassphrase(password.copyOf(), remember = true)
        waitForAction()
        model.save(uri)
        waitForAction()
        model.confirmOffDeviceCopy(remote)
        waitForAction()
        assertTrue(model.retrySave)
        destination.reset()
        destination.write("replaced document".encodeToByteArray())
        model.retry()
        waitForAction()
        assertFalse(model.done)
        assertFalse(model.retrySave)
        coVerify(exactly = 0) { store.markVerified(any(), any()) }
    }

    @Test fun addingSpareCreatesAnotherUsableFileWithoutImportingTheWallet() = runBlocking {
        val original = WalletBackupFile.create().use {
            it.addPassphrase(password)
            it.seal(payload)
        }
        every { resolver.openInputStream(uri) } answers {
            (if (destination.size() == 0) original else destination.toByteArray()).inputStream()
        }
        model = WalletFileViewModel(SavedStateHandle(), store, interactor, router, context)
        model.readFile(uri)
        waitForAction()
        assertFalse(model.savedPassphraseAvailable)
        model.chooseSpareMode(true)
        model.unlock(password.copyOf())
        waitForAction()
        assertTrue(model.editingFile)
        assertFalse(model.hasNewKey)
        val secret = ByteArray(32) { 17 }
        val id = byteArrayOf(9)
        val activity = mockk<Activity>()
        mockkObject(WalletBackupNfc)
        try {
            coEvery { WalletBackupNfc.enroll(activity, any(), any(), any(), false) } answers {
                WalletBackupNfc.KeyResult(id, secret.copyOf())
            }
            model.scan(activity, charArrayOf())
            waitForAction()
        } finally { unmockkObject(WalletBackupNfc) }
        assertTrue(model.hasNewKey)
        model.save(uri)
        waitForAction()
        assertFalse(model.done)
        verify(exactly = 0) { resolver.openOutputStream(uri, any()) }
        val copy = mockk<Uri>()
        every { resolver.openOutputStream(copy, "wt") } returns destination
        every { resolver.openInputStream(copy) } answers { destination.toByteArray().inputStream() }
        model.save(copy)
        waitForAction()
        assertTrue(model.awaitingOffDeviceCopy)
        model.confirmOffDeviceCopy(remote)
        waitForAction()
        assertTrue(model.done)
        coVerify(exactly = 0) { store.restoreWithStatus(any(), any()) }
        val updated = WalletBackupFile.parse(destination.toByteArray())
        assertArrayEquals(payload, updated.unlockKey(id, secret))
        assertArrayEquals(payload, updated.unlockPassphrase(password))
        model.finish()
        verify { router.back() }
    }

    @Test fun savedPassphraseRestoresThroughWalletStoreAndThenCreatesPin() = runBlocking {
        WalletBackupFile.create().use { it.addPassphrase(password); destination.write(it.seal(payload)) }
        every { store.hasSavedPassphrase(any()) } returns true
        every { store.readPassphrase(any()) } answers { password.copyOf() }
        coEvery { store.restoreWithStatus(any(), any()) } returns WalletFileRestoreResult(7L, listOf("missing-network"))
        model = WalletFileViewModel(SavedStateHandle(), store, interactor, router, context)
        model.readFile(uri)
        waitForAction()
        assertTrue(model.savedPassphraseAvailable)
        model.confirmRestoreLocation(true)
        assertFalse(model.confirmedRestoreCopy)
        model.unlockSaved()
        waitForAction()
        assertTrue(model.done)
        assertEquals(listOf("missing-network"), model.unavailableChainIds)
        coVerify(exactly = 1) { store.restoreWithStatus(any(), false) }
        model.finish()
        verify { router.openCreatePincode() }
    }

    @Test fun restoringFromCloudOnlyMarksAnExplicitlyConfirmedCopy() = runBlocking {
        WalletBackupFile.create().use { it.addPassphrase(password); destination.write(it.seal(payload)) }
        coEvery { store.restoreWithStatus(any(), true) } returns WalletFileRestoreResult(7L, emptyList())
        model = WalletFileViewModel(SavedStateHandle(), store, interactor, router, context)
        model.readFile(remote)
        waitForAction()
        assertTrue(model.mayConfirmRestoreCopy)
        assertFalse(model.confirmedRestoreCopy)
        model.confirmRestoreLocation(true)
        model.unlock(password.copyOf())
        waitForAction()
        assertTrue(model.done)
        coVerify(exactly = 1) { store.restoreWithStatus(any(), true) }
    }

    @Test fun wrongExternalFileCannotFinishAndAnExactExternalCopyCan() = runBlocking {
        model = WalletFileViewModel(SavedStateHandle(mapOf(WalletFileFragment.WALLET_ID to 7L)),
            store, interactor, router, context)
        model.addPassphrase(password.copyOf(), remember = false)
        waitForAction()
        model.save(uri)
        waitForAction()
        val usbBytes = ByteArrayOutputStream()
        every { resolver.openOutputStream(remote, "wt") } returns usbBytes
        every { resolver.openInputStream(remote) } answers { usbBytes.toByteArray().inputStream() }
        model.confirmOffDeviceCopy(remote)
        waitForAction()
        assertTrue(model.awaitingOffDeviceCopy)
        assertEquals(R.string.file_backup_copy_mismatch, model.message)
        model.save(remote)
        waitForAction()
        assertArrayEquals(destination.toByteArray(), usbBytes.toByteArray())
        coVerify(exactly = 0) { store.markVerified(any(), any()) }
        model.confirmOffDeviceCopy(remote)
        waitForAction()
        assertTrue(model.done)
        coVerify(exactly = 1) { store.markVerified(7L, any()) }
    }

    @Test fun authenticatedForeignWalletCannotEnterSpareEnrollment() = runBlocking {
        WalletBackupFile.create().use { it.addPassphrase(password); destination.write(it.seal(payload)) }
        every { store.validateForSpare(any()) } throws IOException("unsupported format")
        model = WalletFileViewModel(SavedStateHandle(), store, interactor, router, context)
        model.readFile(uri)
        waitForAction()
        model.chooseSpareMode(true)
        model.unlock(password.copyOf())
        waitForAction()
        assertFalse(model.editingFile)
        assertFalse(model.hasNewKey)
        assertEquals(R.string.file_backup_unsupported_wallet, model.message)
        verify(exactly = 0) { resolver.openOutputStream(any(), any()) }
    }

    @Test fun setupOnlyWritesPinAfterExplicitEnrollmentAndCanBeCancelled() = runBlocking {
        model = WalletFileViewModel(SavedStateHandle(mapOf(WalletFileFragment.WALLET_ID to 7L)),
            store, interactor, router, context)
        val activity = mockk<Activity>()
        mockkObject(WalletBackupNfc)
        try {
            coEvery { WalletBackupNfc.enroll(activity, any(), any(), any(), false) } throws WalletBackupNfc.PinSetupRequired(6)
            coEvery { WalletBackupNfc.enroll(activity, any(), any(), any(), true) } answers {
                WalletBackupNfc.KeyResult(byteArrayOf(3), ByteArray(32) { 7 })
            }
            model.scan(activity, charArrayOf())
            waitForAction()
            assertEquals(6, model.minimumNewPinLength)
            model.cancelPinSetup()
            assertEquals(null, model.minimumNewPinLength)
            model.scan(activity, charArrayOf())
            waitForAction()
            val newPin = "654321".toCharArray()
            model.scan(activity, newPin, setNewPin = true)
            waitForAction()
            assertTrue(newPin.all { it == 0.toChar() })
            assertEquals(1, model.keyCount)
            assertEquals(null, model.minimumNewPinLength)
            coVerify(exactly = 1) { WalletBackupNfc.enroll(activity, any(), any(), any(), true) }
        } finally { unmockkObject(WalletBackupNfc) }
    }

    private suspend fun waitForAction() = withTimeout(15_000L) {
        while (model.busy) delay(10L)
    }
}
