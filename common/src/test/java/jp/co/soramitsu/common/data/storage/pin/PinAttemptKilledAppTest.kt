package jp.co.soramitsu.common.data.storage.pin

import java.security.SecureRandom
import jp.co.soramitsu.common.data.storage.PreferencesImpl
import jp.co.soramitsu.common.data.storage.encrypt.EncryptedPreferences
import jp.co.soramitsu.common.data.storage.encrypt.WalletMasterKeyAttestation
import jp.co.soramitsu.common.data.storage.envelope.FakeKeyringDeviceFactor
import jp.co.soramitsu.common.data.storage.envelope.TEST_KDF
import jp.co.soramitsu.common.data.storage.envelope.WalletPinAuthority
import jp.co.soramitsu.common.data.storage.envelope.WalletSecretKeyring
import jp.co.soramitsu.common.data.storage.envelope.WalletSecretSealer
import jp.co.soramitsu.testshared.CrashableSharedPreferences
import jp.co.soramitsu.testshared.HashMapEncryptedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Someone who holds the phone kills the app at the best moment for them; the wrong-PIN count must not notice. */
class PinAttemptKilledAppTest {

    private val encryptedPreferences = HashMapEncryptedPreferences().apply {
        putEncryptedString(WalletMasterKeyAttestation.PIN_CODE_KEY, PIN)
    }
    private var sinceBoot = 1_000_000L
    private val clock = PinAttemptClock(wallClock = { 1_800_000_000_000L }, sinceBoot = { sinceBoot })

    private fun authenticator(storage: CrashableSharedPreferences, secrets: EncryptedPreferences = encryptedPreferences): WalletEmergencyAuthenticator {
        val keyringPreferences = InMemoryPreferences()
        val keyring = WalletSecretKeyring(keyringPreferences, FakeKeyringDeviceFactor(), SecureRandom(), TEST_KDF)
        val sealer = WalletSecretSealer(keyringPreferences, keyring, SecureRandom(), compiledSwitch = false)
        return WalletEmergencyAuthenticator(PreferencesImpl(storage), WalletPinAuthority(secrets, keyring, sealer), clock)
    }

    private fun Map<String, Any?>.count() = this[FAILED_ATTEMPTS] as? Int ?: 0

    @Test
    fun `killing the app after each wrong PIN gives no more guesses`() {
        var storage = CrashableSharedPreferences()
        val answers = (1..6).map {
            authenticator(storage).authenticate("000000").also { storage = storage.killed() }
        }
        assertEquals(
            List(4) { WalletEmergencyAuthentication.WrongPin } + List(2) { WalletEmergencyAuthentication.Locked(30_000) },
            answers
        )
    }

    @Test
    fun `a wrong PIN is already counted in the file when the PIN is compared`() {
        var storage = CrashableSharedPreferences()
        val filesAtTheCheck = mutableListOf<Map<String, Any?>>()
        val observed = object : EncryptedPreferences by encryptedPreferences {
            override fun getDecryptedString(field: String): String? {
                filesAtTheCheck += storage.possibleFiles()
                return encryptedPreferences.getDecryptedString(field)
            }
        }
        for (guess in 1..4) {
            filesAtTheCheck.clear()
            authenticator(storage, observed).authenticate("000000")
            assertTrue("guess $guess: $filesAtTheCheck", filesAtTheCheck.isNotEmpty() && filesAtTheCheck.all { it.count() == guess })
            storage = storage.killed()
        }
    }

    @Test
    fun `whatever a kill leaves in the file, the delay that a wrong PIN earned still runs`() {
        val storage = CrashableSharedPreferences()
        val authenticator = authenticator(storage)
        val left = mutableListOf<Pair<Int, Map<String, Any?>>>()
        for (guess in 1..8) {
            val answer = authenticator.authenticate("000000")
            left += storage.possibleFiles().map { guess to it }
            if (answer is WalletEmergencyAuthentication.Locked) sinceBoot += answer.remainingMillis
        }
        sinceBoot = 1_000_000L
        for ((guess, file) in left) {
            assertTrue("$guess: $file", file.count() >= guess)
            if (guess >= 5) assertTrue("$guess: $file", START_SINCE_BOOT in file && START_WALL_CLOCK in file)
        }
    }

    @Test
    fun `no PIN is compared when its attempt cannot be written`() {
        val storage = CrashableSharedPreferences().apply { storageFull = true }
        val compared = mutableListOf<String>()
        val observed = object : EncryptedPreferences by encryptedPreferences {
            override fun getDecryptedString(field: String): String? {
                compared += field
                return encryptedPreferences.getDecryptedString(field)
            }
        }
        repeat(3) {
            assertThrows(PinAttemptNotStoredException::class.java) { authenticator(storage, observed).authenticate(PIN) }
        }
        assertEquals(emptyList<String>(), compared)
        storage.storageFull = false
        assertEquals(WalletEmergencyAuthentication.Authenticated, authenticator(storage, observed).authenticate(PIN))
    }

    @Test
    fun `trying again on a full phone never adds up to a delay and gives no free guess either`() {
        val storage = CrashableSharedPreferences()
        for (wrong in 0..6) {
            storage.storageFull = true
            repeat(12) {
                assertThrows(PinAttemptNotStoredException::class.java) { authenticator(storage).authenticate(PIN) }
                assertEquals(wrong, storage.values.count())
            }
            storage.storageFull = false
            val expected = when (wrong) {
                in 0..3 -> WalletEmergencyAuthentication.WrongPin
                4 -> WalletEmergencyAuthentication.Locked(30_000)
                5 -> WalletEmergencyAuthentication.Locked(60_000)
                else -> WalletEmergencyAuthentication.Locked(120_000)
            }
            assertEquals("after $wrong wrong PINs", expected, authenticator(storage).authenticate("000000"))
            sinceBoot += (expected as? WalletEmergencyAuthentication.Locked)?.remainingMillis ?: 0L
        }
        assertEquals(WalletEmergencyAuthentication.Authenticated, authenticator(storage).authenticate(PIN))
        assertEquals(0, storage.values.count())
    }

    private companion object {
        const val PIN = "135790"
        const val FAILED_ATTEMPTS = "prefs_pin_failed_attempts"
        const val START_SINCE_BOOT = "prefs_pin_delay_start_since_boot_ms"
        const val START_WALL_CLOCK = "prefs_pin_delay_start_wall_clock_ms"
    }
}
