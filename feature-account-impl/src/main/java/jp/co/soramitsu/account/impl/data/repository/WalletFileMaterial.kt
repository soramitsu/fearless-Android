package jp.co.soramitsu.account.impl.data.repository

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import jp.co.soramitsu.account.api.domain.UniversalWalletSlot
import jp.co.soramitsu.common.data.secrets.v2.ChainAccountSecretValidator
import jp.co.soramitsu.common.data.secrets.v2.requireVerifiedRecovery
import jp.co.soramitsu.common.data.secrets.v3.EthereumSecrets
import jp.co.soramitsu.common.data.secrets.v3.SubstrateSecrets
import jp.co.soramitsu.common.data.secrets.v3.TonSecrets
import jp.co.soramitsu.common.data.storage.encrypt.RestoredChainAccount
import jp.co.soramitsu.common.data.storage.encrypt.WalletSecretMutationJournalStore.Journal
import jp.co.soramitsu.common.utils.UniversalWalletPassphrase
import jp.co.soramitsu.coredb.dao.FileChainNetwork
import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.coredb.model.chain.OfflineFileChain
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.coredb.model.MetaAccountLocal
import jp.co.soramitsu.fearless_utils.encrypt.mnemonic.MnemonicCreator
import org.bouncycastle.util.encoders.Hex

/** One Android wallet. Local database IDs, the device PIN and other wallets never enter the file. */
internal class WalletFileMaterial(
    val name: String,
    val substratePublic: String?, val substrateAccount: String?, val substrateType: String?, val substrate: String?,
    val ethereumPublic: String?, val ethereumAddress: String?, val ethereum: String?,
    val tonPublic: String?, val ton: String?,
    val chains: List<RestoredChainAccount>, val chainSecrets: Map<String, String>
) {
    fun prototype(hasOffDeviceCopy: Boolean = false) = MetaAccountLocal(
        substratePublicKey = substratePublic?.let(Hex::decode),
        substrateCryptoType = substrateType?.let(CryptoType::valueOf),
        substrateAccountId = substrateAccount?.let(Hex::decode),
        ethereumPublicKey = ethereumPublic?.let(Hex::decode),
        ethereumAddress = ethereumAddress?.let(Hex::decode),
        tonPublicKey = tonPublic?.let(Hex::decode),
        name = name, isSelected = true, position = 0,
        isBackedUp = hasOffDeviceCopy, googleBackupAddress = null, initialized = false
    )

    fun encode(): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeUTF(FORMAT)
            out.writeUTF(name)
            listOf(substratePublic, substrateAccount, substrateType, substrate, ethereumPublic, ethereumAddress, ethereum,
                tonPublic, ton).forEach { out.writeUTF(it.orEmpty()) }
            out.writeInt(chains.size)
            chains.forEach {
                out.writeUTF(it.encode())
                if (it.hasSecret) out.writeUTF(chainSecrets.getValue(it.accountId))
            }
        }
        return buffer.toByteArray().also { require(it.size <= MAX_BYTES) }
    }

    companion object {
        private const val FORMAT = "Fearless.Android.Wallet/1"
        private const val MAX_BYTES = 1024 * 1024

        fun decode(bytes: ByteArray): WalletFileMaterial {
            require(bytes.size in 1..MAX_BYTES)
            return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readUTF() == FORMAT)
                val name = input.readUTF()
                val roots = List(9) { input.readUTF().ifEmpty { null } }
                val count = input.readInt()
                require(count in 0..RestoredChainAccount.MAX_ROWS)
                val secrets = mutableMapOf<String, String>()
                val rows = List(count) {
                    RestoredChainAccount.decode(input.readUTF()).also { row ->
                        if (row.hasSecret) {
                            val secret = input.readUTF()
                            require(secrets.put(row.accountId, secret)?.let { it == secret } != false)
                        }
                    }
                }
                require(input.available() == 0 && rows.map { it.chainId }.distinct().size == count)
                WalletFileMaterial(name, roots[0], roots[1], roots[2], roots[3], roots[4], roots[5], roots[6],
                    roots[7], roots[8], rows, secrets)
            }
        }

        fun signingFamily(row: RestoredChainAccount): OfflineFileChain.SigningFamily {
            require(!row.chainId.startsWith(OfflineFileChain.PREFIX))
            return when {
                !row.hasSecret || row.accountId.length == 64 -> OfflineFileChain.SigningFamily.Substrate
                row.accountId.length == 40 && row.cryptoType == CryptoType.ECDSA.name -> OfflineFileChain.SigningFamily.Ethereum
                else -> error("Unsupported chain-account signing scheme")
            }
        }

        fun unavailableNetworks(rows: List<RestoredChainAccount>, networks: List<FileChainNetwork>, rejectMismatch: Boolean = true): List<String> {
            val catalog = networks.associateBy { it.id }
            return rows.mapNotNull { row ->
                val family = signingFamily(row)
                val network = catalog[row.chainId] ?: return@mapNotNull row.chainId
                if (Ecosystem.entries.none { it.name.equals(network.ecosystem, ignoreCase = true) }) return@mapNotNull row.chainId
                if (OfflineFileChain.accepts(family, network.ecosystem, network.isEthereumBased)) return@mapNotNull null
                require(!rejectMismatch) { "The chain-account identity is incompatible with its network" }
                row.chainId
            }
        }

        /** Public-only chain rows must reproduce from the included root, independent keys must prove their own signer. */
        fun verifyChains(journal: Journal, secrets: Map<String, String>) {
            val id = journal.metaId
            val substrate = secrets["$id:SUBSTRATE_SECRETS"]?.let { SubstrateSecrets.read(it) }
            val ethereum = secrets["$id:ETHEREUM_SECRETS"]?.let { EthereumSecrets.read(it) }
            val entropy = substrate?.get(SubstrateSecrets.Entropy) ?: ethereum?.get(EthereumSecrets.Entropy)
            val password = if (substrate?.get(SubstrateSecrets.Entropy) != null) {
                UniversalWalletPassphrase.resolve(substrate[SubstrateSecrets.SubstrateDerivationPath],
                    ethereum?.get(EthereumSecrets.EthereumDerivationPath), ethereum?.get(EthereumSecrets.Entropy)?.contentEquals(entropy) == true)
            } else UniversalWalletPassphrase.ethereumPassword(ethereum?.get(EthereumSecrets.EthereumDerivationPath))
            val phrase by lazy {
                entropy?.let { MnemonicCreator.fromEntropy(it.clone()).words }
                    ?: secrets["$id:TON_SECRETS"]?.let { TonSecrets.read(it)[TonSecrets.Seed]?.decodeToString()?.trim() }
            }
            journal.restoredChains.forEach { row ->
                signingFamily(row)
                val public = Hex.decode(row.publicKey)
                val account = Hex.decode(row.accountId)
                val type = CryptoType.valueOf(row.cryptoType)
                if (row.hasSecret) {
                    ChainAccountSecretValidator.validate(secrets.getValue(row.secretKey(id)), account, public, type).requireVerifiedRecovery()
                } else {
                    val slot = UniversalWalletSlot.chainRowSlots.single { it.matches(row.chainId) }
                    val bitcoin = slot == UniversalWalletSlot.BITCOIN_MAINNET || slot == UniversalWalletSlot.BITCOIN_TESTNET
                    require(type == (if (bitcoin) CryptoType.ECDSA else CryptoType.ED25519) && public.contentEquals(account))
                    require(UniversalWalletPassphrase.candidates(password).any { slot.publicKey(requireNotNull(phrase), it).contentEquals(public) })
                }
            }
        }
    }
}
