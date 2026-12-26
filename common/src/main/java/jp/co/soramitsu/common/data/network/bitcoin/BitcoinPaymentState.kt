package jp.co.soramitsu.common.data.network.bitcoin

import kotlinx.coroutines.CancellationException

/** What the chain shows of a signed payment. */
enum class BitcoinPaymentState {
    CONFIRMED,

    /** Not in a block, and nothing proves that it never will be: another service or a miner can still have it. */
    UNDECIDED,

    /**
     * A different transaction that is in a block spent one of its coins, so this one can never confirm. A competing
     * transaction that is only in the mempool proves nothing, because either of the two can still be mined.
     */
    REPLACED,

    /**
     * Every service says that it has no such transaction, and no block has one that spent its coins. That proves
     * nothing: whoever kept the signed bytes can offer them again.
     */
    UNLISTED,

    /** The same, except that not every service answered. */
    UNLISTED_IN_PART
}

/**
 * Reads the state of the payment [txid], which spends [coins]. A failed lookup decides nothing: neither a service that
 * did not answer about the payment nor one that did not answer about a coin counts as an absence.
 */
suspend fun BitcoinIndexerClient.paymentState(
    txid: String,
    coins: Collection<BitcoinCoin>,
    network: BitcoinIndexerRoutes.Network,
    baseUrl: String?
): BitcoinPaymentState {
    val look = lookup { lookUpTransaction(txid, network, baseUrl) } ?: BitcoinTransactionLook()
    if (look.status != null) return if (look.status.confirmed) BitcoinPaymentState.CONFIRMED else BitcoinPaymentState.UNDECIDED
    var everyCoinRead = coins.isNotEmpty()
    for (coin in coins) {
        // A reply that does not say who spent the coin, or whether in a block, is no answer.
        val outspend = lookup { outspend(coin.txid, coin.vout, network, baseUrl) }?.takeIf { !it.spent || it.txid != null && it.status != null }
        if (outspend == null) everyCoinRead = false
        if (outspend?.spent != true) continue
        val confirmed = outspend.status?.confirmed == true
        if (outspend.txid == txid) return if (confirmed) BitcoinPaymentState.CONFIRMED else BitcoinPaymentState.UNDECIDED
        if (confirmed) return BitcoinPaymentState.REPLACED
    }
    return when {
        !everyCoinRead || look.absent == 0 -> BitcoinPaymentState.UNDECIDED
        look.unanswered == 0 -> BitcoinPaymentState.UNLISTED
        else -> BitcoinPaymentState.UNLISTED_IN_PART
    }
}

private suspend fun <T> lookup(read: suspend () -> T?): T? = try { read() } catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) { null }

/** An output of an earlier transaction. */
data class BitcoinCoin(val txid: String, val vout: Long)

/** The coins that the signed transaction [txHex] spends, in order; none when the bytes are not a transaction. */
fun signedInputs(txHex: String): List<BitcoinCoin> = try {
    val bytes = txHex.chunked(2).map { it.toInt(16) }
    var position = VERSION_BYTES
    fun next() = bytes[position++].toLong()
    fun number(size: Int) = List(size) { next() }.foldRight(0L) { byte, sum -> (sum shl 8) or byte }
    fun count() = when (val first = next()) { 0xFDL -> number(2); 0xFEL -> number(4); 0xFFL -> number(8); else -> first }
    // A segwit transaction has a zero marker and a flag where the number of its inputs would be.
    if (bytes[position] == 0) position += SEGWIT_MARKER_BYTES
    val inputs = count()
    check(inputs in 1..bytes.size / MIN_INPUT_BYTES)
    List(inputs.toInt()) {
        val txid = List(TXID_BYTES) { next() }.reversed().joinToString("") { "%02x".format(it) }
        BitcoinCoin(txid, number(4)).also { position = Math.toIntExact(count() + position + SEQUENCE_BYTES) }
    }.also { check(position < bytes.size) }
} catch (_: RuntimeException) {
    emptyList()
}

private const val VERSION_BYTES = 4
private const val SEGWIT_MARKER_BYTES = 2
private const val TXID_BYTES = 32
private const val SEQUENCE_BYTES = 4
private const val MIN_INPUT_BYTES = 41
