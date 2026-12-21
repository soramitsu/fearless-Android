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
    REPLACED
}

/** Reads the state of the payment [txid], whose signed bytes are [txHex]. A failed lookup decides nothing. */
suspend fun BitcoinIndexerClient.paymentState(
    txid: String,
    txHex: String,
    network: BitcoinIndexerRoutes.Network,
    baseUrl: String?
): BitcoinPaymentState {
    val status = lookup { transactionStatus(txid, network, baseUrl) }
    if (status != null) return if (status.confirmed) BitcoinPaymentState.CONFIRMED else BitcoinPaymentState.UNDECIDED
    for (coin in signedInputs(txHex)) {
        val outspend = lookup { outspend(coin.txid, coin.vout, network, baseUrl) }?.takeIf { it.spent } ?: continue
        val confirmed = outspend.status?.confirmed == true
        if (outspend.txid == txid) return if (confirmed) BitcoinPaymentState.CONFIRMED else BitcoinPaymentState.UNDECIDED
        if (confirmed && outspend.txid != null) return BitcoinPaymentState.REPLACED
    }
    return BitcoinPaymentState.UNDECIDED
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
