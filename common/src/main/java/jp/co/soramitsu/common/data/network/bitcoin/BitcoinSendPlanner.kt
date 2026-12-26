package jp.co.soramitsu.common.data.network.bitcoin

class BitcoinSendPlanner(
    private val client: BitcoinIndexerClient,
    private val feeEstimator: BitcoinFeeEstimator = BitcoinFeeEstimator(client),
    private val utxoSelector: BitcoinUtxoSelector = BitcoinUtxoSelector()
) {
    /**
     * Plans a payment that spends at least one coin of each set of [requiredCoins], for a fixed amount and for
     * [sendMax]. Without one of each it fails with [BitcoinUtxoSelectionException.Code.REQUIRED_COIN_UNAVAILABLE].
     */
    suspend fun plan(
        amountSats: Long,
        sources: List<BitcoinUtxoSource>,
        recipientAddress: String,
        changeAddress: String? = null,
        feeRateSatPerVbyte: Double? = null,
        feeTargetBlocks: Int = BitcoinFeeEstimator.DEFAULT_TARGET_BLOCKS,
        includeUnconfirmed: Boolean = false,
        maxInputs: Int = BitcoinUtxoSelector.DEFAULT_MAX_INPUTS,
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null,
        sendMax: Boolean = false,
        includeWrapped: Boolean = false,
        requiredCoins: List<Set<BitcoinCoin>> = emptyList(),
        requireCurrent: suspend () -> Unit = {}
    ): BitcoinSendPlan {
        if (sources.isEmpty()) requireNoneRequired(requiredCoins)
        val normalizedSources = normalizeSources(sources, network, includeWrapped)
        val recipient = try {
            BitcoinPaymentAddress.decode(recipientAddress, network)
        } catch (_: IllegalArgumentException) {
            throw BitcoinSendPlannerException(BitcoinSendPlannerException.Code.INVALID_RECIPIENT_ADDRESS)
        }
        val normalizedChange = if (sendMax && changeAddress == null) null else normalizeAddress(
            changeAddress ?: normalizedSources.firstOrNull { !it.isWrapped }?.address
                ?: throw BitcoinSendPlannerException(BitcoinSendPlannerException.Code.INVALID_CHANGE_ADDRESS),
            network,
            BitcoinSendPlannerException.Code.INVALID_CHANGE_ADDRESS
        )
        requireCurrent()
        val resolvedFeeRate = feeRateSatPerVbyte ?: feeEstimator.estimate(
            network = network,
            baseUrl = baseUrl,
            targetBlocks = feeTargetBlocks
        ).feeRateSatPerVbyte
        validateFeeRate(resolvedFeeRate)

        val spendableUtxos = normalizedSources.flatMap { source ->
            requireCurrent()
            utxoSelector.spendableUtxos(
                source = source,
                utxos = client.utxos(source.address, network, baseUrl),
                network = network,
                includeUnconfirmed = includeUnconfirmed,
                includeWrapped = includeWrapped
            )
        }

        requireCurrent()
        if (spendableUtxos.isEmpty()) {
            requireNoneRequired(requiredCoins)
            throw BitcoinSendPlannerException(BitcoinSendPlannerException.Code.NO_SPENDABLE_UTXOS)
        }

        val selection = if (sendMax) {
            utxoSelector.sweep(spendableUtxos, resolvedFeeRate, maxInputs, recipient.type, network, includeWrapped, requiredCoins)
        } else utxoSelector.select(
            amountSats = amountSats,
            changeAddress = requireNotNull(normalizedChange),
            feeRateSatPerVbyte = resolvedFeeRate,
            maxInputs = maxInputs,
            network = network,
            utxos = spendableUtxos,
            recipientType = recipient.type,
            includeWrapped = includeWrapped,
            requiredCoins = requiredCoins
        )

        return BitcoinSendPlan(
            amountSats = if (sendMax) selection.inputTotalSats - selection.feeSats else amountSats,
            recipientAddress = recipient.address,
            changeAddress = selection.changeAddress,
            feeRateSatPerVbyte = resolvedFeeRate,
            feeTargetBlocks = if (feeRateSatPerVbyte == null) feeTargetBlocks else null,
            includeUnconfirmed = includeUnconfirmed,
            network = network,
            sourceAddresses = normalizedSources.map { it.address },
            selectedUtxos = selection.selectedUtxos,
            inputTotalSats = selection.inputTotalSats,
            feeSats = selection.feeSats,
            changeSats = selection.changeSats,
            absorbedDustSats = selection.absorbedDustSats,
            includeWrapped = includeWrapped
        )
    }

    /** Revalidates the exact reviewed outpoints and values without selecting inputs or estimating fees. */
    suspend fun requireInputsUnchanged(
        plan: BitcoinSendPlan,
        baseUrl: String? = null,
        requireCurrent: suspend () -> Unit = {}
    ) {
        require(plan.selectedUtxos.isNotEmpty() && plan.selectedUtxos.size <= BitcoinUtxoSelector.DEFAULT_MAX_INPUTS)
        val grouped = plan.selectedUtxos.groupBy {
            BitcoinUtxoSource(requireNotNull(it.address), it.derivationPath).normalized(plan.network, plan.includeWrapped)
        }
        for ((source, inputs) in grouped) {
            requireCurrent()
            val available = utxoSelector.spendableUtxos(
                source, client.utxos(source.address, plan.network, baseUrl),
                plan.network, plan.includeUnconfirmed, plan.includeWrapped
            )
            if (inputs.any { expected -> available.none { it.txid == expected.txid && it.vout == expected.vout && it.valueSats == expected.valueSats } }) {
                throw BitcoinSendPlannerException(BitcoinSendPlannerException.Code.REVIEWED_INPUT_CHANGED)
            }
        }
    }

    /** The wallet has nothing to spend. A coin that it had to spend is then the reason to name. */
    private fun requireNoneRequired(requiredCoins: List<Set<BitcoinCoin>>) {
        if (requiredCoins.isNotEmpty()) throw BitcoinUtxoSelectionException(BitcoinUtxoSelectionException.Code.REQUIRED_COIN_UNAVAILABLE)
    }

    private fun normalizeSources(
        sources: List<BitcoinUtxoSource>,
        network: BitcoinIndexerRoutes.Network,
        includeWrapped: Boolean
    ): List<BitcoinUtxoSource> {
        if (sources.isEmpty()) {
            throw BitcoinSendPlannerException(BitcoinSendPlannerException.Code.SOURCES_REQUIRED)
        }
        if (sources.size > MAX_SOURCES) {
            throw BitcoinSendPlannerException(BitcoinSendPlannerException.Code.TOO_MANY_SOURCES)
        }
        val seen = mutableSetOf<String>()

        return sources.map { source ->
            val normalized = try {
                source.normalized(network, includeWrapped)
            } catch (error: BitcoinUtxoSelectionException) {
                val code = if (error.code == BitcoinUtxoSelectionException.Code.INVALID_DERIVATION_PATH) {
                    BitcoinSendPlannerException.Code.INVALID_DERIVATION_PATH
                } else BitcoinSendPlannerException.Code.INVALID_SOURCE_ADDRESS
                throw BitcoinSendPlannerException(code)
            }
            if (!seen.add(normalized.address)) {
                throw BitcoinSendPlannerException(BitcoinSendPlannerException.Code.DUPLICATE_SOURCE_ADDRESS)
            }
            normalized
        }
    }

    private fun normalizeAddress(
        address: String,
        network: BitcoinIndexerRoutes.Network,
        code: BitcoinSendPlannerException.Code
    ): String {
        return try {
            BitcoinIndexerRoutes.normalizeAddress(address, network)
        } catch (_: BitcoinIndexerRoutes.BitcoinIndexerRouteException) {
            throw BitcoinSendPlannerException(code)
        }
    }

    private fun validateFeeRate(feeRateSatPerVbyte: Double) {
        if (!feeRateSatPerVbyte.isFinite() || feeRateSatPerVbyte < BitcoinFeeEstimator.MIN_RELAY_FEE_SAT_PER_VBYTE || feeRateSatPerVbyte > BitcoinFeeEstimator.MAX_FEE_RATE_SAT_PER_VBYTE) {
            throw BitcoinSendPlannerException(BitcoinSendPlannerException.Code.INVALID_FEE_RATE)
        }
    }

    private companion object {
        const val MAX_SOURCES = 100
    }
}

data class BitcoinSendPlan(
    val amountSats: Long,
    val recipientAddress: String,
    val changeAddress: String?,
    val feeRateSatPerVbyte: Double,
    val feeTargetBlocks: Int?,
    val includeUnconfirmed: Boolean,
    val network: BitcoinIndexerRoutes.Network,
    val sourceAddresses: List<String>,
    val selectedUtxos: List<BitcoinSpendableUtxo>,
    val inputTotalSats: Long,
    val feeSats: Long,
    val changeSats: Long,
    val absorbedDustSats: Long,
    val includeWrapped: Boolean = false
)

class BitcoinSendPlannerException(
    val code: Code
) : IllegalArgumentException(code.name) {
    enum class Code {
        REVIEWED_INPUT_CHANGED,
        DUPLICATE_SOURCE_ADDRESS,
        INVALID_CHANGE_ADDRESS,
        INVALID_DERIVATION_PATH,
        INVALID_FEE_RATE,
        INVALID_RECIPIENT_ADDRESS,
        INVALID_SOURCE_ADDRESS,
        NO_SPENDABLE_UTXOS,
        SOURCES_REQUIRED,
        TOO_MANY_SOURCES
    }
}
