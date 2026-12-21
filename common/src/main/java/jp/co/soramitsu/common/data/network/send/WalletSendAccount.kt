package jp.co.soramitsu.common.data.network.send

/** The address a payment leaves from on one network. Wallets with the same key share it; their ids do not matter. */
data class WalletSendAccount(val chainId: String, val sender: String) {
    /** Never equal to a wallet's scope, which starts with the wallet's id. */
    val lockScope: String get() = "account:${chainId.length}:$chainId:$sender"
}
