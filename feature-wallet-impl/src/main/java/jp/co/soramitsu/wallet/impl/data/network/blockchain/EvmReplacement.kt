package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameter
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.response.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.utils.Numeric

internal val EVM_HASH = Regex("0x[0-9a-fA-F]{64}")

/** A receipt for a fork or an unrelated block must not clear a local payment. */
internal fun Web3j.isCanonicalReceipt(receipt: TransactionReceipt, sender: String, hash: String): Boolean {
    if (!hash.equals(receipt.transactionHash, true) || !sender.equals(receipt.from, true) ||
        !EVM_HASH.matches(receipt.blockHash.orEmpty())
    ) return false
    val number = receipt.blockNumber
    val index = receipt.transactionIndex
    if (number.signum() < 0 || index.signum() < 0 || index.bitLength() > 31) return false
    val block = ethGetBlockByNumber(DefaultBlockParameter.valueOf(number), false).send().resultOrThrow()
    return number == block.number && receipt.blockHash.equals(block.hash, true) &&
        hash.equals(block.transactions.getOrNull(index.toInt())?.get() as? String, true)
}

/**
 * Search the recent finalized history, starting near the head so a non-archive node can help.
 * A nonce advance is only a search hint. Pruned state and older replacements remain unresolved.
 */
private suspend fun Web3j.consumedAt(sender: String, nonce: BigInteger, head: BigInteger): BigInteger? {
    suspend fun spent(height: BigInteger): Boolean {
        currentCoroutineContext().ensureActive()
        val count = ethGetTransactionCount(sender, DefaultBlockParameter.valueOf(height)).send().resultOrThrow()
        return Numeric.decodeQuantity(count) > nonce
    }

    if (!spent(head)) return null
    var high = head
    for (power in 0..14) {
        var low = (head - BigInteger.ONE.shiftLeft(power)).max(BigInteger.ZERO)
        if (!spent(low)) {
            while (high - low > BigInteger.ONE) {
                val middle = (high + low).shiftRight(1)
                if (spent(middle)) high = middle else low = middle
            }
            return high
        }
        if (low == BigInteger.ZERO) break
        high = low
    }
    return null
}

/**
 * Only recognize a plain, empty zero-value self-transfer that emitted nothing. Its gas limit is at least 21000, and
 * more on a rollup that counts its L1 data in gas ([evmCancelGasLimit]), so the gas used lies between the two.
 */
private fun Transaction.isCancellation(sender: String, receipt: TransactionReceipt): Boolean =
    type in setOf("0x0", "0x1", "0x2") && sender.equals(to, true) && sender.equals(receipt.to, true) &&
        input == "0x" && value == BigInteger.ZERO && gas >= EVM_CANCEL_MIN_GAS &&
        receipt.gasUsed in EVM_CANCEL_MIN_GAS..gas && receipt.logs?.isEmpty() == true

/**
 * Whether a finalized block holds another transaction with [nonce] than the [recorded] copies of the payment, and it
 * paid nothing. A successful speed-up can itself be the payment. Never treat it as permission to retry.
 */
internal suspend fun Web3j.hasFinalizedReplacement(sender: String, nonce: BigInteger, recorded: List<String>): Boolean {
    require(recorded.isNotEmpty())
    val finalized = DefaultBlockParameter { "finalized" }
    val head = ethGetBlockByNumber(finalized, false).send().resultOrThrow()
    if (!EVM_HASH.matches(head.hash.orEmpty()) || head.number.signum() <= 0) return false
    val height = consumedAt(sender, nonce, head.number) ?: return false
    currentCoroutineContext().ensureActive()
    val block = ethGetBlockByNumber(DefaultBlockParameter.valueOf(height), true).send().resultOrThrow()
    if (block.number != height || !EVM_HASH.matches(block.hash.orEmpty())) return false
    if (height == head.number && !head.hash.equals(block.hash, true)) return false

    val transactions = block.transactions.map { it.get() as? Transaction ?: return false }
    val replacement = transactions.singleOrNull { sender.equals(it.from, true) && it.nonce == nonce } ?: return false
    val hash = replacement.hash ?: return false
    if (!EVM_HASH.matches(hash) || transactions.any { found -> recorded.any { it.equals(found.hash, true) } } ||
        replacement.blockNumber != height || !block.hash.equals(replacement.blockHash, true) ||
        replacement.transactionIndex != BigInteger.valueOf(transactions.indexOfFirst { it === replacement }.toLong())
    ) return false

    currentCoroutineContext().ensureActive()
    val receipt = ethGetTransactionReceipt(hash).send().resultOrThrow() ?: return false
    if (receipt.blockNumber != height || !block.hash.equals(receipt.blockHash, true) ||
        receipt.transactionIndex != replacement.transactionIndex || !isCanonicalReceipt(receipt, sender, hash)
    ) return false
    when (receipt.status) {
        "0x0" -> Unit
        "0x1" -> if (!replacement.isCancellation(sender, receipt)) return false
        else -> return false
    }

    // Fail closed if a provider switches forks, changes its answer, or loses finalized state.
    currentCoroutineContext().ensureActive()
    val anchor = ethGetBlockByNumber(DefaultBlockParameter.valueOf(head.number), false).send().resultOrThrow()
    if (anchor.number != head.number || !head.hash.equals(anchor.hash, true)) return false
    return recorded.all {
        ethGetTransactionReceipt(it).send().resultOrThrow() == null && ethGetTransactionByHash(it).send().resultOrThrow() == null
    }
}

/**
 * Whether nothing tells what became of the transaction [hash] that [sender] signed with [nonce], by the rule of
 * [decideEvmSend]: no server of the endpoint has it or its receipt, looked for [EVM_RECEIPT_READS] times, [retryMillis]
 * apart, and its nonce was used, or was not reached and [gapIsOver] ([evmNonceGapIsOver]). Without a [nonce] only the time
 * counts. The user has to be told that once. False while a node cannot be asked.
 */
suspend fun Web3j.leavesEvmTransactionUnknown(
    chainId: String,
    sender: String,
    nonce: BigInteger?,
    hash: String,
    gapIsOver: Boolean,
    retryMillis: Long = EVM_RECEIPT_RETRY_MILLIS
): Boolean {
    fun onChain() = Numeric.decodeQuantity(ethChainId().send().resultOrThrow()) == chainId.toBigInteger()
    if (!onChain()) return false
    if (nonce != null) {
        val latest = Numeric.decodeQuantity(ethGetTransactionCount(sender, DefaultBlockParameterName.LATEST).send().resultOrThrow())
        if (latest == nonce || latest < nonce && !gapIsOver) return false
    } else if (!gapIsOver) {
        return false
    }
    repeat(EVM_RECEIPT_READS) { read ->
        if (read > 0) delay(retryMillis)
        if (ethGetTransactionReceipt(hash).send().resultOrThrow() != null || ethGetTransactionByHash(hash).send().resultOrThrow() != null) {
            return false
        }
    }
    return onChain()
}

/** How long a server that has the nonce but not yet the receipt gets before each new read of the receipts. */
const val EVM_RECEIPT_RETRY_MILLIS = 2_000L

/** How often the receipts are read before nothing tells what became of a used nonce. */
const val EVM_RECEIPT_READS = 4

/**
 * Proves that a previously unknown broadcast cannot still execute. The nonce must come from the
 * signed transaction. A refreshed request can carry a different nonce even for the same payment.
 * Only a failed replacement or plain cancellation qualifies, never a successful speed-up.
 */
suspend fun Web3j.provesEvmCancellation(chainId: String, sender: String, nonce: BigInteger, original: String): Boolean {
    if (!EVM_HASH.matches(original) || !Regex("0x[0-9a-fA-F]{40}").matches(sender) ||
        nonce.signum() < 0 || nonce >= BigInteger.ONE.shiftLeft(64) - BigInteger.ONE
    ) return false
    val network = chainId.toBigInteger()
    return withTimeoutOrNull(20_000L) {
        if (Numeric.decodeQuantity(ethChainId().send().resultOrThrow()) != network ||
            ethGetTransactionByHash(original).send().resultOrThrow() != null ||
            ethGetTransactionReceipt(original).send().resultOrThrow() != null
        ) return@withTimeoutOrNull false
        if (!hasFinalizedReplacement(sender, nonce, listOf(original))) return@withTimeoutOrNull false
        val sameChain = Numeric.decodeQuantity(ethChainId().send().resultOrThrow()) == network
        currentCoroutineContext().ensureActive()
        sameChain
    } == true
}
