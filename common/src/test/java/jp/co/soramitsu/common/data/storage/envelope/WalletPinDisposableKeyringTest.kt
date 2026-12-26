package jp.co.soramitsu.common.data.storage.envelope

import jp.co.soramitsu.common.data.storage.encrypt.PinHealth
import jp.co.soramitsu.common.data.storage.encrypt.WalletSecureStorageHealth
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A keyring whose PIN wrap can never open again while no value is sealed holds
 * nothing: the legacy PIN keeps answering and a correct PIN starts a new SK, so
 * there is never a lockout while values are unsealed. Once anything is sealed,
 * only key material (a backup proof) reopens SK. A value the device key cannot
 * read now counts as sealed once SK has begun sealing, so SK is never replaced
 * under a value that reads again when its device key returns.
 */
class WalletPinDisposableKeyringTest {

    @Before
    fun setUp() {
        resetEnvelopeGlobals()
        WalletSecureStorageHealth.resetForTest()
    }

    @After
    fun tearDown() {
        resetEnvelopeGlobals()
        WalletSecureStorageHealth.resetForTest()
    }

    private val secrets = linkedMapOf(
        "7:SUBSTRATE_SECRETS" to SyntheticSecrets.substrateSr25519(1),
        "7:ETHEREUM_SECRETS" to SyntheticSecrets.ethereum(2)
    )

    /** 4.3.1 storage whose first 4.3.2 unlock created the keyring, then died before sealing anything. */
    private fun keyringCreatedNothingSealed(pin: String = PIN): MapSharedPreferences {
        val first = EnvelopeStorageHarness()
        first.putLegacy("pin_code", pin)
        secrets.forEach(first::putLegacy)
        assertEquals(PinVerification.CORRECT, first.authority.verify(pin))
        assertTrue(first.keyring.exists())
        secrets.keys.forEach { assertFalse(WalletSecretEnvelope.isSealed(first.inner(it))) }
        return first.shared
    }

    /** A new process over [shared]: nothing in memory. */
    private fun restart(shared: MapSharedPreferences): EnvelopeStorageHarness {
        resetEnvelopeGlobals()
        WalletSecureStorageHealth.resetForTest()
        return EnvelopeStorageHarness(shared = shared)
    }

    @Test
    fun `a lost or corrupt factor before anything is sealed falls back to the legacy PIN and starts a new SK`(): Unit = runBlocking {
        for (damage in listOf(EnvelopeStorageHarness::loseFactor, EnvelopeStorageHarness::corruptFactor)) {
            val shared = keyringCreatedNothingSealed()
            val harness = restart(shared)
            damage(harness)
            val oldId = checkNotNull(harness.keyring.currentKeyId())
            assertEquals(WalletSecretKeyring.PinWrapState.UNUSABLE, harness.keyring.pinWrapState())

            assertEquals(PinHealth.HEALTHY, harness.authority.health())
            assertFalse(harness.authority.recoveryNeedsKeyMaterial())
            assertEquals(PinVerification.WRONG, harness.authority.verify("000000"))
            assertFalse(WalletSecretSession.isOpen())
            assertEquals(PinVerification.CORRECT, harness.authority.verify(PIN))

            // A new SK under the PIN just proved; the old SK's records stay where they were.
            val newId = checkNotNull(harness.keyring.currentKeyId())
            assertFalse(oldId.contentEquals(newId))
            assertTrue(harness.preferences.contains(WalletSecretKeyring.pinKey(oldId)))
            assertEquals(WalletSecretSession.Origin.NEW_KEYRING, WalletSecretSession.origin())
            assertArrayEquals(newId, WalletSecretSession.keyId())
            assertEquals(WalletSecretKeyring.PinWrapState.USABLE, harness.keyring.pinWrapState())

            // The unlock migration then seals under the new SK and retires the legacy PIN as usual.
            val report = harness.migration.run()
            assertEquals(secrets.size, report.sealed)
            assertTrue(report.legacyPinRetired)
            secrets.forEach { (key, value) -> assertEquals(key, value, WalletSecretEnvelopes.open(checkNotNull(harness.inner(key)))) }
            WalletSecretSession.clear()
            assertEquals(PinVerification.CORRECT, harness.authority.verify(PIN))
        }
    }

    @Test
    fun `emergency access with a disposable keyring checks the legacy PIN and changes nothing`() {
        val harness = restart(keyringCreatedNothingSealed())
        harness.loseFactor()
        val before = harness.shared.values.toMap()

        assertEquals(PinVerification.WRONG to null, harness.authority.verifyForEmergency("000000"))
        assertEquals(PinVerification.CORRECT to null, harness.authority.verifyForEmergency(PIN))
        assertEquals(before, harness.shared.values.toMap())
        assertFalse(WalletSecretSession.isOpen())
    }

    @Test
    fun `a disposable keyring with an unreadable legacy PIN is recovered by a proof without key material`() {
        val harness = restart(keyringCreatedNothingSealed())
        harness.loseFactor()
        harness.putLegacy("pin_code", "12x")
        val oldId = checkNotNull(harness.keyring.currentKeyId())

        assertEquals(PinHealth.UNREADABLE, harness.authority.health())
        assertEquals(PinVerification.UNREADABLE, harness.authority.verify(PIN))
        assertFalse(harness.authority.recoveryNeedsKeyMaterial())

        harness.authority.saveRecovered("246813", harness.authority.captureResetSnapshot(), null, forgotten = false)

        assertFalse(oldId.contentEquals(checkNotNull(harness.keyring.currentKeyId())))
        assertTrue(WalletSecretSession.isOpen())
        WalletSecretSession.clear()
        assertEquals(PinHealth.HEALTHY, harness.authority.health())
        assertEquals(PinVerification.CORRECT, harness.authority.verify("246813"))
    }

    @Test
    fun `a PIN change with a disposable keyring changes the legacy PIN and starts a new SK`() {
        val harness = restart(keyringCreatedNothingSealed())
        harness.loseFactor()
        assertNull(harness.authority.sessionKey())

        harness.authority.save("135791")

        assertEquals(WalletSecretKeyring.PinWrapState.USABLE, harness.keyring.pinWrapState())
        WalletSecretSession.clear()
        assertEquals(PinVerification.WRONG, harness.authority.verify(PIN))
        assertEquals(PinVerification.CORRECT, harness.authority.verify("135791"))
    }

    @Test
    fun `once anything is sealed a lost factor needs key material, and nothing falls back`(): Unit = runBlocking {
        val harness = restart(keyringCreatedNothingSealed())
        assertEquals(PinVerification.CORRECT, harness.authority.verify(PIN))
        // Seal one value only; the legacy PIN is still there.
        harness.storage.putEncryptedString("8:TON_SECRETS", SyntheticSecrets.ton(3))
        assertTrue(WalletSecretEnvelope.isSealed(harness.inner("8:TON_SECRETS")))
        WalletSecretSession.clear()
        harness.loseFactor()

        assertEquals(PinHealth.UNREADABLE, harness.authority.health())
        assertEquals(PinVerification.UNREADABLE, harness.authority.verify(PIN))
        assertEquals(PinVerification.UNREADABLE to null, harness.authority.verifyForEmergency(PIN))
        assertTrue(harness.authority.recoveryNeedsKeyMaterial())
        assertThrows(IllegalStateException::class.java) {
            harness.authority.saveRecovered("246813", harness.authority.captureResetSnapshot(), null, forgotten = false)
        }
        assertThrows(IllegalStateException::class.java) { harness.authority.save("246813") }
    }

    @Test
    fun `sealed values the device key cannot read now keep their SK, and the old PIN opens them when it returns`(): Unit = runBlocking {
        for (allSealed in listOf(true, false)) {
            val first = restart(keyringCreatedNothingSealed())
            assertEquals(PinVerification.CORRECT, first.authority.verify(PIN))
            val sealedKeys = if (allSealed) {
                assertTrue(first.migration.run().legacyPinRetired)
                secrets.keys.toList()
            } else {
                // One value sealed on write; the others and the legacy PIN stay as they were.
                first.storage.putEncryptedString("8:TON_SECRETS", SyntheticSecrets.ton(3))
                listOf("8:TON_SECRETS")
            }
            val expected = sealedKeys.associateWith { WalletSecretEnvelopes.open(checkNotNull(first.inner(it))) }
            sealedKeys.forEach { assertTrue(it, WalletSecretEnvelope.isSealed(first.inner(it))) }
            val sk = checkNotNull(first.keyring.currentKeyId())
            assertTrue(first.keyring.mayHoldSealedValues())

            // A fresh device-key slot: the factor, every sealed value and the legacy PIN stop reading.
            val harness = restart(first.shared)
            harness.hideDeviceLayer()
            assertEquals(WalletSecretKeyring.PinWrapState.UNUSABLE, harness.keyring.pinWrapState())
            assertEquals(PinHealth.UNREADABLE, harness.authority.health())
            assertEquals(PinVerification.UNREADABLE, harness.authority.verify(PIN))
            assertEquals(PinVerification.UNREADABLE to null, harness.authority.verifyForEmergency(PIN))
            assertTrue(harness.authority.recoveryNeedsKeyMaterial())
            val refused = assertThrows(IllegalStateException::class.java) {
                harness.authority.saveRecovered("246813", harness.authority.captureResetSnapshot(), null, forgotten = false)
            }
            assertTrue(refused.message.orEmpty().startsWith("Recovery needs the wallet key"))
            assertThrows(IllegalStateException::class.java) { harness.authority.save("246813") }
            assertArrayEquals(sk, harness.keyring.currentKeyId())
            assertFalse(WalletSecretSession.isOpen())

            // The device key returns: the old PIN opens the same SK, and with it every sealed value.
            harness.restoreDeviceLayer()
            val back = restart(harness.shared)
            assertEquals(PinVerification.CORRECT, back.authority.verify(PIN))
            assertArrayEquals(sk, WalletSecretSession.keyId())
            expected.forEach { (key, value) -> assertEquals(key, value, WalletSecretEnvelopes.open(checkNotNull(back.inner(key)))) }
        }
    }

    @Test
    fun `a keyring that never sealed anything is recovered without key material while nothing reads`(): Unit = runBlocking {
        val harness = restart(keyringCreatedNothingSealed())
        val oldId = checkNotNull(harness.keyring.currentKeyId())
        assertFalse(harness.keyring.mayHoldSealedValues())
        harness.hideDeviceLayer()

        assertEquals(PinHealth.UNREADABLE, harness.authority.health())
        assertFalse(harness.authority.recoveryNeedsKeyMaterial())
        harness.authority.saveRecovered("246813", harness.authority.captureResetSnapshot(), null, forgotten = false)
        assertFalse(oldId.contentEquals(checkNotNull(harness.keyring.currentKeyId())))

        // The device key returns: nothing was sealed under the old SK, so the new SK seals the old values.
        harness.restoreDeviceLayer()
        val back = restart(harness.shared)
        assertEquals(PinVerification.CORRECT, back.authority.verify("246813"))
        val report = back.migration.run()
        assertEquals(secrets.size, report.sealed)
        secrets.forEach { (key, value) -> assertEquals(key, value, WalletSecretEnvelopes.open(checkNotNull(back.inner(key)))) }
    }

    @Test
    fun `a forgotten PIN needs no key material while nothing is sealed, and exactly one PIN answers after any kill`(): Unit = runBlocking {
        for (legacyPin in listOf(true, false)) for (applied in listOf(true, false)) {
            var commit = 1
            while (true) {
                val shared = keyringCreatedNothingSealed()
                if (!legacyPin) shared.values.remove("pin_code")
                val recovering = restart(shared)
                assertEquals(PinHealth.HEALTHY, recovering.authority.health())
                assertFalse(recovering.authority.recoveryNeedsKeyMaterial())
                shared.commitsBeforeDeath = shared.commits + commit - 1
                shared.fatalCommitApplied = applied
                val saved = runCatching {
                    recovering.authority.saveRecovered(CHANGED_PIN, recovering.authority.captureResetSnapshot(), null, forgotten = true)
                }
                val died = shared.dead
                shared.commitsBeforeDeath = null

                val back = restart(shared)
                val step = "legacy $legacyPin, commit $commit, applied $applied"
                val answers = listOf(PIN, CHANGED_PIN).filter { back.authority.verify(it) == PinVerification.CORRECT }
                assertEquals(step, 1, answers.size)
                assertEquals(step, secrets.size, back.migration.run().sealed)
                secrets.forEach { (key, value) -> assertEquals(key, value, WalletSecretEnvelopes.open(checkNotNull(back.inner(key)))) }
                if (!died) {
                    saved.getOrThrow()
                    assertEquals(step, CHANGED_PIN, answers.single())
                    break
                }
                commit++
            }
            assertTrue("$commit", commit > 2)
        }
    }

    @Test
    fun `nothing is sealed any more once the factor is gone, so the PIN keeps opening the wallet`(): Unit = runBlocking {
        val harness = restart(keyringCreatedNothingSealed())
        assertEquals(PinVerification.CORRECT, harness.authority.verify(PIN))
        harness.loseFactor()
        // The session still holds SK, but no PIN could open a value sealed under it.
        harness.storage.putEncryptedString("8:TON_SECRETS", SyntheticSecrets.ton(3))
        assertEquals(0, harness.migration.run().sealed)

        val back = restart(harness.shared)
        assertEquals(PinHealth.HEALTHY, back.authority.health())
        assertEquals(PinVerification.CORRECT, back.authority.verify(PIN))
        assertEquals(secrets.size + 1, back.migration.run().sealed)
        assertEquals(SyntheticSecrets.ton(3), WalletSecretEnvelopes.open(checkNotNull(back.inner("8:TON_SECRETS"))))
    }

    @Test
    fun `a keyring whose every sealed value is gone holds nothing again`() {
        val harness = restart(keyringCreatedNothingSealed())
        assertEquals(PinVerification.CORRECT, harness.authority.verify(PIN))
        harness.storage.putEncryptedString("8:TON_SECRETS", SyntheticSecrets.ton(3))
        assertTrue(harness.keyring.mayHoldSealedValues())
        WalletSecretSession.clear()
        // The only sealed value goes with its wallet; every value left reads and is unsealed.
        harness.shared.values.remove("8:TON_SECRETS")
        harness.loseFactor()

        assertFalse(harness.authority.recoveryNeedsKeyMaterial())
        assertEquals(PinVerification.CORRECT, harness.authority.verify(PIN))
        assertEquals(WalletSecretKeyring.PinWrapState.USABLE, harness.keyring.pinWrapState())
    }

    @Test
    fun `a stored value that is not a string is never taken for a sealed one`() {
        val shared = keyringCreatedNothingSealed()
        shared.values["9:SUBSTRATE_SECRETS"] = 42
        shared.strictTypes = true
        val harness = restart(shared)
        harness.loseFactor()

        assertFalse(harness.authority.recoveryNeedsKeyMaterial())
        assertEquals(PinVerification.CORRECT, harness.authority.verify(PIN))
    }

    @Test
    fun `after a PIN change cut short the next unlock moves the legacy PIN too`() {
        for (applied in listOf(true, false)) {
            var commit = 1
            while (true) {
                val shared = keyringCreatedNothingSealed()
                val changing = restart(shared)
                assertEquals(PinVerification.CORRECT, changing.authority.verify(PIN))
                shared.commitsBeforeDeath = shared.commits + commit - 1
                shared.fatalCommitApplied = applied
                runCatching { changing.authority.save(CHANGED_PIN) }
                val died = shared.dead
                shared.commitsBeforeDeath = null

                val unlocking = restart(shared)
                val step = "commit $commit, applied $applied"
                val current = listOf(PIN, CHANGED_PIN).single { unlocking.authority.verify(it) == PinVerification.CORRECT }
                // The PIN that opened the wallet keeps opening it when the wrap is lost before anything is sealed.
                val after = restart(shared)
                after.loseFactor()
                assertEquals(step, PinHealth.HEALTHY, after.authority.health())
                val other = if (current == PIN) CHANGED_PIN else PIN
                assertEquals(step, PinVerification.WRONG, after.authority.verify(other))
                assertEquals(step, PinVerification.CORRECT, after.authority.verify(current))
                if (!died) break
                commit++
            }
            assertTrue("the change writes the wrap and the legacy PIN", commit > 2)
        }
    }

    @Test
    fun `a PIN change says that it failed only while the old PIN still opens the wallet`() {
        var commit = 1
        while (true) {
            val shared = keyringCreatedNothingSealed()
            val changing = restart(shared)
            assertEquals(PinVerification.CORRECT, changing.authority.verify(PIN))
            shared.failingCommit = shared.commits + commit
            val changed = runCatching { changing.authority.save(CHANGED_PIN) }.isSuccess
            val step = "write $commit failed, changed $changed"
            val written = shared.commits >= checkNotNull(shared.failingCommit)

            val unlocking = restart(MapSharedPreferences(shared.file.toMutableMap()))
            assertEquals(step, PinVerification.WRONG, unlocking.authority.verify(if (changed) PIN else CHANGED_PIN))
            assertEquals(step, PinVerification.CORRECT, unlocking.authority.verify(if (changed) CHANGED_PIN else PIN))
            if (!written) break
            commit++
        }
        assertTrue("the change writes the wrap and the legacy PIN", commit > 2)
    }

    @Test
    fun `a PIN wrap of another SK is unusable, so the legacy PIN still opens the wallet`() {
        val shared = keyringCreatedNothingSealed()
        val harness = restart(shared)
        val current = checkNotNull(harness.keyring.currentKeyId())
        val elsewhere = EnvelopeStorageHarness()
        elsewhere.keyring.create(PIN).close()
        elsewhere.factorValues().forEach { (alias, value) -> shared.values[alias] = value }
        shared.values[WalletSecretKeyring.pinKey(current)] = checkNotNull(elsewhere.keyring.pinRecord())

        assertEquals(WalletSecretKeyring.PinWrapState.UNUSABLE, harness.keyring.pinWrapState())
        assertEquals(PinHealth.HEALTHY, harness.authority.health())
        assertEquals(PinVerification.WRONG, harness.authority.verify("000000"))
        assertEquals(PinVerification.CORRECT, harness.authority.verify(PIN))
        assertEquals(WalletSecretKeyring.PinWrapState.USABLE, harness.keyring.pinWrapState())
    }

    @Test
    fun `a usable wrap is never replaced`() {
        val harness = restart(keyringCreatedNothingSealed())
        val current = checkNotNull(harness.keyring.currentKeyId())
        assertThrows(IllegalStateException::class.java) { harness.keyring.replaceUnusable(PIN, current) }
        assertArrayEquals(current, harness.keyring.currentKeyId())
    }

    private companion object {
        const val PIN = "604917"
        const val CHANGED_PIN = "358204"
    }
}
