package jp.co.soramitsu.irohaconnect.impl.review

import jp.co.soramitsu.common.utils.IrohaDataModel
import jp.co.soramitsu.common.utils.IrohaKeyAlgorithm
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectCrypto
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectEncoding
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfile
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfiles
import jp.co.soramitsu.irohaconnect.impl.protocol.NoritoBytes
import java.math.BigDecimal

/**
 * Offline codec for the staged native payment path. No key access, transport or production binding.
 * The app keeps its unavailable signer until the separate Android activation checks pass.
 */
internal object IrohaNativeTransferCodec {
    private const val FRAME_HEADER_BYTES = 40
    private const val GAS_UNITS = 180L

    // Writing an account's key to the ledger: 64, and one for each of the 79 bytes of an Ed25519 controller.
    private const val KEY_RECORD_GAS_UNITS = 143L
    private const val TTL_MS = 60_000L
    private const val MAX_REFINEMENTS = 4
    private const val SCHEMA = "7ab5ff9c572efb316deac478f19209c5"
    private const val NATIVE_ASSET_SCALE = 9
    private val decimal = Regex("(0|[1-9][0-9]{0,153})(\\.[0-9]{1,9})?")

    /**
     * Caller supplies wire and asset facts from the same pinned Torii origin, plus root_fees_v1. An account ID of data
     * model 5 does not hold its key: until [senderKeyRecorded], the sender's next transaction writes the key and pays for it.
     */
    data class Terms(
        val networkId: String,
        val prefix: Int,
        val dataModelVersion: Int,
        val signedTransactionSchema: String,
        val assetDefinition: String,
        val scale: Int,
        val feeAssetDefinition: String,
        val baseFee: String,
        val perByteFee: String,
        val perInstructionFee: String,
        val perGasUnitFee: String,
        val senderKeyRecorded: Boolean
    )

    data class Request(
        val expected: IrohaConnectTransactionExpectation,
        val destination: String,
        val amount: String,
        val creationTimeMs: Long
    )

    class Quote internal constructor(
        internal val request: Request,
        val review: IrohaConnectTransactionReview,
        val fee: String,
        val frameBytes: Int
    )

    class Signed(val bytes: ByteArray, val transactionHashHex: String)

    /** The fee cap changes the signed payload length. Require a stable fee before exposing a review. */
    fun quote(request: Request, terms: Terms): Quote {
        val expected = request.expected
        val profile = requireNotNull(IrohaConnectProfiles.forPrefix(expected.networkPrefix))
        require(expected.networkIdLiteral == profile.networkId.literal && terms.networkId == expected.networkIdLiteral)
        require(
            terms.prefix == profile.networkPrefix &&
                terms.dataModelVersion == profile.dataModel.version &&
                terms.signedTransactionSchema == SCHEMA
        )
        require(
            terms.assetDefinition == profile.nativeAssetDefinition &&
                terms.scale == NATIVE_ASSET_SCALE &&
                terms.feeAssetDefinition == terms.assetDefinition
        )
        val amount = units(request.amount)
        require(amount.signum() > 0)
        // The node refuses a limit without the key's gas. A key is never removed, so the fee cannot rise after this read.
        val writesKey = profile.dataModel == IrohaDataModel.COMMITTED && !terms.senderKeyRecorded
        val gas = GAS_UNITS + if (writesKey) KEY_RECORD_GAS_UNITS else 0L
        val fixed = units(terms.baseFee) + units(terms.perInstructionFee) + units(terms.perGasUnitFee) * BigDecimal.valueOf(gas)
        val perByte = units(terms.perByteFee)
        val witnessBytes = authorityWitness(profile, IrohaConnectEncoding.unhex(expected.signingPublicKeyHex))?.size ?: 0
        var fee = fixed
        repeat(MAX_REFINEMENTS) {
            val payload = payload(request, amount, fee)
            val frameBytes = FRAME_HEADER_BYTES + payload.size + witnessBytes
            val next = fixed + perByte * BigDecimal.valueOf(frameBytes.toLong())
            if (fee.compareTo(next) == 0) {
                val review = IrohaConnectTransactionReviewer.review(payload, expected).review
                val limit = review.fee.chargeLimits.single()
                require(limit.asset.definitionId == terms.feeAssetDefinition && limit.maxAmount.toBigDecimal().compareTo(fee) == 0)
                return Quote(request, review, limit.maxAmount, frameBytes)
            }
            fee = next
        }
        throw IllegalArgumentException("No stable native transfer fee")
    }

    /** Only packages a verified, externally supplied signature for the exact unexpired review. */
    fun finalize(
        approved: Quote,
        freshTerms: Terms,
        signature: ByteArray,
        nowMs: Long
    ): Signed {
        val request = approved.request
        require(nowMs >= request.creationTimeMs && nowMs - request.creationTimeMs < TTL_MS)
        val current = quote(request, freshTerms)
        require(current.review == approved.review && current.fee == approved.fee && current.frameBytes == approved.frameBytes)
        val payload = payload(request, units(request.amount), units(current.fee))
        val key = IrohaConnectEncoding.unhex(request.expected.signingPublicKeyHex)
        val hash = IrohaConnectCrypto.irohaHash(payload)
        val signed = signature.copyOf()
        require(IrohaConnectCrypto.ed25519Verify(key, hash, signed))
        val signatureBytes = NoritoBytes.concat(signed.map { NoritoBytes.compactField(byteArrayOf(it)) })
        val vector = NoritoBytes.u64(signed.size.toLong()) + signatureBytes
        val profile = requireNotNull(IrohaConnectProfiles.forPrefix(request.expected.networkPrefix))
        val fields = listOfNotNull(NoritoBytes.compactField(vector), payload, byteArrayOf(0), authorityWitness(profile, key))
        val bytes = byteArrayOf(1) + NoritoBytes.compactStruct(fields)
        val intentHash = IrohaConnectCrypto.irohaHash(NoritoBytes.u32(0) + NoritoBytes.compactField(payload))
        return Signed(bytes, IrohaConnectEncoding.hex(intentHash))
    }

    // An address of data model 5 does not contain its key, so the transaction states it: outside the signed bytes, and
    // inside the bytes a per-byte fee is charged for. `AuthorityWitness::Single` is the enum tag, the key's suite and
    // the key's bytes. Null on data model 4, whose transactions have no such field.
    private fun authorityWitness(profile: IrohaConnectProfile, publicKey: ByteArray): ByteArray? =
        if (profile.dataModel == IrohaDataModel.KEYED) {
            null
        } else {
            NoritoBytes.concat(
                NoritoBytes.u32(0),
                NoritoBytes.compactField(NoritoBytes.u32(IrohaKeyAlgorithm.ED25519.wireTag.toLong())),
                NoritoBytes.compactField(NoritoBytes.field(publicKey))
            )
        }

    private fun payload(
        request: Request,
        amount: BigDecimal,
        fee: BigDecimal
    ) = IrohaConnectTransactionReviewer.encodeNativeTransfer(
        request.expected, request.destination, amount, fee, request.creationTimeMs, TTL_MS
    )

    private fun units(value: String): BigDecimal {
        require(decimal.matches(value))
        return BigDecimal(value)
    }
}
