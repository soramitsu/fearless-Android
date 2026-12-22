package jp.co.soramitsu.account.impl.presentation.pincode

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.impl.data.biometric.BiometricPinVault
import jp.co.soramitsu.account.impl.domain.AccountInteractorImpl
import jp.co.soramitsu.account.impl.domain.recovery.WalletPinRecovery
import jp.co.soramitsu.account.impl.presentation.AccountRouter
import jp.co.soramitsu.common.data.storage.PreferencesImpl
import jp.co.soramitsu.common.data.storage.encrypt.PinHealth
import jp.co.soramitsu.common.data.storage.envelope.PinVerification
import jp.co.soramitsu.common.data.storage.pin.PinAttemptClock
import jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess
import jp.co.soramitsu.common.navigation.DelayedNavigation
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.vibration.DeviceVibrator
import jp.co.soramitsu.feature_account_impl.R
import jp.co.soramitsu.testshared.CrashableSharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The right PIN on a phone with no free storage: the attempt cannot be counted, so the PIN is not checked, and the user learns why. */
@OptIn(ExperimentalCoroutinesApi::class)
class PinCodeFullStorageViewModelTest {
    @get:Rule val instant = InstantTaskExecutorRule()
    private val storage = CrashableSharedPreferences(mapOf("wallet_1" to "kept", "prefs_pin_failed_attempts" to 2))
    private val repository = mockk<AccountRepository>(relaxed = true) {
        coEvery { getPinHealth() } returns PinHealth.HEALTHY
        coEvery { verifyPinCode(PIN) } returns PinVerification.CORRECT
    }
    private val interactor = AccountInteractorImpl(
        accountRepository = repository,
        fileProvider = mockk(),
        preferences = PreferencesImpl(storage),
        backupService = mockk(),
        walletInteractor = mockk(),
        pinAttemptClock = PinAttemptClock(wallClock = { 1_800_000_000_000L }, sinceBoot = { 50_000_000L })
    )
    private val router = mockk<AccountRouter>(relaxed = true)
    private val vibrator = mockk<DeviceVibrator>(relaxed = true)
    private val resources = mockk<ResourceManager> {
        every { getString(any()) } answers { "text-${firstArg<Int>()}" }
    }
    private val delayed = mockk<DelayedNavigation>()
    private val store = ViewModelStore()

    @Before fun setup() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun cleanup() {
        store.clear()
        WalletViewOnlyAccess.pinResetCompleted()
        Dispatchers.resetMain()
    }

    /** The interactor counts on the IO dispatcher, so its answer arrives in real time. */
    private fun await(what: String, ready: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!ready()) {
            assertTrue("Still waiting: $what", System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    @Test fun rightPinOnAFullPhoneIsExplainedAndOpensTheWalletOnceThereIsRoom() {
        val action = PinCodeAction.Check(delayed, ToolbarConfiguration())
        val model = PinCodeViewModel(interactor, router, vibrator, resources,
            SavedStateHandle(mapOf(PincodeFragment.KEY_PINCODE_ACTION to action)), mockk<WalletPinRecovery>(relaxed = true),
            mockk<BiometricPinVault>(relaxed = true) { every { wasInvalidated() } returns false })
        store.put("pin", model)
        model.startAuth()
        val before = storage.values

        storage.storageFull = true
        repeat(12) {
            val seen = model.errorLiveData.value
            model.pinCodeEntered(PIN)
            await("the answer to attempt $it") { model.errorLiveData.value !== seen || model.recoveryState.value?.error == true }
            assertEquals("The PIN pad stays", PinCodeViewModel.RecoveryState.HIDDEN, model.recoveryState.value)
            assertEquals("text-${R.string.pin_attempt_not_saved}", model.errorLiveData.value!!.peekContent())
            assertEquals("Nothing is changed or removed", before, storage.values)
        }
        assertNull("The PIN is not called wrong", model.matchingPincodeErrorEvent.value)
        assertNull("No delay runs", model.pinRetryDelayEvent.value)
        coVerify(exactly = 0) { repository.verifyPinCode(any()) }
        verify(exactly = 0) { router.openAfterPinCode(any()) }

        storage.storageFull = false
        model.pinCodeEntered(PIN)
        await("the wallet") { runCatching { verify(exactly = 1) { router.openAfterPinCode(delayed) } }.isSuccess }
        assertEquals(mapOf("wallet_1" to "kept"), storage.values)
    }

    private companion object {
        const val PIN = "135790"
    }
}
