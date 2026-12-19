package jp.co.soramitsu.walletconnect.impl.presentation

import co.jp.soramitsu.walletconnect.domain.WalletConnectEvmReview
import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.transaction.type.Transaction1559
import org.web3j.utils.Numeric
import java.math.BigInteger
import kotlin.time.TimeSource

/** A review is tied to the original request, including topic, id, network, sender, method and calldata. */
internal class PreparedEvmTransaction(
    val request: WalletConnectRequest,
    val raw: RawTransaction,
    estimated: Boolean,
    clock: TimeSource = TimeSource.Monotonic,
    val recovery: WalletConnectBroadcastJournal.Recovery? = null
) : WalletConnectEvmReview {
    private val preparedAt = if (estimated) clock.markNow() else null

    @Volatile
    internal var signed: SignedRequest? = null

    @Volatile
    internal var submission: WalletConnectBroadcastJournal.Entry? = null

    val replyHash: String?
        get() = if (request.request.method == WalletConnectMethod.EthereumSendTransaction.method) {
            (signed as? SignedRequest.Response)?.result ?: recovery?.takeIf { it.canReply }?.hash
        } else {
            null
        }

    override val remainingFeeMillis: Long?
        get() = if (signed != null) {
            null
        } else {
            preparedAt?.let {
                (FEE_ESTIMATE_LIFETIME_MS - it.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
            }
        }

    override val needsTransactionLookup: Boolean
        get() = replyHash == null && (recovery != null || (signed as? SignedRequest.Transaction)?.needsLookup == true)

    private val dynamic = raw.transaction as? Transaction1559
    override val gasLimit: BigInteger? = raw.gasLimit
    override val gasPrice: BigInteger? = if (dynamic == null) raw.gasPrice else null
    override val maxFeePerGas: BigInteger? = dynamic?.maxFeePerGas
    override val maxPriorityFeePerGas: BigInteger? = dynamic?.maxPriorityFeePerGas

    init {
        if (recovery == null) {
            require((raw.nonce == null || raw.nonce.signum() >= 0) && requireNotNull(gasLimit).signum() > 0)
            require((gasPrice ?: requireNotNull(maxFeePerGas)).signum() >= 0)
            if (dynamic != null) {
                val tip = requireNotNull(maxPriorityFeePerGas)
                require(tip.signum() >= 0 && tip <= requireNotNull(maxFeePerGas))
            }
        }
    }

    fun checkFee() {
        if (remainingFeeMillis == 0L) throw EvmFeeExpired()
    }
}

private const val FEE_ESTIMATE_LIFETIME_MS = 60_000L

internal class EvmFeeExpired : IllegalStateException()

internal class UnsupportedEvmFormatException(reason: String) : WalletConnectRequestRejectedException(reason)

/**
 * An `eth_sendTransaction` or `eth_signTransaction` transaction, read once for both the preview and
 * the signature: the preview describes exactly the recipient, value and data that are signed.
 */
internal class WalletConnectEvmTransaction private constructor(
    /** The chain id the transaction names, or null when it names none. */
    val chainId: BigInteger?,
    val from: String?,
    /** The `0x` hex recipient address: a contract for any call with data. */
    val to: String,
    val signedValue: BigInteger,
    private val dataHex: String,
    private val nonce: BigInteger?,
    val gasPrice: BigInteger?,
    val gasLimit: BigInteger?,
    val maxFeePerGas: BigInteger?,
    val maxPriorityFeePerGas: BigInteger?,
    private val dynamicFees: Boolean
) {
    val needsFeeEstimate: Boolean
        get() = gasLimit == null || if (dynamicFees) maxFeePerGas == null || maxPriorityFeePerGas == null else gasPrice == null

    /** The calldata bytes as signed. */
    val data: ByteArray
        get() = Numeric.hexStringToByteArray(dataHex)

    fun rawTransaction(sessionChainId: BigInteger? = chainId): RawTransaction {
        if (!dynamicFees) return RawTransaction.createTransaction(nonce, gasPrice, gasLimit, to, signedValue, dataHex)

        // Typed transactions include their chain id. A dApp may name the network only through its session.
        val network = sessionChainId?.toString()?.toLongOrNull() ?: rejectRequest("The transaction has no supported chain")
        requireRequest(network > 0 && (chainId == null || chainId == sessionChainId)) { "The transaction is for another chain" }
        return RawTransaction.createTransaction(
            network, nonce, gasLimit, to, signedValue, dataHex, maxPriorityFeePerGas, maxFeePerGas
        )
    }

    companion object {
        private val ADDRESS = Regex("(0x)?[0-9a-fA-F]{40}")
        private val HEX_DATA = Regex("(0x)?([0-9a-fA-F]{2})*")

        /** Reads a dApp transaction; one that cannot be read exactly is refused, never guessed. */
        // Each branch refuses one malformed or unsupported field; they are kept in reading order.
        @Suppress("CyclomaticComplexMethod")
        fun parse(message: String): WalletConnectEvmTransaction {
            val transaction = runCatching { message.toJsonObject() }.getOrNull()
                ?: rejectRequest("The transaction is malformed")
            val to = transaction["to"].stringValue() ?: rejectRequest("The transaction has no recipient")
            requireRequest(ADDRESS.matches(to)) { "The transaction recipient is malformed" }
            val data = transaction.aliased("data", "input") { calldata(it) }
            val gasLimit = transaction.aliased("gas", "gasLimit") { quantity(it) }

            val price = transaction.quantity("gasPrice")
            val cap = transaction.quantity("maxFeePerGas")
            val tip = transaction.quantity("maxPriorityFeePerGas")
            val type = transaction["type"]
            val dynamicFees = if (type == null) {
                cap != null || tip != null
            } else {
                when ((type as? JsonPrimitive)?.content) {
                    "0", "0x0" -> false
                    "2", "0x2" -> true
                    else -> throw UnsupportedEvmFormatException("The transaction type is unsupported")
                }
            }
            requireRequest(if (dynamicFees) price == null else cap == null && tip == null) {
                "The transaction has conflicting gas fee fields"
            }
            requireRequest(cap == null || tip == null || tip <= cap) { "The priority fee exceeds the maximum fee" }
            // web3j encodes an empty access list for type 2. Never discard caller-supplied entries.
            if ("accessList" in transaction && (transaction["accessList"] as? JsonArray)?.isEmpty() != true) {
                throw UnsupportedEvmFormatException("The transaction access list is unsupported")
            }

            return WalletConnectEvmTransaction(
                chainId = evmChainIdOf(transaction["chainId"]),
                from = transaction["from"].stringValue(),
                to = to,
                signedValue = transaction.quantity("value") ?: BigInteger.ZERO,
                dataHex = data ?: "",
                nonce = transaction.quantity("nonce"),
                gasPrice = price,
                gasLimit = gasLimit,
                maxFeePerGas = cap,
                maxPriorityFeePerGas = tip,
                dynamicFees = dynamicFees
            )
        }

        // Some dApps serialize the unused spelling as JSON null. An explicit pair still needs a valid value.
        private fun <T : Any> JsonObject.aliased(
            first: String,
            second: String,
            read: JsonObject.(String) -> T?
        ): T? {
            if (first !in this && second !in this) return null
            val left = if (this[first] is JsonNull) null else read(first)
            val right = if (this[second] is JsonNull) null else read(second)
            requireRequest(left == null || right == null || left == right) { "The transaction has conflicting $first and $second" }
            return left ?: right ?: rejectRequest("The transaction $first is malformed")
        }

        private fun JsonObject.calldata(key: String): String? {
            if (key !in this) return null
            val data = this[key].stringValue()?.takeIf(HEX_DATA::matches)
                ?: rejectRequest("The transaction $key is malformed")
            return data.removePrefix("0x").lowercase()
        }

        private fun JsonObject.quantity(key: String): BigInteger? {
            if (key !in this) return null
            val quantity = this[key].stringValue()?.let { runCatching { Numeric.decodeQuantity(it) }.getOrNull() }
                ?: rejectRequest("The transaction $key is malformed")
            requireRequest(quantity.signum() >= 0) { "The transaction $key is negative" }
            return quantity
        }
    }
}
