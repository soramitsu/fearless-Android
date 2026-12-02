package jp.co.soramitsu.account.impl.data.repository

import java.security.MessageDigest
import javax.inject.Inject
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.storage.encrypt.PinHealth
import jp.co.soramitsu.common.data.storage.encrypt.EncryptedPreferences
import jp.co.soramitsu.common.data.storage.encrypt.RestoredChainAccount
import jp.co.soramitsu.common.data.storage.encrypt.WalletCrossStoreMutationMutex
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.coredb.dao.MetaAccountDao
import jp.co.soramitsu.common.data.storage.encrypt.WalletSecretAccessGuard
import jp.co.soramitsu.common.data.storage.encrypt.WalletSecretScope
import jp.co.soramitsu.common.data.storage.envelope.WalletSecretEnvelopes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bouncycastle.util.encoders.Hex

internal class AndroidFileWalletStore @Inject constructor(
    private val accounts: AccountRepository,
    private val dao: MetaAccountDao,
    private val preferences: EncryptedPreferences,
    private val mutations: WalletSecretMutationCoordinator
) {
    suspend fun capture(id: Long): ByteArray = withPortablePlaintextOnIo {
        WalletCrossStoreMutationMutex.instance.withLock { captureLocked(id) }
    }

    suspend fun markVerified(id: Long, expectedMaterialHash: ByteArray) = withContext(Dispatchers.IO) {
        WalletCrossStoreMutationMutex.instance.withLock {
            val now = captureLocked(id)
            try {
                check(MessageDigest.isEqual(expectedMaterialHash, MessageDigest.getInstance("SHA-256").digest(now)))
                accounts.updateMetaAccountBackedUp(id)
            } finally { now.fill(0) }
        }
    }

    suspend fun restore(bytes: ByteArray): Long = withContext(Dispatchers.IO) {
        requireRestoreAccess()
        val wallet = WalletFileMaterial.decode(bytes)
        mutations.verifyFileMaterial(wallet)
        mutations.create(wallet.prototype(), wallet.substrate, wallet.ethereum, wallet.ton, wallet.chains, wallet.chainSecrets,
            requireFileRestoreAccess = ::requireRestoreAccess)
    }

    private suspend fun requireRestoreAccess() {
        if (WalletSessionLock.isLocked()) {
            check(accounts.getPinHealth() == PinHealth.ABSENT && dao.getMetaAccounts().isEmpty())
        }
    }

    fun savePassphrase(salt: ByteArray, value: CharArray) {
        check(!WalletSessionLock.isLocked())
        val key = passphraseKey(salt)
        val encoded = String(value)
        preferences.putEncryptedString(key, encoded)
        check(preferences.getDecryptedString(key) == encoded)
    }

    fun hasSavedPassphrase(salt: ByteArray): Boolean =
        !WalletSessionLock.isLocked() && preferences.hasKey(passphraseKey(salt))

    fun readPassphrase(salt: ByteArray): CharArray {
        check(!WalletSessionLock.isLocked())
        return requireNotNull(preferences.getDecryptedString(passphraseKey(salt))).toCharArray()
    }

    private fun passphraseKey(salt: ByteArray): String = "wallet.file.passphrase." + Hex.toHexString(salt)

    private suspend fun captureLocked(id: Long): ByteArray {
        check(!WalletSessionLock.isLocked() && !accounts.isWalletRecoveryRequired(id))
        val joined = dao.getJoinedMetaAccountInfo(id)
        val account = joined.metaAccount
        val guard = WalletSecretAccessGuard(preferences)
        fun readExact(scope: WalletSecretScope, key: String): String? {
            guard.requireAccess(id, scope, account.substratePublicKey)
            return preferences.getDecryptedString(key)?.let(WalletSecretEnvelopes::open)
        }
        val secrets = mutableMapOf<String, String>()
        val rows = joined.chainAccounts.sortedBy { it.chainId }.map { row ->
            val hexId = Hex.toHexString(row.accountId)
            val secret = readExact(WalletSecretScope.chainAccount(row.accountId), "$id:$hexId:ACCESS_SECRETS")
            if (secret != null) check(secrets.put(hexId, secret)?.let { it == secret } != false)
            RestoredChainAccount(row.chainId, Hex.toHexString(row.publicKey), hexId, row.cryptoType.name, row.name, secret != null)
        }
        if (rows.isNotEmpty()) WalletFileMaterial.verifyNetworks(rows, dao.fileChainNetworks(rows.map { it.chainId }))
        val material = WalletFileMaterial(account.name,
            account.substratePublicKey?.let(Hex::toHexString), account.substrateAccountId?.let(Hex::toHexString),
            account.substrateCryptoType?.name, readExact(WalletSecretScope.Substrate, "$id:SUBSTRATE_SECRETS"),
            account.ethereumPublicKey?.let(Hex::toHexString), account.ethereumAddress?.let(Hex::toHexString),
            readExact(WalletSecretScope.Ethereum, "$id:ETHEREUM_SECRETS"), account.tonPublicKey?.let(Hex::toHexString),
            readExact(WalletSecretScope.Ton, "$id:TON_SECRETS"), rows, secrets)
        val expected = buildSet {
            if (material.substrate != null) add("$id:SUBSTRATE_SECRETS")
            if (material.ethereum != null) add("$id:ETHEREUM_SECRETS")
            if (material.ton != null) add("$id:TON_SECRETS")
            rows.filter { it.hasSecret }.forEach { add(it.secretKey(id)) }
        }
        val inventory = preferences.keysWithPrefixes(setOf("$id:"), 512, 1024, 524288, true)
        check(inventory == expected) { "The file cannot represent all of this wallet's keys" }
        mutations.verifyFileMaterial(material)
        check(!WalletSessionLock.isLocked())
        return material.encode()
    }
}
