package jp.co.soramitsu.account.impl.data.biometric

import android.app.Application
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Security
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import jp.co.soramitsu.account.impl.data.biometric.BiometricPinVault.UnlockCipher
import jp.co.soramitsu.common.data.storage.PreferencesImpl
import jp.co.soramitsu.testshared.CrashableSharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The vault over an in-memory Android Keystore and preferences that may lose their last writes. A kill is tried after
 * every single change to either, with everything the preference file may then hold.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class KeystoreBiometricPinVaultTest {

    private var storage = CrashableSharedPreferences()

    /** What a kill at one moment leaves: a preference file and the phone's keys. */
    private class Moment(val file: Map<String, Any?>, val keys: Map<String, KeyPair>)

    @Before
    fun setUp() {
        FakeAndroidKeyStore.pairs.clear()
        Security.addProvider(FakeAndroidKeyStore)
    }

    @After
    fun tearDown() {
        FakeAndroidKeyStore.onChange = {}
        Security.removeProvider(FakeAndroidKeyStore.name)
    }

    private fun vault() = KeystoreBiometricPinVault(PreferencesImpl(storage))

    private fun everyMomentOf(action: () -> Unit): List<Moment> {
        val moments = mutableListOf<Moment>()
        val record = { storage.possibleFiles().forEach { moments += Moment(it, FakeAndroidKeyStore.pairs.toMap()) } }
        record()
        storage.onChange = record
        FakeAndroidKeyStore.onChange = record
        action()
        storage.onChange = null
        FakeAndroidKeyStore.onChange = {}
        return moments
    }

    private fun restartAt(moment: Moment): KeystoreBiometricPinVault {
        storage = CrashableSharedPreferences(moment.file)
        FakeAndroidKeyStore.pairs.clear()
        FakeAndroidKeyStore.pairs.putAll(moment.keys)
        return vault()
    }

    /** The PIN the vault opens after a prompt, or null when it refuses to unlock at all. */
    private fun KeystoreBiometricPinVault.open(): String? = when (val prepared = prepareUnlock()) {
        is UnlockCipher.Ready -> decryptPin(prepared.cipher) ?: "a key that does not open the sealed PIN"
        UnlockCipher.Invalidated, UnlockCipher.Unavailable -> null
    }

    @Test
    fun `a kill while a PIN is sealed again leaves a vault that opens or asks again`() {
        vault().enroll("111111")
        val opened = everyMomentOf { vault().enroll("222222") }.map { restartAt(it).open() }
        assertTrue("$opened", opened.all { it == null || it == "111111" || it == "222222" })
        assertEquals("222222", opened.last())
    }

    @Test
    fun `writes the full storage refuses never leave a sealed PIN with another key`() {
        val seal: (String) -> Unit = { pin -> runCatching { vault().enroll(pin) } }
        val refusals = listOf({ seal("222222") }, { vault().clear() }, { seal("222222"); vault().clear() })
        for ((earlier, refused) in listOf(1, 2).flatMap { count -> refusals.map { count to it } }) {
            storage = CrashableSharedPreferences()
            FakeAndroidKeyStore.pairs.clear()
            repeat(earlier) { seal("111111") }
            val moments = everyMomentOf {
                storage.storageFull = true
                repeat(2) { refused() }
                storage.storageFull = false
                seal("333333")
            }
            val opened = moments.map { restartAt(it).open() }
            assertTrue("$opened", opened.all { it == null || it == "111111" || it == "333333" })
            assertEquals("333333", opened.last())
            assertEquals(1, FakeAndroidKeyStore.pairs.size)
        }
    }

    @Test
    fun `keys the phone deleted count as a biometric change, not as a vault that never was`() {
        vault().enroll("111111")
        // Removing the phone's screen lock deletes every key that needs a biometric.
        FakeAndroidKeyStore.pairs.clear()
        assertTrue("The sealed PIN still says that biometrics were set up", vault().isEnrolled())
        for (moment in everyMomentOf { assertEquals(UnlockCipher.Invalidated, vault().prepareUnlock()) }) {
            val restarted = restartAt(moment)
            assertTrue("${moment.file}", restarted.isEnrolled() || restarted.wasInvalidated())
            assertNull(restarted.open())
            assertTrue("${moment.file}", restarted.wasInvalidated())
        }
    }

    @Test
    fun `clearing leaves nothing that a biometric opens`() {
        vault().enroll("111111")
        val moments = everyMomentOf { vault().clear() }
        val opened = moments.map { restartAt(it).open() }
        assertTrue("$opened", opened.all { it == null || it == "111111" })
        val cleared = restartAt(moments.last())
        assertFalse(cleared.isEnrolled())
        assertFalse(cleared.wasInvalidated())
        assertEquals(UnlockCipher.Unavailable, cleared.prepareUnlock())
        assertEquals(emptySet<String>(), FakeAndroidKeyStore.pairs.keys)
    }

    @Test
    fun `a new seal accepts the changed biometrics and keeps one key`() {
        vault().enroll("111111")
        FakeAndroidKeyStore.pairs.clear()
        vault().prepareUnlock()
        assertTrue(vault().wasInvalidated())
        repeat(3) { round ->
            vault().enroll("33333$round")
            assertFalse(vault().wasInvalidated())
            assertEquals("33333$round", vault().open())
            assertEquals(1, FakeAndroidKeyStore.pairs.size)
        }
    }

    @Test
    fun `a PIN sealed by an earlier release still opens and can be replaced`() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        FakeAndroidKeyStore.pairs["fearless_biometric_pin_v1"] = pair
        val oaep = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT)
        val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").apply { init(Cipher.ENCRYPT_MODE, pair.public, oaep) }
        val sealed = Base64.getEncoder().encodeToString(cipher.doFinal("444444".toByteArray()))
        storage = CrashableSharedPreferences(mapOf("biometric_pin_vault_v1" to sealed))
        assertEquals("444444", vault().open())
        vault().enroll("555555")
        assertEquals("555555", vault().open())
        assertEquals(1, FakeAndroidKeyStore.pairs.size)
    }
}
