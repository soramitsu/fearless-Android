package jp.co.soramitsu.account.impl.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.AddAccountPayload
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.account.impl.data.mappers.mapMetaAccountLocalToMetaAccount
import jp.co.soramitsu.account.impl.domain.LegacyNetworkAccountUpgrade
import jp.co.soramitsu.account.impl.domain.account.details.offlineNexusAccount
import jp.co.soramitsu.backup.file.WalletBackupFile
import jp.co.soramitsu.common.data.storage.PreferencesImpl
import jp.co.soramitsu.common.data.storage.encrypt.EncryptedPreferencesImpl
import jp.co.soramitsu.common.data.storage.encrypt.EncryptionUtil
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.data.secrets.v2.SecretStoreV2
import jp.co.soramitsu.common.data.secrets.v3.EthereumSecretStore
import jp.co.soramitsu.common.data.secrets.v3.EthereumSecrets
import jp.co.soramitsu.common.data.secrets.v3.SubstrateSecretStore
import jp.co.soramitsu.common.data.secrets.v3.SubstrateSecrets
import jp.co.soramitsu.common.data.secrets.v3.TonSecretStore
import jp.co.soramitsu.common.data.secrets.v3.TonSecrets
import jp.co.soramitsu.common.data.storage.encrypt.WalletSecretAccessGuard
import jp.co.soramitsu.common.data.storage.encrypt.WalletSecretMutationJournalStore
import jp.co.soramitsu.common.model.UniversalWalletDerivationPaths
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.DEFAULT_DERIVATION_PATH
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.common.utils.SolanaSigner
import jp.co.soramitsu.common.utils.TonKeyDerivation
import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.coredb.AppDatabase
import jp.co.soramitsu.coredb.dao.MetaAccountDao
import jp.co.soramitsu.fearless_utils.encrypt.junction.BIP32JunctionDecoder
import jp.co.soramitsu.fearless_utils.encrypt.mnemonic.MnemonicCreator
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.runtime.multiNetwork.chain.mapChainToChainLocal
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.testshared.HashMapEncryptedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ton.api.pk.PrivateKeyEd25519
import java.lang.reflect.Proxy

/**
 * Uses production import, native SR25519, Room, secret validation and account
 * provisioning. Only encrypted-preference IO and the repository facade are
 * test doubles; no public key or address is supplied to the restore path.
 */
@RunWith(AndroidJUnit4::class)
class UniversalWalletMnemonicRestoreDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val chains = listOf(
        chain("polkadot"),
        chain("ethereum", Ecosystem.Ethereum),
        chain("-239", Ecosystem.Ton),
        chain(UniversalWalletRegistry.bitcoinTestnet.id).copy(isTestNet = true),
        chain(UniversalWalletRegistry.bitcoinMainnet.id),
        chain(UniversalWalletRegistry.solanaMainnet.id),
        chain(UniversalWalletRegistry.taira.id).copy(isTestNet = true),
        chain(UniversalWalletRegistry.nexus.id)
    ).associateBy(Chain::id)

    @Test
    fun twelveWordsRestoreSharedAddressesFromEmptyStorage() = runBlocking {
        assertFreshRestores("import12")
    }

    @Test
    fun twentyFourWordsRestoreSharedAddressesFromEmptyStorage() = runBlocking {
        assertFreshRestores("default24")
    }

    @Test
    fun encryptedFileRestoresAllWalletAddressesWithEitherNfcKeyOrPassphrase() = runBlocking {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val vector = assets.open("universal-wallet-v2-vectors.json").bufferedReader().use { reader ->
            JsonParser.parseReader(reader).asJsonObject.getAsJsonArray("vectors")
                .single { it.asJsonObject["id"].asString == "default24" }.asJsonObject
        }
        WalletSessionLock.unlock()
        try {
            restore(vector, "Public encrypted-backup fixture", testFile = true)
        } finally {
            WalletSessionLock.lock()
        }
        Unit
    }

    private suspend fun assertFreshRestores(vectorId: String) {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val vector = assets.open("universal-wallet-v2-vectors.json").bufferedReader().use { reader ->
            JsonParser.parseReader(reader).asJsonObject.getAsJsonArray("vectors")
                .single { it.asJsonObject["id"].asString == vectorId }.asJsonObject
        }
        // Separate storage stacks prove phrase-only recovery, independent of
        // wallet IDs, names, previous public accounts or cached addresses.
        val first = restore(vector, "Original $vectorId")
        val replacement = restore(vector, "Replacement $vectorId")
        assertEquals(first, replacement)
    }

    private suspend fun restore(vector: JsonObject, name: String, testFile: Boolean = false): Map<String, String> {
        val preferences = HashMapEncryptedPreferences()
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = database.metaAccountDao()
            database.chainDao().update(emptyList(), chains.values.map(::mapChainToChainLocal))
            assertTrue(dao.getMetaAccounts().isEmpty())
            val coordinator = WalletSecretMutationCoordinator(
                database, dao, WalletSecretMutationJournalStore(preferences), preferences
            )
            val id = SubstrateOrEvmAccountRepository(dao, coordinator).create(
                AddAccountPayload.SubstrateOrEvm(
                    accountName = name,
                    mnemonic = vector["mnemonic"].asString,
                    encryptionType = CryptoType.SR25519,
                    substrateDerivationPath = UniversalWalletDerivationPaths.SUBSTRATE_ROOT,
                    ethereumDerivationPath = BIP32JunctionDecoder.DEFAULT_DERIVATION_PATH,
                    googleBackupAddress = null,
                    isBackedUp = !testFile
                )
            )
            val root = requireNotNull(dao.getMetaAccount(id))
            val substrate = requireNotNull(
                SubstrateSecretStore(preferences).get(
                    id, root.substratePublicKey, root.substrateCryptoType, root.substrateAccountId
                )
            )
            val ethereum = requireNotNull(
                EthereumSecretStore(preferences).get(id, root.ethereumPublicKey, root.ethereumAddress)
            )
            val entropy = MnemonicCreator.fromWords(vector["mnemonic"].asString).entropy
            assertArrayEquals(entropy, substrate[SubstrateSecrets.Entropy])
            assertArrayEquals(entropy, ethereum[EthereumSecrets.Entropy])
            assertFalse(preferences.hasKey(WalletSecretMutationJournalStore.JOURNAL_KEY))

            val repository = Proxy.newProxyInstance(
                AccountRepository::class.java.classLoader, arrayOf(AccountRepository::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "allMetaAccounts" -> dao.getJoinedMetaAccountsInfo()
                        .map { mapMetaAccountLocalToMetaAccount(chains, it) }
                    "getMetaAccount" -> readWallet(dao, args[0] as Long)
                    "isWalletRecoveryRequired" -> false
                    "updateMetaAccountBackedUp" -> runBlocking { dao.updateBackedUp(args[0] as Long) }
                    "getChainAccountSecrets" -> null // The four universal rows derive from the captured phrase.
                    "getEthereumSecrets" -> EthereumSecretStore(preferences).get(id, root.ethereumPublicKey, root.ethereumAddress)
                    "getTonSecrets" -> TonSecretStore(preferences).get(id, readWallet(dao, id).tonPublicKey)
                    "getSubstrateSecrets" -> SubstrateSecretStore(preferences).get(
                        id, root.substratePublicKey, root.substrateCryptoType, root.substrateAccountId
                    )
                    else -> error("Unexpected restore repository call: ${method.name}")
                }
            } as AccountRepository
            val upgrade = LegacyNetworkAccountUpgrade(repository, dao, coordinator) { chains.keys }
            upgrade.upgrade()
            val restored = readWallet(dao, id)
            val tonSecrets = requireNotNull(TonSecretStore(preferences).get(id, restored.tonPublicKey))
            assertTrue(
                TonKeyDerivation.matchesUniversalMnemonicKeypair(
                    vector["mnemonic"].asString, tonSecrets[TonSecrets.PrivateKey], tonSecrets[TonSecrets.PublicKey]
                )
            )
            val signingKey = KeyPairRepository(
                SecretStoreV2(preferences), EthereumSecretStore(preferences), SubstrateSecretStore(preferences),
                TonSecretStore(preferences), repository, WalletSecretAccessGuard(preferences)
            ).getKeypairFor(chains.getValue("-239"), requireNotNull(restored.tonPublicKey))
            assertArrayEquals(restored.tonPublicKey, signingKey.publicKey)
            val challenge = "offline restored TON signing regression".encodeToByteArray()
            val signer = PrivateKeyEd25519(signingKey.privateKey)
            assertTrue(SolanaSigner.verifyMessage(signingKey.publicKey, challenge, signer.sign(challenge)))
            val addresses = assertAddresses(restored, vector.getAsJsonObject("expected"))
            if (testFile) {
                val source = AndroidFileWalletStore(repository, dao, preferences, coordinator)
                val material = source.capture(id)
                try {
                    val password = "deterministic fixture password".toCharArray()
                    val keys = listOf(ByteArray(32) { 7 }, ByteArray(32) { 9 })
                    val file = WalletBackupFile.create().use { draft ->
                        keys.forEachIndexed { index, key -> draft.addKey(byteArrayOf(index.toByte()), key) }
                        draft.addPassphrase(password)
                        WalletBackupFile.parse(draft.seal(material))
                    }
                    assertFalse(readWallet(dao, id).isBackedUp)
                    assertTrue(runCatching { source.markVerified(id, ByteArray(32)) }.isFailure)
                    assertFalse(readWallet(dao, id).isBackedUp)
                    val shared = context.getSharedPreferences("encrypted_file_password_test", Context.MODE_PRIVATE)
                    fun phoneStore() = AndroidFileWalletStore(repository, dao,
                        EncryptedPreferencesImpl(PreferencesImpl(shared), EncryptionUtil(context)), coordinator)
                    phoneStore().savePassphrase(file.salt, password)
                    try {
                        assertTrue(shared.all.values.all { it != String(password) })
                        val saved = phoneStore().readPassphrase(file.salt)
                        try { assertTrue(password.contentEquals(saved)) } finally { saved.fill(0.toChar()) }
                        assertTrue(runCatching { phoneStore().readPassphrase(ByteArray(32)) }.isFailure)
                    } finally { shared.edit().clear().commit() }
                    source.markVerified(id, java.security.MessageDigest.getInstance("SHA-256").digest(material))
                    assertTrue(readWallet(dao, id).isBackedUp)
                    keys.forEachIndexed { index, key ->
                        val plain = file.unlockKey(byteArrayOf(index.toByte()), key)
                        try { assertArrayEquals(material, plain) } finally { plain.fill(0) }
                    }
                    val receiverPreferences = HashMapEncryptedPreferences()
                    val receiver = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
                    try {
                        receiver.chainDao().update(emptyList(), chains.values.map(::mapChainToChainLocal))
                        val targetDao = receiver.metaAccountDao()
                        val installer = WalletSecretMutationCoordinator(receiver, targetDao,
                            WalletSecretMutationJournalStore(receiverPreferences), receiverPreferences)
                        val target = AndroidFileWalletStore(repository, targetDao, receiverPreferences, installer)
                        val recovered = file.unlockPassphrase(password)
                        try {
                            val newId = target.restoreWithStatus(recovered, hasOffDeviceCopy = true).walletId
                            val copy = readWallet(targetDao, newId)
                            assertEquals(addresses, assertAddresses(copy, vector.getAsJsonObject("expected")))
                            assertTrue(copy.isBackedUp)
                            assertFalse(receiverPreferences.hasKey(WalletSecretMutationJournalStore.JOURNAL_KEY))
                            assertTrue(runCatching { target.restoreWithStatus(recovered) }.isFailure)
                            assertEquals(1, targetDao.getMetaAccounts().size)
                        } finally { recovered.fill(0) }
                    } finally { receiver.close() }
                } finally { material.fill(0) }
            }
            upgrade.upgrade()
            assertEquals(addresses, assertAddresses(readWallet(dao, id), vector.getAsJsonObject("expected")))
            return addresses
        } finally {
            database.close()
        }
    }

    private fun readWallet(dao: MetaAccountDao, id: Long): MetaAccount =
        mapMetaAccountLocalToMetaAccount(chains, dao.getJoinedMetaAccountsInfo().single { it.metaAccount.id == id })

    private fun assertAddresses(wallet: MetaAccount, expected: JsonObject): Map<String, String> {
        val bitcoinId = UniversalWalletRegistry.bitcoinMainnet.id
        val solanaId = UniversalWalletRegistry.solanaMainnet.id
        val taira = UniversalWalletRegistry.taira
        val nexus = UniversalWalletRegistry.nexus
        val substrate = expected.getAsJsonObject("substrate")
        val iroha = expected.getAsJsonObject("iroha")
        assertEquals(setOf(bitcoinId, UniversalWalletRegistry.bitcoinTestnet.id, solanaId, taira.id, nexus.id), wallet.chainAccounts.keys)
        assertEquals(substrate["publicKeyHex"].asString, wallet.substratePublicKey?.toHexString(false))
        val addresses = chains.mapValues { (_, chain) -> requireNotNull(wallet.address(chain)) }.toMutableMap()
        assertEquals(substrate["polkadotAddress"].asString, addresses["polkadot"])
        // Android presents lowercase EVM hex; the fixture uses EIP-55 casing.
        assertEquals(expected.getAsJsonObject("evm")["address"].asString.lowercase(), addresses["ethereum"])
        assertEquals(
            expected.getAsJsonObject("bitcoin").getAsJsonObject("mainnet")["firstReceiveAddress"].asString,
            addresses[bitcoinId]
        )
        assertEquals(expected.getAsJsonObject("solana")["address"].asString, addresses[solanaId])
        assertEquals(iroha.getAsJsonObject("taira")["i105"].asString, addresses[taira.id])
        val tairaKey = wallet.chainAccounts.getValue(taira.id).publicKey
        assertEquals(iroha.getAsJsonObject("taira")["publicKeyHex"].asString, tairaKey.toHexString(false))

        val offline = requireNotNull(offlineNexusAccount(wallet))
        val projection = requireNotNull(offline.projection)
        assertEquals(iroha.getAsJsonObject("nexus")["i105"].asString, projection.address)
        assertArrayEquals(tairaKey, projection.accountId)
        assertEquals(
            iroha.getAsJsonObject("nexus")["canonicalHex"].asString,
            IrohaAddressCodec.parse(projection.address, nexus.chainDiscriminant).canonicalHex
        )
        assertNotEquals(addresses[taira.id], projection.address)
        assertTrue(offline.isOffline)
        assertTrue(offline.chain.nodes.isEmpty())
        assertTrue(offline.chain.assets.isEmpty())
        assertTrue(taira.enabledByDefault)
        assertFalse(nexus.enabledByDefault)
        assertEquals(projection.address, addresses[nexus.id])

        assertEquals(expected.getAsJsonObject("ton")["addressNonBounceable"].asString, addresses["-239"])
        assertEquals(
            expected.getAsJsonObject("bitcoin").getAsJsonObject("testnet")["firstReceiveAddress"].asString,
            addresses[UniversalWalletRegistry.bitcoinTestnet.id]
        )
        return addresses
    }

    private fun chain(id: String, ecosystem: Ecosystem = Ecosystem.Substrate): Chain = Chain(
        id = id,
        paraId = null,
        rank = null,
        name = id,
        minSupportedVersion = null,
        assets = emptyList(),
        nodes = emptyList(),
        explorers = emptyList(),
        externalApi = null,
        icon = "",
        addressPrefix = 0,
        isEthereumBased = ecosystem == Ecosystem.Ethereum,
        isTestNet = false,
        hasCrowdloans = false,
        parentId = null,
        supportStakingPool = false,
        isEthereumChain = ecosystem == Ecosystem.Ethereum,
        chainlinkProvider = false,
        supportNft = false,
        isUsesAppId = false,
        identityChain = null,
        ecosystem = ecosystem,
        remoteAssetsSource = null
    )
}
