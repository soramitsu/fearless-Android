package jp.co.soramitsu.wallet.impl.data.network.blockchain

import kotlinx.coroutines.CancellationException
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.utils.Numeric
import jp.co.soramitsu.common.submission.SendOutcomeUnknown

/** A submission might have succeeded. Check this hash before considering a new transaction. */
class EvmBroadcastUnknown(transactionHash: String) : SendOutcomeUnknown(transactionHash)

/** Submit once or reconcile the exact signed bytes on the intended chain, including pending transactions. */
fun Web3j.broadcastEvmTransaction(chainId: String, signedTransaction: String, lookupOnly: Boolean = false): String {
    val hash = Hash.sha3(signedTransaction)
    if (!lookupOnly) {
        val response = queryNode { ethSendRawTransaction(signedTransaction).send() }
        val refusal = response?.error
        if (refusal != null && isDefiniteRefusal(refusal.code, refusal.message.orEmpty())) {
            throw EthereumRequestError(refusal.message.orEmpty())
        }
        if (refusal == null && hash.equals(response?.result, ignoreCase = true)) return hash
    }

    // A timeout, "already known", "nonce too low" or a different hash proves nothing on its own.
    if (hasEvmTransaction(chainId, hash)) return hash
    throw EvmBroadcastUnknown(hash)
}

private fun isDefiniteRefusal(code: Int, message: String): Boolean {
    if (code == -32600 || code == -32601 || code == -32602) return true
    return listOf(
        "insufficient funds", "intrinsic gas too low", "invalid sender", "invalid chain id",
        "execution reverted", "max fee per gas less than block base fee", "transaction underpriced",
        "exceeds block gas limit"
    ).any { message.startsWith(it, ignoreCase = true) }
}

fun Web3j.hasEvmTransaction(chainId: String, expectedHash: String): Boolean {
    val network = queryNode { Numeric.decodeQuantity(ethChainId().send().resultOrThrow()) }
    if (network != chainId.toBigInteger()) return false
    val transaction = queryNode { ethGetTransactionByHash(expectedHash).send().resultOrThrow() }
    if (transaction != null) return expectedHash.equals(transaction.hash, ignoreCase = true)
    val receipt = queryNode { ethGetTransactionReceipt(expectedHash).send().resultOrThrow() }
    return expectedHash.equals(receipt?.transactionHash, ignoreCase = true)
}

private inline fun <T> queryNode(query: () -> T): T? = try {
    query()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (unavailable: Exception) {
    null
}
