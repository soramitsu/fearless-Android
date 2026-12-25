package jp.co.soramitsu.irohaconnect.impl.review

/** Why a `SignRequestTx` was refused; mirrors the browser wallet's `IrohaConnectTransactionErrorCode`. */
enum class IrohaConnectTransactionErrorCode(val resultCode: String) {
    UNSUPPORTED_TRANSACTION("UNSUPPORTED_TRANSACTION"),
    INVALID_TRANSACTION("INVALID_TRANSACTION"),
    WRONG_NETWORK("WRONG_NETWORK"),
    WRONG_AUTHORITY("WRONG_ACCOUNT")
}

class IrohaConnectTransactionException(val code: IrohaConnectTransactionErrorCode, val detail: String) :
    Exception("${code.name}: $detail")

data class IrohaConnectReviewAsset(val definitionId: String, val symbol: String? = null)

data class IrohaConnectReviewFeeLimit(
    /** `nexus` or `pipelineGas`. */
    val kind: String,
    val asset: IrohaConnectReviewAsset,
    val maxAmount: String
)

data class IrohaConnectReviewFee(
    /** `authority` or `sponsor`. */
    val payer: String,
    val program: String? = null,
    val programRevision: String? = null,
    val chargeLimits: List<IrohaConnectReviewFeeLimit>,
    val gasLimit: String?
)

data class IrohaConnectReviewTransfer(
    val asset: IrohaConnectReviewAsset,
    val scope: String?,
    val quantity: String,
    val destination: String
)

/** `RecordSccpMessage`: Taira locks the authority's XOR, and the bridge pays it out on TON Testnet. */
data class IrohaConnectReviewBridge(
    /** The message names no asset. The route from Taira to TON Testnet carries Taira's XOR. */
    val asset: IrohaConnectReviewAsset,
    val quantity: String,
    /** The raw TON address, `0:` and the account's 32 bytes in hex. */
    val recipient: String,
    /** The ledger refuses the transfer when the route has moved on to another revision. */
    val routeRevision: String
)

data class IrohaConnectReviewContractCall(
    val contractAddress: String,
    val entrypoint: String,
    val codeHashHex: String,
    val argumentBytes: Int?,
    val argumentsSha256: String?
)

/** Every signature-bound field of one reviewed payload, decoded for display. */
data class IrohaConnectTransactionReview(
    val kind: Kind,
    val authority: String,
    val networkId: String,
    val payloadBytes: Int,
    val payloadHashHex: String,
    val creationTimeMs: String,
    val ttlMs: String?,
    val nonce: String?,
    val fee: IrohaConnectReviewFee,
    /** Metadata JSON with control and bidirectional characters escaped, or null when empty. */
    val metadata: String?,
    val transfer: IrohaConnectReviewTransfer? = null,
    val calls: List<IrohaConnectReviewContractCall>? = null,
    val bridge: IrohaConnectReviewBridge? = null
) {
    enum class Kind(val wireName: String) { TRANSFER("transfer"), CONTRACT_CALLS("contract-calls"), BRIDGE("bridge") }
}

class ReviewedIrohaConnectTransaction(
    val review: IrohaConnectTransactionReview,
    /** The marked Blake2b-256 payload hash the account key signs. */
    val payloadHash: ByteArray
)

data class IrohaConnectTransactionExpectation(
    val networkIdLiteral: String,
    val networkPrefix: Int,
    val authority: String,
    val signingPublicKeyHex: String
)

private const val MAX_BRIDGE_TTL_MS = 3_600_000L
private const val MAX_CLOCK_SKEW_MS = 30_000L

/** Cut off a bridge request at the earlier of the approval timer and the expiry encoded by the dApp. */
internal fun IrohaConnectTransactionReview.approvalDeadline(now: Long, windowMs: Long): Long? {
    val localDeadline = now + windowMs
    if (kind != IrohaConnectTransactionReview.Kind.BRIDGE) return localDeadline
    val created = creationTimeMs.toLongOrNull()
    val lifetime = ttlMs?.toLongOrNull()
    if (created == null || created !in 1..(now + MAX_CLOCK_SKEW_MS) || lifetime == null || lifetime !in 1..MAX_BRIDGE_TTL_MS) {
        return null
    }
    return minOf(localDeadline, created + lifetime).takeIf { it > now }
}
