package jp.co.soramitsu.runtime.ext

import jp.co.soramitsu.common.data.network.solana.SolanaPublicKeyCodec
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.common.utils.accountIdFromMapKey
import jp.co.soramitsu.common.utils.ethereumAddressFromMapKey
import jp.co.soramitsu.common.utils.ethereumAddressToHex
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.core.models.MultiAddress
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.V4R2WalletContract
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.ss58.SS58Encoder.toAccountId
import jp.co.soramitsu.fearless_utils.ss58.SS58Encoder.toAddress

fun Chain.addressOf(accountId: ByteArray): String {
    // Native chain accounts store their public key. Never render it as an SS58 pending-operation sender.
    if (isUniversalWalletBitcoin()) return requireNotNull(bitcoinAddressFromPublicKey(accountId))
    if (isUniversalWalletSolana()) return requireNotNull(solanaAddressFromPublicKey(accountId))
    if (isUniversalWalletIroha()) return requireNotNull(irohaAddressFromPublicKey(accountId))

    return when (ecosystem) {
        Ecosystem.Substrate -> accountId.toAddress(addressPrefix.toShort())
        Ecosystem.EthereumBased,
        Ecosystem.Ethereum -> accountId.ethereumAddressToHex()
        Ecosystem.Ton -> V4R2WalletContract(accountId).getAddress(isTestNet)
    }
}

fun Chain.accountIdOf(address: String): ByteArray {
    check(!isUniversalWalletBitcoin()) { "A Bitcoin payment address does not identify the public key" }
    if (isUniversalWalletSolana()) return SolanaPublicKeyCodec.decode(address)
    if (isUniversalWalletIroha()) {
        val network = requireNotNull(universalWalletIrohaNetwork())
        val publicKeyHex = IrohaAddressCodec.parse(address, network.chainDiscriminant).publicKeyHex
        return requireNotNull(publicKeyHex) { "An address of this network does not contain its public key" }.fromHex()
    }

    return when (ecosystem) {
        Ecosystem.Substrate -> address.toAccountId()
        Ecosystem.EthereumBased,
        Ecosystem.Ethereum -> address.fromHex()
        Ecosystem.Ton -> {
            throw IllegalStateException("can't get ton account id from ton address")
        }
    }
}

fun Chain.hexAccountIdOf(address: String): String {
    return when (ecosystem) {
        Ecosystem.Substrate,
        Ecosystem.EthereumBased,
        Ecosystem.Ethereum -> accountIdOf(address).toHexString()
        Ecosystem.Ton -> address
    }
}

fun Chain.accountFromMapKey(account: String): String =
    if (isEthereumBased) {
        account.ethereumAddressFromMapKey()
    } else {
        account.accountIdFromMapKey()
    }

fun Chain.multiAddressOf(accountId: ByteArray): MultiAddress {
    return if (isEthereumBased) {
        MultiAddress.Address20(accountId)
    } else {
        MultiAddress.Id(accountId)
    }
}

fun Chain.fakeAddress(): String {
    return if (isEthereumBased) {
        fakeEthereumAddress().ethereumAddressToHex()
    } else {
        fakeAccountId().toAddress(addressPrefix.toShort())
    }
}

private fun fakeAccountId() = ByteArray(32)

private fun fakeEthereumAddress() = ByteArray(20)

fun Chain.multiAddressOf(address: String): MultiAddress = multiAddressOf(accountIdOf(address))
