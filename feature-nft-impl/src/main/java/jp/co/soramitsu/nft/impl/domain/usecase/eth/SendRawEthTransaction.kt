package jp.co.soramitsu.nft.impl.domain.usecase.eth

import jp.co.soramitsu.fearless_utils.encrypt.keypair.Keypair
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.nft.impl.domain.utils.map
import jp.co.soramitsu.nft.impl.domain.utils.nonNullWeb3j
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumChainConnection
import kotlinx.coroutines.future.await
import org.web3j.crypto.Credentials
import org.web3j.crypto.ECKeyPair
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder

@Suppress("FunctionName")
suspend fun EthereumChainConnection.SendRawEthTransaction(keypair: Keypair, transaction: RawTransaction): String {
    val signedRawTransaction = SignTransaction(transaction, keypair)
    val txResult = nonNullWeb3j.ethSendRawTransaction(signedRawTransaction).sendAsync().await()

    return txResult.map { it }
}

// The caller owns the key and wipes it. It is never turned into a string, and Web3j's own copy,
// which cannot be wiped, exists only while the transaction is signed.
@Suppress("FunctionName")
private fun SignTransaction(transaction: RawTransaction, keypair: Keypair): String {
    val encodedTx = TransactionEncoder.signMessage(
        transaction,
        Credentials.create(ECKeyPair.create(keypair.privateKey))
    )

    return encodedTx.toHexString(true)
}
