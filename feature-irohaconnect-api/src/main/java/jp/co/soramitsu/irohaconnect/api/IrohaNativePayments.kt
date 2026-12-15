package jp.co.soramitsu.irohaconnect.api

/** SDK-independent boundary for a reviewed native XOR transfer. No key material crosses this boundary. */
interface IrohaNativePayments {
    data class Payment(
        val networkId: String,
        val prefix: Int,
        val authority: String,
        val publicKeyHex: String,
        val destination: String,
        val amount: String,
        val assetDefinition: String
    )

    class Signed(val bytes: ByteArray, val hashHex: String)

    suspend fun quote(payment: Payment): String

    suspend fun prepare(
        payment: Payment,
        approvedFee: String,
        signReviewedDigest: (ByteArray) -> ByteArray
    ): Signed
}
