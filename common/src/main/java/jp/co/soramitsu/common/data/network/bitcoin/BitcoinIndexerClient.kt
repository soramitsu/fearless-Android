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

    /** The newest confirmed payments without pending ones. [transactions] after the last of them does not overlap. */
    suspend fun confirmedTransactions(
        address: String,
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null
    ): List<BitcoinEsploraTransaction> = throw UnsupportedOperationException()

    suspend fun feeEstimates(
        network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null
    ): Map<String, Double>

    /** Asks one service after another for a transaction until one has it. That none has it never proves that a payment failed. */
    suspend fun lookUpTransaction(txid: String, network: BitcoinIndexerRoutes.Network = BitcoinIndexerRoutes.Network.Mainnet,
        baseUrl: String? = null): BitcoinTransactionLook = error("Bitcoin transaction status is unavailable")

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

/** What the services said about one transaction when each of them was asked once. */
data class BitcoinTransactionLook(
    /** As the first service that has the transaction shows it, in its mempool or in a block. */
    val status: BitcoinEsploraTxStatus? = null,

    /** How many services said themselves that they have no such transaction. */
    val absent: Int = 0,

    /** How many gave no answer: a failure, an answer that says something else, or a service that is left out after one. */
    val unanswered: Int = 0
)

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
