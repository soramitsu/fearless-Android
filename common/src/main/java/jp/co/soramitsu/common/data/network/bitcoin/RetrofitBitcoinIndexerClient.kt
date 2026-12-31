package jp.co.soramitsu.common.data.network.bitcoin

import com.google.gson.JsonParseException
import java.io.IOException
import jp.co.soramitsu.common.data.network.WalletProviderPool
import jp.co.soramitsu.common.data.network.neverConnected
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.HttpException

/** Esplora client with network-scoped sticky failover and bounded rate-limit cooldowns. */
class RetrofitBitcoinIndexerClient(
    private val api: BitcoinIndexerApi,
    private val providers: WalletProviderPool = WalletProviderPool()
) : BitcoinIndexerClient {
    override suspend fun address(address: String, network: BitcoinIndexerRoutes.Network, baseUrl: String?): BitcoinEsploraAddress =
        read(network, baseUrl) { api.getAddress(BitcoinIndexerRoutes.addressUrl(address, network, it)) }

    override suspend fun utxos(address: String, network: BitcoinIndexerRoutes.Network, baseUrl: String?): List<BitcoinEsploraUtxo> =
        read(network, baseUrl) { api.getUtxos(BitcoinIndexerRoutes.utxosUrl(address, network, it)) }

    override suspend fun transactions(
        address: String,
        network: BitcoinIndexerRoutes.Network,
        baseUrl: String?,
        lastSeenTxid: String?,
        mempool: Boolean
    ): List<BitcoinEsploraTransaction> = read(network, baseUrl) {
        api.getTransactions(BitcoinIndexerRoutes.transactionsUrl(address, network, it, lastSeenTxid, mempool))
    }

    override suspend fun confirmedTransactions(
        address: String,
        network: BitcoinIndexerRoutes.Network,
        baseUrl: String?
    ): List<BitcoinEsploraTransaction> = read(network, baseUrl) {
        api.getTransactions(BitcoinIndexerRoutes.confirmedTransactionsUrl(address, network, it))
    }

    override suspend fun feeEstimates(network: BitcoinIndexerRoutes.Network, baseUrl: String?): Map<String, Double> =
        read(network, baseUrl) { api.getFeeEstimates(BitcoinIndexerRoutes.feeEstimatesUrl(network, it)) }

    /** A service that refuses a read, or answers with something else than Esplora's JSON, leaves it to the next one. */
    private suspend fun <T> read(network: BitcoinIndexerRoutes.Network, baseUrl: String?, request: suspend (String) -> T): T =
        providers.execute(
            endpoints(network, baseUrl),
            isTransient = { it is HttpException || it is JsonParseException },
            operation = request
        )

    override suspend fun lookUpTransaction(txid: String, network: BitcoinIndexerRoutes.Network, baseUrl: String?): BitcoinTransactionLook {
        require(BitcoinIndexerRoutes.normalizeTxid(txid) == txid)
        var absent = 0
        var unanswered = 0
        for (service in endpoints(network, baseUrl)) {
            try {
                val status = providers.execute(listOf(service), sticky = { false }) { statusAt(it, txid) }
                if (status != null) return BitcoinTransactionLook(status, absent, unanswered)
                absent++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                unanswered++
            }
        }
        return BitcoinTransactionLook(null, absent, unanswered)
    }

    /** The status of a transaction that [service] has, or null when it says that it has none. */
    private suspend fun statusAt(service: String, txid: String): BitcoinEsploraTxStatus? = try {
        // Never "/status": for a transaction that it does not have a service answers that with 200, unconfirmed.
        val transaction = api.getTransaction("$service/tx/$txid")
        require(transaction.txid == txid && (!transaction.status.confirmed || transaction.status.namesItsBlock()))
        transaction.status
    } catch (error: HttpException) {
        // Any address can answer 404. Only a service that knows the question says what it did not find.
        if (error.code() == HTTP_NOT_FOUND && error.reason().orEmpty().contains(NOT_FOUND, ignoreCase = true)) null else throw error
    }

    private fun HttpException.reason(): String? = try { response()?.errorBody()?.string() } catch (_: IOException) { null }

    override suspend fun outspend(txid: String, vout: Long, network: BitcoinIndexerRoutes.Network, baseUrl: String?): BitcoinEsploraOutspend {
        require(BitcoinIndexerRoutes.normalizeTxid(txid) == txid && vout >= 0)
        return read(network, baseUrl) { endpoint ->
            api.getOutspend("$endpoint/tx/$txid/outspend/$vout").also { outspend ->
                require(!outspend.spent || BitcoinIndexerRoutes.normalizeTxid(requireNotNull(outspend.txid)) == outspend.txid)
                require(outspend.status?.confirmed != true || outspend.status.namesItsBlock())
            }
        }
    }

    private fun BitcoinEsploraTxStatus.namesItsBlock() =
        blockHeight != null && blockHeight >= 0 && blockHash?.matches(Regex("^[0-9a-f]{64}$")) == true

    override suspend fun broadcastTransaction(txHex: String, network: BitcoinIndexerRoutes.Network, baseUrl: String?): String {
        // A fallback may only resubmit these exact signed bytes, never rebuild a transaction.
        val body = BitcoinIndexerRoutes.normalizeBroadcastTransactionBody(txHex).encodeToByteArray().toRequestBody(TEXT_PLAIN_MEDIA_TYPE)
        var mayHaveReachedNode = false
        var refusedByNode = false
        return try {
            providers.execute(endpoints(network, baseUrl), isTransient = { it is Refused }, coolsDown = { it !is Refused }) { endpoint ->
                try {
                    api.broadcastTransaction(BitcoinIndexerRoutes.broadcastTransactionUrl(network, endpoint), body)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    when (attemptOutcome(error)) {
                        BitcoinBroadcastFailure.Outcome.AMBIGUOUS -> mayHaveReachedNode = true
                        BitcoinBroadcastFailure.Outcome.REFUSED -> {
                            refusedByNode = true
                            // Another service may still take it, or know that it is out already.
                            throw Refused(error)
                        }
                        BitcoinBroadcastFailure.Outcome.NOT_SENT -> Unit
                    }
                    throw error
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw BitcoinBroadcastFailure(
                when {
                    mayHaveReachedNode -> BitcoinBroadcastFailure.Outcome.AMBIGUOUS
                    refusedByNode -> BitcoinBroadcastFailure.Outcome.REFUSED
                    else -> BitcoinBroadcastFailure.Outcome.NOT_SENT
                },
                error
            )
        }
    }

    private class Refused(cause: Throwable) : Exception(cause)

    /** Whether a failed attempt can have delivered the bytes to a node. Whatever does not disprove it is ambiguous. */
    private fun attemptOutcome(error: Exception): BitcoinBroadcastFailure.Outcome = when {
        error is HttpException && error.code() == HTTP_TOO_MANY_REQUESTS -> BitcoinBroadcastFailure.Outcome.NOT_SENT
        error is HttpException && error.code() in HTTP_CLIENT_ERRORS && error.code() != HTTP_REQUEST_TIMEOUT && !nodeAlreadyHasIt(error) ->
            BitcoinBroadcastFailure.Outcome.REFUSED
        error.neverConnected() -> BitcoinBroadcastFailure.Outcome.NOT_SENT
        else -> BitcoinBroadcastFailure.Outcome.AMBIGUOUS
    }

    /**
     * Bitcoin Core also refuses a transaction it holds ("txn-already-in-mempool", "Transaction already in block chain",
     * "txn-same-nonwitness-data-in-mempool"). The payment is out then; a reason that cannot be read may be one of these.
     */
    private fun nodeAlreadyHasIt(error: HttpException): Boolean {
        val reason = error.reason() ?: return true
        return ALREADY_KNOWN.any { reason.contains(it, ignoreCase = true) }
    }

    private fun endpoints(network: BitcoinIndexerRoutes.Network, baseUrl: String?): List<String> {
        val primary = BitcoinIndexerRoutes.normalizeBaseUrl(baseUrl ?: BitcoinIndexerRoutes.baseUrl(network))
        val alternate = if (network == BitcoinIndexerRoutes.Network.Mainnet) {
            "https://mempool.space/api"
        } else {
            "https://mempool.space/testnet/api"
        }
        val publicPool = listOf(BitcoinIndexerRoutes.baseUrl(network), alternate)
        // An explicit provider is a distinct trust/chain boundary unless it is an exact member of
        // this network's public pool. Regtest often shares testnet address encoding, even over TLS.
        return if (primary in publicPool) listOf(primary, *publicPool.toTypedArray()).distinct() else listOf(primary)
    }

    private companion object {
        val TEXT_PLAIN_MEDIA_TYPE = "text/plain".toMediaType()
        val HTTP_CLIENT_ERRORS = 400..499
        const val HTTP_NOT_FOUND = 404
        const val HTTP_REQUEST_TIMEOUT = 408
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val NOT_FOUND = "transaction not found"
        val ALREADY_KNOWN = listOf("already", "same-nonwitness-data")
    }
}
