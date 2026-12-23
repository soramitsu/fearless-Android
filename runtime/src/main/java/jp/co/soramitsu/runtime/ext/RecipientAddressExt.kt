package jp.co.soramitsu.runtime.ext

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinPaymentAddress
import jp.co.soramitsu.common.data.network.solana.SolanaPublicKeyCodec
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.core.utils.isValidAddress
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.isValidTonAddress

/**
 * Whether [address] is a well-formed send recipient for this chain. App-owned networks
 * carry the legacy Substrate ecosystem value, so they are recognized first and checked in their own format:
 * a payable Bitcoin address, a 32-byte base58 Solana address, or an Ed25519 I105 address in its ledger's present
 * format ([irohaRecipientProblem] tells an address of another format from other text).
 * Solana account rules (programs, token accounts, off-curve keys) are checked against the chain when the
 * payment is quoted. Every other chain keeps its ecosystem's format check.
 */
fun Chain.isValidRecipientAddress(address: String): Boolean {
    val normalized = address.trim()
    if (normalized.isEmpty()) return false
    return when {
        isUniversalWalletBitcoin() -> bitcoinRecipient(normalized) != null
        isUniversalWalletSolana() -> runCatching { SolanaPublicKeyCodec.decode(normalized) }.isSuccess
        isUniversalWalletIroha() -> irohaRecipientProblem(normalized) == null
        ecosystem == Ecosystem.Ton -> normalized.isValidTonAddress(isTestNet)
        else -> isValidAddress(normalized)
    }
}

/** Why [address] cannot be paid on this Iroha network. Null when it can, and for every other network. */
fun Chain.irohaRecipientProblem(address: String): IrohaAddressCodec.RecipientProblem? {
    if (!isUniversalWalletIroha()) return null
    val network = universalWalletIrohaNetwork() ?: return IrohaAddressCodec.RecipientProblem.INVALID
    return IrohaAddressCodec.recipientProblem(address.trim(), network.chainDiscriminant)
}

/**
 * Whether [first] and [second] name the same account on this chain. A bech32 Bitcoin address may be written in
 * upper or lower case, so only witness addresses are folded to lowercase. Base58 remains case-sensitive.
 */
fun Chain.isSameRecipientAddress(first: String, second: String): Boolean {
    if (isUniversalWalletBitcoin()) {
        val canonicalFirst = bitcoinRecipient(first.trim())
        val canonicalSecond = bitcoinRecipient(second.trim())
        if (canonicalFirst != null && canonicalSecond != null) return canonicalFirst == canonicalSecond
    }
    return first == second
}

/** Bitcoin and Solana: payments planned, checked and quoted by the network's own service, not Substrate rules. */
fun Chain.isAppOwnedPaymentNetwork(): Boolean = isUniversalWalletBitcoin() || isUniversalWalletSolana()

private fun Chain.bitcoinRecipient(address: String): String? {
    val network = universalWalletBitcoinIndexerNetwork() ?: return null
    return runCatching { BitcoinPaymentAddress.decode(address, network).address }.getOrNull()
}
