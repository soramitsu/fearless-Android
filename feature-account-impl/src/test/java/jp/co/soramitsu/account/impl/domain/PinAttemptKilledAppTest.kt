package jp.co.soramitsu.account.impl.domain

import io.mockk.coEvery
import io.mockk.mockk
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.storage.PreferencesImpl
import jp.co.soramitsu.common.data.storage.encrypt.WalletSecureStorageUnavailableException
import jp.co.soramitsu.common.data.storage.envelope.PinVerification
import jp.co.soramitsu.common.data.storage.pin.PinAttemptClock
import jp.co.soramitsu.testshared.CrashableSharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The PIN screen counts a PIN before it compares it, so neither a kill nor a closed screen gives a free guess. */
class PinAttemptKilledAppTest {

    private val repository = mockk<AccountRepository>()
    private var storage = CrashableSharedPreferences()
    private val clock = PinAttemptClock(wallClock = { 1_800_000_000_000L }, sinceBoot = { 50_000_000L })

    private fun interactor() = AccountInteractorImpl(
        accountRepository = repository,
        fileProvider = mockk(),
        preferences = PreferencesImpl(storage),
        backupService = mockk(),
        walletInteractor = mockk(),
        pinAttemptClock = clock
    )

    private fun count() = storage.possibleFiles().map { it[FAILED_ATTEMPTS] as? Int ?: 0 }

    @Test
    fun `a wrong PIN is already counted in the file when it is compared`() = runBlocking {
        val seen = mutableListOf<List<Int>>()
        coEvery { repository.verifyPinCode(any()) } answers {
            seen += count()
            PinVerification.WRONG
        }
        repeat(8) {
            assertFalse(interactor().isPinCorrect("000000"))
            storage = storage.killed()
        }
        assertEquals("Five guesses, then the delay, whenever the app is killed", listOf(listOf(1), listOf(2), listOf(3), listOf(4), listOf(5)), seen)
        assertEquals(30_000L, interactor().getPinRetryDelayMillis())
    }

    @Test
    fun `closing the screen during the check keeps the guess counted`() = runBlocking {
        repeat(5) {
            val comparing = CompletableDeferred<Unit>()
            coEvery { repository.verifyPinCode(any()) } coAnswers {
                comparing.complete(Unit)
                awaitCancellation()
            }
            val check = async { interactor().isPinCorrect("000000") }
            comparing.await()
            check.cancelAndJoin()
        }
        coEvery { repository.verifyPinCode(any()) } returns PinVerification.CORRECT
        assertFalse(interactor().isPinCorrect("123456"))
        assertEquals(30_000L, interactor().getPinRetryDelayMillis())
    }

    @Test
    fun `an outage of the phone's key storage is no wrong guess`() = runBlocking {
        coEvery { repository.verifyPinCode(any()) } throws WalletSecureStorageUnavailableException("test")
        repeat(10) {
            assertThrows(WalletSecureStorageUnavailableException::class.java) { runBlocking { interactor().isPinCorrect("000000") } }
        }
        assertEquals(0L, interactor().getPinRetryDelayMillis())
        coEvery { repository.verifyPinCode(any()) } returns PinVerification.CORRECT
        assertTrue(interactor().isPinCorrect("123456"))
    }

    private companion object {
        const val FAILED_ATTEMPTS = "prefs_pin_failed_attempts"
    }
}
