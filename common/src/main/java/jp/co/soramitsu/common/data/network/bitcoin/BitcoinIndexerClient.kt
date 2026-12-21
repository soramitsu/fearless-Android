package jp.co.soramitsu.common.data.network.bitcoin

interface BitcoinIndexerClient {
    suspend fun address(
        address: String,
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null
    ): BitcoinEsploraAddress

    suspend fun utxos(
        address: String,
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null
    ): List<BitcoinEsploraUtxo>

    suspend fun transactions(
        address: String,
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null,
        lastSeenTxid: String? = null,
        mempool: Boolean = false
    ): List<BitcoinEsploraTransaction>

    suspend fun feeEstimates(
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null
    ): Map<String, Double>

    /** Reads a known transaction; null is absence, never proof that an earlier payment failed. */
    suspend fun transactionStatus(txid: String, network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null): BitcoinEsploraTxStatus? = error("Bitcoin transaction status is unavailable")

    /** Who spent output [vout] of [txid], if anyone. */
    suspend fun outspend(txid: String, vout: Long, network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null): BitcoinEsploraOutspend = error("Bitcoin output status is unavailable")

    /** Offers the signed bytes to one service after another until one takes them, else fails with [BitcoinBroadcastFailure]. */
    suspend fun broadcastTransaction(
        txHex: String,
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null
    ): String
}

/** No service said that it took the transaction. [outcome] is judged over every service that was asked. */
class BitcoinBroadcastFailure(val outcome: Outcome, cause: Throwable? = null) : IllegalStateException(outcome.name, cause) {
    enum class Outcome {
        /** No service received it: no connection was made, or the request was turned away unread. */
        NOT_SENT,

        /** At least one service refused it, and none can have taken it. */
        REFUSED,

        /** A service may have taken it: a timeout, a server error, an unreadable reply, or it already had it. */
        AMBIGUOUS
    }
}
