package jp.co.soramitsu.common.data.network.bitcoin

import jp.co.soramitsu.common.utils.BitcoinKeyDerivation
import java.lang.Math.addExact
import kotlin.math.ceil

class BitcoinUtxoSelector {
    fun spendableUtxos(
        source: BitcoinUtxoSource,
        utxos: List<BitcoinEsploraUtxo>,
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        includeUnconfirmed: Boolean = false,
        includeWrapped: Boolean = false
    ): List<BitcoinSpendableUtxo> {
        val normalized = source.normalized(network, includeWrapped)
        val address = normalized.address
        val script = if (normalized.isWrapped) {
            BitcoinPaymentAddress.decode(address, network).script.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        } else null

        return utxos
            .filter { includeUnconfirmed || it.status.confirmed }
            .map {
                BitcoinSpendableUtxo(
                    address = address,
                    derivationPath = normalized.derivationPath,
                    scriptPubKey = script,
                    txid = it.txid,
                    valueSats = it.value,
                    vout = it.vout
                )
            }
    }

    /** Selects the largest coins first, after one coin of each set of [requiredCoins] ([covering]). */
    fun select(
        amountSats: Long,
        changeAddress: String,
        feeRateSatPerVbyte: Double,
        maxInputs: Int = DEFAULT_MAX_INPUTS,
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        utxos: List<BitcoinSpendableUtxo>,
        recipientType: BitcoinPaymentAddress.Type = BitcoinPaymentAddress.Type.P2WPKH,
        includeWrapped: Boolean = false,
        requiredCoins: List<Set<BitcoinCoin>> = emptyList()
    ): BitcoinUtxoSelectionResult {
        validateAmount(amountSats, recipientType.dustSats)
        val normalizedChangeAddress = try {
            BitcoinIndexerRoutes.normalizeAddress(changeAddress, network)
        } catch (_: BitcoinIndexerRoutes.BitcoinIndexerRouteException) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_CHANGE_ADDRESS)
        }
        validateFeeRate(feeRateSatPerVbyte)
        validateMaxInputs(maxInputs)
        val largestFirst = normalizeUtxos(utxos, network, includeWrapped).sortedWith(UTXO_ORDER)
        val required = covering(requiredCoins, largestFirst)
        val selected = mutableListOf<BitcoinSpendableUtxo>()
        var total = 0L

        for (utxo in required + (largestFirst - required.toSet())) {
            selected += utxo
            if (selected.size > maxInputs) {
                throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.TOO_MANY_INPUTS_REQUIRED)
            }
            total = safeAdd(total, utxo.valueSats)
            if (total > MAX_SATOSHI) {
                throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.SATOSHI_OVERFLOW)
            }
            if (selected.size < required.size) continue

            val noChangeFee = estimateFee(selected, outputCount = 1, feeRateSatPerVbyte, recipientType)
            val noChangeRemainder = total - amountSats - noChangeFee

            if (noChangeRemainder == 0L) {
                return BitcoinUtxoSelectionResult(
                    selectedUtxos = selected.toList(),
                    inputTotalSats = total,
                    feeSats = noChangeFee,
                    changeAddress = null,
                    changeSats = 0,
                    absorbedDustSats = 0
                )
            }

            // Change is uneconomic when its extra output fee leaves less than the dust floor.
            val withChangeFee = estimateFee(selected, outputCount = 2, feeRateSatPerVbyte, recipientType)
            val maximumAbsorbable = BITCOIN_P2WPKH_DUST_SATS + withChangeFee - noChangeFee
            if (noChangeRemainder > 0 && noChangeRemainder < maximumAbsorbable) {
                return BitcoinUtxoSelectionResult(
                    selectedUtxos = selected.toList(),
                    inputTotalSats = total,
                    feeSats = safeAdd(noChangeFee, noChangeRemainder),
                    changeAddress = null,
                    changeSats = 0,
                    absorbedDustSats = noChangeRemainder
                )
            }

            val change = total - amountSats - withChangeFee

            if (change >= BITCOIN_P2WPKH_DUST_SATS) {
                return BitcoinUtxoSelectionResult(
                    selectedUtxos = selected.toList(),
                    inputTotalSats = total,
                    feeSats = withChangeFee,
                    changeAddress = normalizedChangeAddress,
                    changeSats = change,
                    absorbedDustSats = 0
                )
            }
        }

        throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INSUFFICIENT_FUNDS)
    }

    /**
     * The fewest coins found, the larger first, that together have one of each set of [requiredCoins]. A set with none
     * among [largestFirst] refuses the payment.
     */
    private fun covering(requiredCoins: List<Set<BitcoinCoin>>, largestFirst: List<BitcoinSpendableUtxo>): List<BitcoinSpendableUtxo> {
        val chosen = mutableListOf<BitcoinSpendableUtxo>()
        var uncovered = requiredCoins
        while (uncovered.isNotEmpty()) {
            val next = largestFirst.maxByOrNull { utxo -> uncovered.count { utxo.coin in it } }?.takeIf { utxo -> uncovered.any { utxo.coin in it } }
                ?: throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.REQUIRED_COIN_UNAVAILABLE)
            chosen += next
            uncovered = uncovered.filterNot { next.coin in it }
        }
        return chosen
    }

    /** Selects every confirmed eligible coin, one of each set of [requiredCoins] among them, and computes an exact one-output send-max amount. */
    fun sweep(
        utxos: List<BitcoinSpendableUtxo>,
        feeRateSatPerVbyte: Double,
        maxInputs: Int = DEFAULT_MAX_INPUTS,
        recipientType: BitcoinPaymentAddress.Type = BitcoinPaymentAddress.Type.P2WPKH,
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        includeWrapped: Boolean = false,
        requiredCoins: List<Set<BitcoinCoin>> = emptyList()
    ): BitcoinUtxoSelectionResult {
        validateFeeRate(feeRateSatPerVbyte)
        validateMaxInputs(maxInputs)
        val selected = normalizeUtxos(utxos, network, includeWrapped).sortedWith(UTXO_ORDER)
        covering(requiredCoins, selected)
        if (selected.size > maxInputs) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.TOO_MANY_INPUTS_REQUIRED)
        }
        val total = selected.fold(0L) { sum, coin -> safeAdd(sum, coin.valueSats) }
        if (total > MAX_SATOSHI) throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.SATOSHI_OVERFLOW)
        val fee = estimateFee(selected, outputCount = 1, feeRateSatPerVbyte, recipientType)
        if (total - fee < recipientType.dustSats) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INSUFFICIENT_FUNDS)
        }
        return BitcoinUtxoSelectionResult(selected, total, fee, null, 0, 0)
    }

    fun estimateP2wpkhTransactionVSize(inputCount: Int, outputCount: Int, wrappedInputCount: Int = 0): Int {
        if (inputCount <= 0 || wrappedInputCount !in 0..inputCount) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_INPUT_COUNT)
        }
        if (outputCount <= 0) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_OUTPUT_COUNT)
        }

        return TX_OVERHEAD_VBYTES + inputCount * P2WPKH_INPUT_VBYTES +
            wrappedInputCount * WRAPPED_SCRIPT_SIG_BYTES + outputCount * P2WPKH_OUTPUT_VBYTES
    }

    private fun normalizeUtxos(
        utxos: List<BitcoinSpendableUtxo>,
        network: BitcoinIndexerRoutes.Network,
        includeWrapped: Boolean
    ): List<BitcoinSpendableUtxo> {
        if (utxos.isEmpty()) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.UTXOS_REQUIRED)
        }
        val outpoints = mutableSetOf<String>()

        return utxos.map { utxo ->
            val normalizedTxid = utxo.txid.trim().lowercase()
            if (!TXID.matches(normalizedTxid)) {
                throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_TXID)
            }
            if (utxo.vout !in 0..MAX_UINT32) {
                throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_VOUT)
            }
            if (utxo.valueSats <= 0 || utxo.valueSats > MAX_SATOSHI) {
                throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_UTXO_VALUE)
            }
            utxo.scriptPubKey?.let(::validateScriptPubKey)
            if (utxo.address != null) {
                BitcoinUtxoSource(utxo.address, utxo.derivationPath).normalized(network, includeWrapped)
            } else if (utxo.isWrapped || !validPath(utxo.derivationPath, network, wrapped = false)) {
                throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_DERIVATION_PATH)
            }

            val outpoint = "$normalizedTxid:${utxo.vout}"
            if (!outpoints.add(outpoint)) {
                throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.DUPLICATE_UTXO)
            }

            utxo.copy(txid = normalizedTxid)
        }
    }

    private fun validateAmount(amountSats: Long, dust: Long) {
        if (amountSats <= 0 || amountSats > MAX_SATOSHI) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_AMOUNT)
        }
        if (amountSats < dust) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.AMOUNT_BELOW_DUST)
        }
    }

    private fun validateFeeRate(feeRateSatPerVbyte: Double) {
        if (!feeRateSatPerVbyte.isFinite() || feeRateSatPerVbyte < BitcoinFeeEstimator.MIN_RELAY_FEE_SAT_PER_VBYTE || feeRateSatPerVbyte > MAX_FEE_RATE_SAT_PER_VBYTE) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_FEE_RATE)
        }
    }

    private fun validateMaxInputs(maxInputs: Int) {
        if (maxInputs <= 0 || maxInputs > DEFAULT_MAX_INPUTS) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_MAX_INPUTS)
        }
    }

    private fun validateScriptPubKey(scriptPubKey: String) {
        if (!SCRIPT_PUBKEY.matches(scriptPubKey.trim())) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_SCRIPT_PUBKEY)
        }
    }

    private fun estimateFee(
        selected: List<BitcoinSpendableUtxo>,
        outputCount: Int,
        feeRateSatPerVbyte: Double,
        recipientType: BitcoinPaymentAddress.Type
    ): Long {
        val size = estimateP2wpkhTransactionVSize(selected.size, outputCount, selected.count { it.isWrapped }) +
            recipientType.outputBytes - P2WPKH_OUTPUT_VBYTES
        val fee = ceil(size * feeRateSatPerVbyte)
        if (!fee.isFinite() || fee <= 0 || fee > Long.MAX_VALUE) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_FEE_RATE)
        }

        return fee.toLong()
    }

    private fun safeAdd(left: Long, right: Long): Long {
        return try {
            addExact(left, right)
        } catch (_: ArithmeticException) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.SATOSHI_OVERFLOW)
        }
    }

    companion object {
        const val BITCOIN_P2WPKH_DUST_SATS = 330L
        const val DEFAULT_MAX_INPUTS = 100
        const val MAX_FEE_RATE_SAT_PER_VBYTE = 10_000.0
        const val MAX_SATOSHI = 2_100_000_000_000_000L
        private const val MAX_UINT32 = 0xffffffffL
        private const val P2WPKH_INPUT_VBYTES = 68
        // P2SH-P2WPKH adds a one-byte push and the 22-byte witness program to scriptSig.
        private const val WRAPPED_SCRIPT_SIG_BYTES = 23
        private const val P2WPKH_OUTPUT_VBYTES = 31
        private const val TX_OVERHEAD_VBYTES = 11

        private val SCRIPT_PUBKEY = Regex("^(?:[0-9a-fA-F]{2})+$")
        private val TXID = Regex("^[0-9a-f]{64}$", RegexOption.IGNORE_CASE)
        private val UTXO_ORDER = compareByDescending<BitcoinSpendableUtxo> { it.valueSats }
            .thenBy { it.txid.lowercase() }
            .thenBy { it.vout }
    }
}

private fun validPath(path: String?, network: BitcoinIndexerRoutes.Network, wrapped: Boolean): Boolean {
    if (path == null) return !wrapped
    val keyNetwork = when (network) {
        BitcoinIndexerRoutes.Network.Mainnet -> BitcoinKeyDerivation.Network.Mainnet
        BitcoinIndexerRoutes.Network.Testnet -> BitcoinKeyDerivation.Network.Testnet
    }
    return BitcoinKeyDerivation.isSpendingPath(path, keyNetwork, wrapped)
}

data class BitcoinUtxoSource(
    val address: String,
    val derivationPath: String? = null
) {
    internal val isWrapped get() = derivationPath?.startsWith("m/49'/") == true

    /** Validate the path and consent before sending this address to any indexer. */
    internal fun normalized(network: BitcoinIndexerRoutes.Network, includeWrapped: Boolean): BitcoinUtxoSource {
        val decoded = try {
            BitcoinPaymentAddress.decode(address, network)
        } catch (_: IllegalArgumentException) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_SOURCE_ADDRESS)
        }
        val wrapped = decoded.type == BitcoinPaymentAddress.Type.P2SH
        if (decoded.type != BitcoinPaymentAddress.Type.P2WPKH && !(includeWrapped && wrapped)) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_SOURCE_ADDRESS)
        }
        if (!validPath(derivationPath, network, wrapped)) {
            throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.INVALID_DERIVATION_PATH)
        }
        return copy(address = decoded.address)
    }
}

data class BitcoinSpendableUtxo(
    val address: String? = null,
    val derivationPath: String? = null,
    val scriptPubKey: String? = null,
    val txid: String,
    val valueSats: Long,
    val vout: Long
) {
    internal val isWrapped get() = derivationPath?.startsWith("m/49'/") == true

    internal val coin get() = BitcoinCoin(txid.trim().lowercase(), vout)
}

data class BitcoinUtxoSelectionResult(
    val selectedUtxos: List<BitcoinSpendableUtxo>,
    val inputTotalSats: Long,
    val feeSats: Long,
    val changeAddress: String?,
    val changeSats: Long,
    val absorbedDustSats: Long
)

class BitcoinUtxoSelectionException(
    val code: Code
) : IllegalArgumentException(code.name) {
    enum class Code {
        AMOUNT_BELOW_DUST,
        DUPLICATE_UTXO,
        INSUFFICIENT_FUNDS,
        INVALID_AMOUNT,
        INVALID_CHANGE_ADDRESS,
        INVALID_DERIVATION_PATH,
        INVALID_FEE_RATE,
        INVALID_INPUT_COUNT,
        INVALID_MAX_INPUTS,
        INVALID_OUTPUT_COUNT,
        INVALID_SCRIPT_PUBKEY,
        INVALID_SOURCE_ADDRESS,
        INVALID_TXID,
        INVALID_UTXO_VALUE,
        INVALID_VOUT,

        /** A coin that the payment has to spend, so that an earlier one can't be mined beside it, is not offered. */
        REQUIRED_COIN_UNAVAILABLE,
        SATOSHI_OVERFLOW,
        TOO_MANY_INPUTS_REQUIRED,
        UTXOS_REQUIRED
    }
}
