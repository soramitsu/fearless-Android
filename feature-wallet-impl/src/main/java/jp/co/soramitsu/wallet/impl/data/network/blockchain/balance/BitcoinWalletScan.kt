package jp.co.soramitsu.wallet.impl.data.network.blockchain.balance

import jp.co.soramitsu.account.api.domain.UniversalWalletRoot
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.universalWalletRoot
import jp.co.soramitsu.common.data.secrets.v2.ChainAccountSecrets
import jp.co.soramitsu.common.data.storage.WalletSelectionEpoch
import jp.co.soramitsu.common.data.storage.envelope.WalletSecretLockedException
import jp.co.soramitsu.common.data.storage.envelope.WalletSecretSession
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.utils.BitcoinKeyDerivation
import jp.co.soramitsu.fearless_utils.encrypt.mnemonic.MnemonicCreator
import jp.co.soramitsu.runtime.ext.universalWalletBitcoinKeyNetwork
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain

/** One unlocked read. Never cache a root or let a scan cross a wallet or PIN session change. */
internal class BitcoinWalletScan(chain: Chain) {
    private val chainId = chain.id
    val network = requireNotNull(chain.universalWalletBitcoinKeyNetwork())
    private val selection = WalletSelectionEpoch.snapshot()
    private val unlock = WalletSecretSession.openings.value

    fun requireCurrent() {
        if (WalletSessionLock.isLocked() || unlock != WalletSecretSession.openings.value ||
            !WalletSelectionEpoch.isCurrent(selection)
        ) throw WalletSecretLockedException()
    }

    /** Prove the first address locally before disclosing any derived address to an indexer. */
    suspend fun root(accounts: AccountRepository, metaId: Long, address: String): UniversalWalletRoot? {
        requireCurrent()
        val entropy = accounts.getChainAccountSecrets(metaId, chainId)?.get(ChainAccountSecrets.Entropy)
        requireCurrent()
        val root = if (entropy != null) {
            UniversalWalletRoot(MnemonicCreator.fromEntropy(entropy.clone()).words, "")
        } else {
            accounts.universalWalletRoot(metaId).also { requireCurrent() } ?: return null
        }
        requireCurrent()
        for (passphrase in root.passphraseCandidates) {
            val key = BitcoinKeyDerivation.deriveKey(
                root.mnemonic, passphrase, BitcoinKeyDerivation.getReceivePath(network), network
            )
            key.privateKey.fill(0)
            key.chainCode.fill(0)
            requireCurrent()
            if (key.address == address) return UniversalWalletRoot(root.mnemonic, passphrase)
        }
        // A separately imported account may have no relationship to the wallet's other words.
        // Never downgrade a previously verified chain root silently on a mismatch.
        require(entropy == null) { "Bitcoin root does not match wallet" }
        return null
    }
}
