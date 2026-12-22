package jp.co.soramitsu.account.impl.domain

import jp.co.soramitsu.common.data.storage.encrypt.PinHealth
import jp.co.soramitsu.common.data.storage.envelope.PinVerification
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.AddAccountPayload
import jp.co.soramitsu.account.api.domain.model.AndroidUniversalWalletMigrationSnapshotBuilder
import jp.co.soramitsu.account.api.domain.model.LightMetaAccount
import jp.co.soramitsu.backup.BackupService
import jp.co.soramitsu.common.data.storage.InitialValueProducer
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.data.storage.pin.PinAttemptClock
import jp.co.soramitsu.common.data.storage.pin.PinAttemptLimiter
import jp.co.soramitsu.common.interfaces.FileProvider
import jp.co.soramitsu.common.model.UniversalWalletEcosystem
import jp.co.soramitsu.common.model.UniversalWalletMigrationRequiredAction
import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.core.model.Language
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletInteractor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AccountInteractorImplTest {

    private lateinit var accountRepository: AccountRepository
    private lateinit var fileProvider: FileProvider
    private lateinit var backupService: BackupService
    private lateinit var walletInteractor: WalletInteractor
    private lateinit var preferences: Preferences

    private var pinCode: String? = null
    private var pinReads = 0
    private var sinceBoot = 50_000_000L
    private var wallClock = 1_800_000_000_000L
    private val clock = PinAttemptClock(wallClock = { wallClock }, sinceBoot = { sinceBoot })

    @Before
    fun setup() {
        preferences = InMemoryPreferences()

        accountRepository = interfaceProxy { method, args ->
            when (method.name) {
                // The PIN authority's legacy check: an unreadable stored PIN matches nothing.
                "verifyPinCode" -> {
                    pinReads++
                    val typed = args?.firstOrNull() as? String
                    when {
                        PinHealth.assess(true, pinCode) != PinHealth.HEALTHY -> PinVerification.UNREADABLE
                        pinCode == typed -> PinVerification.CORRECT
                        else -> PinVerification.WRONG
                    }
                }
                "savePinCode" -> {
                    pinCode = args?.firstOrNull() as? String
                    Unit
                }

                else -> unexpectedCall(method)
            }
        }

        fileProvider = object : FileProvider {
            override suspend fun getFileInExternalCacheStorage(fileName: String): File = File(EXTERNAL_CACHE, fileName)

            override suspend fun getFileInInternalCacheStorage(fileName: String): File = File(INTERNAL_CACHE, fileName)

            override suspend fun getFileInInternalShareStorage(fileName: String): File = File(INTERNAL_SHARE, fileName)
        }

        backupService = allocateWithoutConstructor(BackupService::class.java)
        walletInteractor = interfaceProxy { method, _ -> unexpectedCall(method) }
    }

    @Test
    fun `isPinCorrect should lock after max failed attempts and unlock after timeout`() {
        runBlocking {
            val interactor = pinInteractor()

            accountRepository.savePinCode("123456")

            repeat(5) {
                assertFalse(interactor.isPinCorrect("000000"))
            }

            assertFalse(interactor.isPinCorrect("123456"))

            passTime(31_000)

            assertTrue(interactor.isPinCorrect("123456"))
        }
    }

    @Test
    fun `isPinCorrect escalates the lock after it expires and ignores wall clock changes`() {
        runBlocking {
            val interactor = pinInteractor()

            accountRepository.savePinCode("123456")
            repeat(5) {
                assertFalse(interactor.isPinCorrect("000000"))
            }

            // Setting the clock a day ahead does not end the 30-second lock.
            wallClock += DAY_MILLIS
            assertFalse(interactor.isPinCorrect("123456"))

            // Once it expires, a single wrong PIN locks again, for a minute.
            passTime(30_000)
            assertFalse(interactor.isPinCorrect("000000"))
            passTime(59_999)
            assertFalse(interactor.isPinCorrect("123456"))

            passTime(1)
            assertTrue(interactor.isPinCorrect("123456"))
        }
    }

    @Test
    fun `savePin should reset lockout state`() {
        runBlocking {
            val interactor = pinInteractor()

            accountRepository.savePinCode("000000")

            repeat(5) {
                interactor.isPinCorrect("111111")
            }
            assertFalse(interactor.isPinCorrect("000000"))

            interactor.savePin("000000")

            assertTrue(interactor.isPinCorrect("000000"))
        }
    }

    @Test
    fun `wrong PINs after a delay ends keep doubling the delay up to five minutes`() = runBlocking {
        val interactor = pinInteractor()
        pinCode = "123456"
        repeat(4) { assertFalse(interactor.isPinCorrect("000000")) }
        assertEquals(0L, interactor.getPinRetryDelayMillis())
        listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L).forEach { delay ->
            assertFalse(interactor.isPinCorrect("000000"))
            assertEquals(delay, interactor.getPinRetryDelayMillis())
            assertFalse("The right PIN waits too", interactor.isPinCorrect("123456"))
            passTime(delay)
            assertEquals(0L, interactor.getPinRetryDelayMillis())
        }
        assertTrue(interactor.isPinCorrect("123456"))
        repeat(4) { assertFalse(interactor.isPinCorrect("000000")) }
        assertEquals("The right PIN cleared the count", 0L, interactor.getPinRetryDelayMillis())
    }

    @Test
    fun `no stored PIN is read while a delay runs`() = runBlocking {
        val interactor = pinInteractor()
        pinCode = "123456"
        repeat(5) { assertFalse(interactor.isPinCorrect("000000")) }
        assertEquals(5, pinReads)
        passTime(29_000)
        repeat(3) { assertFalse(interactor.isPinCorrect("123456")) }
        assertEquals(5, pinReads)
        passTime(1_000)
        assertTrue(interactor.isPinCorrect("123456"))
        assertEquals(6, pinReads)
    }

    @Test
    fun `changing the clock neither ends nor extends a delay`() = runBlocking {
        val interactor = pinInteractor()
        pinCode = "123456"
        repeat(5) { interactor.isPinCorrect("000000") }
        wallClock += 365L * 24 * 60 * 60 * 1_000
        assertFalse(interactor.isPinCorrect("123456"))
        wallClock -= 10L * 365 * 24 * 60 * 60 * 1_000
        assertEquals(30_000L, interactor.getPinRetryDelayMillis())
        sinceBoot += 30_000
        assertTrue(interactor.isPinCorrect("123456"))
    }

    @Test
    fun `a PIN unsealed by a biometric clears the count during a delay`() = runBlocking {
        val interactor = pinInteractor()
        pinCode = "123456"
        repeat(5) { interactor.isPinCorrect("000000") }
        passTime(30_000)
        interactor.isPinCorrect("000000")
        assertEquals(60_000L, interactor.getPinRetryDelayMillis())
        assertTrue(interactor.verifyBiometricVaultPin("123456"))
        assertEquals(0L, interactor.getPinRetryDelayMillis())
        repeat(4) { assertFalse(interactor.isPinCorrect("000000")) }
        assertEquals("After a biometric unlock the next typos are not delayed", 0L, interactor.getPinRetryDelayMillis())
        assertTrue(interactor.isPinCorrect("123456"))
    }

    @Test
    fun `a stale sealed PIN neither unlocks nor counts as a wrong guess`() = runBlocking {
        val interactor = pinInteractor()
        pinCode = "123456"
        repeat(4) { interactor.isPinCorrect("000000") }
        val before = interactor.getPinRetryDelayMillis()
        assertFalse(interactor.verifyBiometricVaultPin("654321"))
        assertEquals(before, interactor.getPinRetryDelayMillis())
        pinCode = null
        assertFalse("An unreadable stored PIN matches nothing", interactor.verifyBiometricVaultPin("123456"))
    }

    @Test
    fun `an unreadable stored PIN is no wrong guess`() = runBlocking {
        val interactor = pinInteractor()
        pinCode = ""
        repeat(10) { assertFalse(interactor.isPinCorrect("000000")) }
        assertEquals(0L, interactor.getPinRetryDelayMillis())
        pinCode = "123456"
        repeat(4) { assertFalse(interactor.isPinCorrect("000000")) }
        assertEquals(0L, interactor.getPinRetryDelayMillis())
    }

    @Test
    fun `the PIN screen shares its count with every other PIN check`() = runBlocking {
        val interactor = pinInteractor()
        // Emergency export and PIN recovery each build their own limiter over the same preferences.
        val elsewhere = PinAttemptLimiter(preferences, clock)
        pinCode = "123456"
        repeat(4) { assertFalse(interactor.isPinCorrect("000000")) }
        assertEquals(30_000L, elsewhere.registerFailure())
        assertFalse(interactor.isPinCorrect("123456"))
        assertEquals(30_000L, interactor.getPinRetryDelayMillis())
        passTime(30_000)
        assertFalse(interactor.isPinCorrect("000000"))
        assertEquals(60_000L, elsewhere.remainingDelayMillis())
        passTime(60_000)
        assertTrue(interactor.isPinCorrect("123456"))
        assertEquals(0L, elsewhere.registerFailure())
    }

    @Test
    fun `empty or malformed stored PIN can never unlock even with matching input`() = runBlocking {
        val interactor = AccountInteractorImpl(
            accountRepository = accountRepository,
            fileProvider = fileProvider,
            preferences = preferences,
            backupService = backupService,
            walletInteractor = walletInteractor
        )
        listOf("", "12345", "abcdef", "１２３４５６").forEach {
            pinCode = it
            assertFalse(interactor.isPinCorrect(it))
        }
    }

    @Test
    fun `backup creation passes the original EVM key without writing through another path`() = runBlocking {
        val payload = AddAccountPayload.SubstrateOrEvm(
            accountName = "Recovered wallet",
            mnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
            encryptionType = CryptoType.ED25519,
            substrateDerivationPath = "",
            ethereumDerivationPath = "",
            googleBackupAddress = "backup-address",
            isBackedUp = true
        )
        val originalKey = "synthetic-key"
        accountRepository = interfaceProxy { method, args ->
            when (method.name) {
                "createAccountFromBackup" -> {
                    assertEquals(payload, args?.get(0))
                    assertEquals(originalKey, args?.get(1))
                    77L
                }
                else -> unexpectedCall(method)
            }
        }
        val interactor = AccountInteractorImpl(
            accountRepository = accountRepository,
            fileProvider = fileProvider,
            preferences = preferences,
            backupService = backupService,
            walletInteractor = walletInteractor
        )

        assertEquals(77L, interactor.createAccountFromBackup(payload, originalKey).getOrThrow())
    }

    @Test
    fun `keystore export file is created in the internal share storage`() = runBlocking {
        val interactor = AccountInteractorImpl(
            accountRepository = accountRepository,
            fileProvider = fileProvider,
            preferences = preferences,
            backupService = backupService,
            walletInteractor = walletInteractor
        )

        val file = interactor.createFileInTempStorageAndRetrieveAsset("5Grwva.json").getOrThrow()

        // Never shared external storage: the password-encrypted keystore JSON
        // is served only from the FileProvider's internal export directory.
        assertEquals(File(INTERNAL_SHARE, "5Grwva.json"), file)
    }

    @Test
    fun `universalWalletMigrationSnapshotFlow maps public light accounts without secret access`() {
        runBlocking {
            val interactor = interactorWithLightAccounts(
                listOf(
                    lightAccount(
                        substrateAccountId = ByteArray(32) { 1 }
                    )
                )
            )

            val snapshot = interactor.universalWalletMigrationSnapshotFlow().first()

            assertEquals(UniversalWalletMigrationRequiredAction.NormalAccess, snapshot.requiredAction())
            assertEquals(listOf(UniversalWalletEcosystem.Substrate.id), snapshot.legacyVaults.map { it.ecosystem })
            assertTrue(snapshot.validationErrors().isEmpty())
        }
    }

    @Test
    fun `universalWalletMigrationSnapshot returns create state for empty install`() {
        runBlocking {
            val interactor = interactorWithLightAccounts(emptyList())

            val snapshot = interactor.universalWalletMigrationSnapshot()

            assertEquals(UniversalWalletMigrationRequiredAction.CreateUniversalWallet, snapshot.requiredAction())
            assertTrue(snapshot.legacyVaults.isEmpty())
            assertTrue(snapshot.validationErrors().isEmpty())
        }
    }

    private fun pinInteractor() = AccountInteractorImpl(
        accountRepository = accountRepository,
        fileProvider = fileProvider,
        preferences = preferences,
        backupService = backupService,
        walletInteractor = walletInteractor,
        pinAttemptClock = clock
    )

    private fun passTime(millis: Long) {
        sinceBoot += millis
        wallClock += millis
    }

    private fun interactorWithLightAccounts(accounts: List<LightMetaAccount>): AccountInteractorImpl {
        accountRepository = interfaceProxy { method, _ ->
            when (method.name) {
                "lightMetaAccountsFlow" -> flowOf(accounts)
                else -> unexpectedCall(method)
            }
        }

        return AccountInteractorImpl(
            accountRepository = accountRepository,
            fileProvider = fileProvider,
            preferences = preferences,
            backupService = backupService,
            walletInteractor = walletInteractor,
            migrationSnapshotBuilder = AndroidUniversalWalletMigrationSnapshotBuilder(
                cutoffAtMillis = CUTOFF_AT,
                clockMillis = { EVALUATED_AT }
            )
        )
    }

    private fun lightAccount(
        substrateAccountId: ByteArray? = null,
        ethereumAddress: ByteArray? = null,
        tonPublicKey: ByteArray? = null,
        name: String = "Wallet"
    ): LightMetaAccount {
        return LightMetaAccount(
            id = 1,
            substratePublicKey = substrateAccountId,
            substrateCryptoType = substrateAccountId?.let { CryptoType.ED25519 },
            substrateAccountId = substrateAccountId,
            ethereumAddress = ethereumAddress,
            ethereumPublicKey = ethereumAddress,
            tonPublicKey = tonPublicKey,
            universalWalletChainAccounts = emptyMap(),
            isSelected = true,
            name = name,
            isBackedUp = true,
            initialized = true
        )
    }

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> interfaceProxy(
        crossinline handler: (Method, Array<out Any?>?) -> Any?
    ): T {
        return Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java)
        ) { _, method, args ->
            when (method.name) {
                "toString" -> "${T::class.java.simpleName}Proxy"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                else -> handler(method, args)
            }
        } as T
    }

    private fun unexpectedCall(method: Method): Nothing {
        throw UnsupportedOperationException("Unexpected method call in test: ${method.name}")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> allocateWithoutConstructor(clazz: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateInstance = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocateInstance.invoke(unsafe, clazz) as T
    }

    private companion object {
        const val CUTOFF_AT = 1_710_000_000_000L
        const val EVALUATED_AT = 1_710_000_000_100L
        const val DAY_MILLIS = 24 * 60 * 60_000L
        const val EXTERNAL_CACHE = "external-cache"
        const val INTERNAL_CACHE = "internal-cache"
        const val INTERNAL_SHARE = "internal-cache/shared_exports"
    }

    private class InMemoryPreferences : Preferences {
        private val data = mutableMapOf<String, Any?>()

        override fun contains(field: String): Boolean = data.containsKey(field)

        override fun putString(field: String, value: String?) {
            data[field] = value
        }

        override fun getString(field: String, defaultValue: String): String {
            return data[field] as? String ?: defaultValue
        }

        override fun getString(field: String): String? {
            return data[field] as? String
        }

        override fun putStringSet(field: String, value: Set<String>?) {
            data[field] = value
        }

        override fun getStringSet(field: String, defaultValue: Set<String>): Set<String> {
            @Suppress("UNCHECKED_CAST")
            return data[field] as? Set<String> ?: defaultValue
        }

        override fun putBoolean(field: String, value: Boolean) {
            data[field] = value
        }

        override fun getBoolean(field: String, defaultValue: Boolean): Boolean {
            return data[field] as? Boolean ?: defaultValue
        }

        override fun putInt(field: String, value: Int) {
            data[field] = value
        }

        override fun getInt(field: String, defaultValue: Int): Int {
            return data[field] as? Int ?: defaultValue
        }

        override fun putLong(field: String, value: Long) {
            data[field] = value
        }

        override fun getLong(field: String, defaultValue: Long): Long {
            return data[field] as? Long ?: defaultValue
        }

        override fun getCurrentLanguage(): Language? = null

        override fun saveCurrentLanguage(languageIsoCode: String) {
            data["selected_language"] = languageIsoCode
        }

        override fun removeField(field: String) {
            data.remove(field)
        }

        override fun replaceStringsDurably(
            valuesToPut: Map<String, String>,
            keysToRemove: Set<String>
        ): Boolean {
            require(valuesToPut.keys.intersect(keysToRemove).isEmpty())
            data.putAll(valuesToPut)
            keysToRemove.forEach { key -> data.remove(key) }
            return true
        }

        override fun replaceValuesDurably(valuesToPut: Map<String, Any>, keysToRemove: Set<String>): Boolean {
            require(valuesToPut.keys.intersect(keysToRemove).isEmpty())
            data.putAll(valuesToPut)
            keysToRemove.forEach { key -> data.remove(key) }
            return true
        }

        override fun stringFlow(
            field: String,
            initialValueProducer: InitialValueProducer<String>?
        ): Flow<String?> = flowOf(getString(field))

        override fun stringSetFlow(
            field: String,
            initialValueProducer: InitialValueProducer<Set<String>>?
        ): Flow<Set<String>> = flowOf(getStringSet(field, emptySet()))

        override fun intFlow(field: String, initialValue: Int): Flow<Int> = flowOf(getInt(field, initialValue))

        override fun booleanFlow(field: String, initialValue: Boolean): Flow<Boolean> = flowOf(getBoolean(field, initialValue))
    }
}
