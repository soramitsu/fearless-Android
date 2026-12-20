package jp.co.soramitsu.nft.impl.domain.usecase.eth

import jp.co.soramitsu.fearless_utils.encrypt.keypair.Keypair
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import org.web3j.crypto.Credentials
import org.web3j.crypto.ECKeyPair
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder

/**
 * Signs an NFT transfer. It is sent only through the wallet's EVM send journal, which records it first.
 * The caller owns the key and wipes it. It is never turned into a string, and Web3j's own copy,
 * which cannot be wiped, exists only while the transaction is signed.
 */
@Suppress("FunctionName")
internal fun SignTransaction(transaction: RawTransaction, keypair: Keypair): String {
    val encodedTx = TransactionEncoder.signMessage(
        transaction,
        Credentials.create(ECKeyPair.create(keypair.privateKey))
    )

    return encodedTx.toHexString(true)
}
