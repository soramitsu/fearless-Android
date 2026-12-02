package jp.co.soramitsu.account.impl.data.repository

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.lang.reflect.Proxy
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.backup.file.WalletBackupFile
import jp.co.soramitsu.common.data.secrets.v2.ChainAccountSecretValidator
import jp.co.soramitsu.common.data.secrets.v2.ChainAccountSecrets
import jp.co.soramitsu.common.data.secrets.v2.KeyPairSchema
import jp.co.soramitsu.common.data.secrets.v2.SecretStoreV2
import jp.co.soramitsu.common.data.secrets.v2.requireVerifiedRecovery
import jp.co.soramitsu.common.data.secrets.v3.SubstrateSecrets
import jp.co.soramitsu.common.data.storage.encrypt.PinHealth
import jp.co.soramitsu.common.data.storage.encrypt.RestoredChainAccount
import jp.co.soramitsu.common.data.storage.encrypt.WalletSecretMutationJournalStore
import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.coredb.AppDatabase
import jp.co.soramitsu.coredb.model.chain.ChainLocal
import jp.co.soramitsu.fearless_utils.encrypt.Ed25519Crypto
import jp.co.soramitsu.fearless_utils.encrypt.EncryptionType
import jp.co.soramitsu.fearless_utils.encrypt.keypair.substrate.SubstrateKeypairFactory
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.scale.toHexString
import jp.co.soramitsu.testshared.HashMapEncryptedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WalletFileIndependentChainDeviceTest {
    private val rootSeed = ByteArray(32) { 1 }
    private val childSeed = ByteArray(32) { 2 }
    private val root = SubstrateKeypairFactory.generate(EncryptionType.ED25519, rootSeed, emptyList())
    private val child = SubstrateKeypairFactory.generate(EncryptionType.ED25519, childSeed, emptyList())
    private val encodedChild = ChainAccountSecrets(child, seed = childSeed, derivationPath = "").toHexString()
    private val chainId = "91b171bb158e2d3848fa23a9f1c25182fb8e20313b2c1eb49219da7a70ce90c3"
    private val row = RestoredChainAccount(chainId, child.publicKey.toHexString(), child.publicKey.toHexString(),
        CryptoType.ED25519.name, "Imported chain signer", true)

    // Only fresh-install PIN state is queried during restoration. All persistence uses the real installer.
    private val accounts = Proxy.newProxyInstance(AccountRepository::class.java.classLoader, arrayOf(AccountRepository::class.java)) {
            _, method, _ ->
        if (method.name == "getPinHealth") PinHealth.ABSENT else error("Unexpected read: ${method.name}")
    } as AccountRepository

    @Test fun restoresIndependentSignerAndRejectsAlteredBindingsBeforeAnyWrite() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val preferences = HashMapEncryptedPreferences()
        try {
            val dao = database.metaAccountDao()
            val substrate = catalogRow()
            val ethereum = substrate.copy(id = "ethereum-mainnet", name = "Ethereum", ecosystem = "Ethereum",
                isEthereumBased = true, isEthereumChain = true)
            database.chainDao().updateChains(listOf(substrate, ethereum), emptyList())
            val coordinator = WalletSecretMutationCoordinator(database, dao, WalletSecretMutationJournalStore(preferences), preferences)
            val store = AndroidFileWalletStore(accounts, dao, preferences, coordinator)
            val rootPublic = root.publicKey.toHexString()
            val wrongSeed = ChainAccountSecrets(child, seed = rootSeed, derivationPath = "").toHexString()
            val wrongSigner = ChainAccountSecrets(root, seed = rootSeed, derivationPath = "").toHexString()
            val cases = listOf(
                row.copy(chainId = ethereum.id) to encodedChild,
                row.copy(accountId = rootPublic) to encodedChild,
                row.copy(publicKey = rootPublic) to encodedChild,
                row.copy(cryptoType = CryptoType.SR25519.name) to encodedChild,
                row to wrongSeed,
                row to wrongSigner
            )
            for ((changed, secret) in cases) {
                val plaintext = openFile(changed, secret)
                try {
                    assertTrue("Invalid binding installed", runCatching { store.restore(plaintext) }.isFailure)
                    assertTrue(dao.getMetaAccounts().isEmpty())
                    assertFalse(preferences.hasKeyWithPrefix("1:"))
                    assertFalse(preferences.hasKey(WalletSecretMutationJournalStore.JOURNAL_KEY))
                } finally { plaintext.fill(0) }
            }

            val plaintext = openFile(row, encodedChild)
            val id = try { store.restore(plaintext) } finally { plaintext.fill(0) }
            val restored = dao.getJoinedMetaAccountInfo(id).chainAccounts.single()
            assertEquals(chainId, restored.chainId)
            assertEquals(CryptoType.ED25519, restored.cryptoType)
            assertArrayEquals(child.publicKey, restored.accountId)
            assertArrayEquals(child.publicKey, restored.publicKey)
            val saved = requireNotNull(preferences.getDecryptedString(row.secretKey(id)))
            assertEquals(encodedChild, ChainAccountSecretValidator.validate(saved, restored.accountId,
                restored.publicKey, restored.cryptoType).requireVerifiedRecovery())
            val restoredSigner = requireNotNull(SecretStoreV2(preferences).getChainAccountSecretsWithVerifiedRecovery(
                id, restored.accountId, restored.publicKey, restored.cryptoType))
            assertArrayEquals(childSeed, restoredSigner[ChainAccountSecrets.Seed])
            val message = "offline chain signing test".encodeToByteArray()
            val signature = Ed25519Crypto.sign(restoredSigner[ChainAccountSecrets.Keypair][KeyPairSchema.PrivateKey], message)
            assertTrue(Ed25519Crypto.verify(message, signature, child.publicKey))
            assertFalse(Ed25519Crypto.verify(message, signature, root.publicKey))
            assertFalse(preferences.hasKey(WalletSecretMutationJournalStore.JOURNAL_KEY))
        } finally { database.close() }
    }

    private fun openFile(childRow: RestoredChainAccount, secret: String): ByteArray {
        val material = WalletFileMaterial("Public chain fixture", root.publicKey.toHexString(), root.publicKey.toHexString(),
            CryptoType.ED25519.name, SubstrateSecrets(root, seed = rootSeed).toHexString(),
            null, null, null, null, null, listOf(childRow), mapOf(childRow.accountId to secret)).encode()
        val id = byteArrayOf(3)
        val key = ByteArray(32) { 4 }
        return WalletBackupFile.create().use {
            it.addKey(id, key)
            try { WalletBackupFile.parse(it.seal(material)).unlockKey(id, key) } finally { material.fill(0) }
        }
    }

    private fun catalogRow() = ChainLocal(
        id = chainId, paraId = null, parentId = null, rank = null, name = "Polkadot", minSupportedVersion = null,
        icon = "", externalApi = null, prefix = 0, isEthereumBased = false, isTestNet = false,
        hasCrowdloans = false, supportStakingPool = false, isEthereumChain = false, isChainlinkProvider = false,
        supportNft = false, isUsesAppId = false, identityChain = null, ecosystem = "Substrate",
        androidMinAppVersion = null, remoteAssetsSource = null, tonBridgeUrl = null, xcm = null
    )
}
