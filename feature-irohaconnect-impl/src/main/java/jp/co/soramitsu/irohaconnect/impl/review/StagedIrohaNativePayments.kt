package jp.co.soramitsu.irohaconnect.impl.review

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import jp.co.soramitsu.irohaconnect.api.IrohaNativePayments
import jp.co.soramitsu.irohaconnect.api.IrohaNativePayments.Payment
import jp.co.soramitsu.irohaconnect.api.IrohaNativePayments.Signed
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectEncoding
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfile
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfiles
import jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec.Request
import jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec.Terms
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Preflight fetches public ledger facts only and never transmits addresses or amounts. */
internal class StagedIrohaNativePayments(
    private val read: suspend (String) -> JsonObject = PublicLedgerFacts::get,
    private val clock: () -> Long = System::currentTimeMillis
) : IrohaNativePayments {
    override suspend fun quote(payment: Payment): String = review(payment).fee

    override suspend fun prepare(
        payment: Payment,
        approvedFee: String,
        signReviewedDigest: (ByteArray) -> ByteArray
    ): Signed {
        val quote = review(payment)
        require(approvedFee.toBigDecimal().compareTo(quote.fee.toBigDecimal()) == 0)
        val signature = signReviewedDigest(IrohaConnectEncoding.unhex(quote.review.payloadHashHex))
        val signed = IrohaNativeTransferCodec.finalize(quote, facts(profile(payment)), signature, clock())
        return Signed(signed.bytes, signed.transactionHashHex)
    }

    private fun profile(payment: Payment): IrohaConnectProfile {
        val profile = requireNotNull(IrohaConnectProfiles.forPrefix(payment.prefix))
        require(profile.networkId.literal == payment.networkId && profile.nativeAssetDefinition == payment.assetDefinition)
        return profile
    }

    private suspend fun review(payment: Payment): IrohaNativeTransferCodec.Quote {
        val terms = facts(profile(payment))
        val expected = IrohaConnectTransactionExpectation(payment.networkId, payment.prefix, payment.authority, payment.publicKeyHex)
        val quote = IrohaNativeTransferCodec.quote(Request(expected, payment.destination, payment.amount, clock()), terms)
        require(quote.fee.toBigDecimal().signum() > 0)
        return quote
    }

    /** Native wallets join a pre-existing relay session. The public relay does not expose a status endpoint. */
    internal suspend fun verifyMinamotoRelay(): Boolean {
        val profile = IrohaConnectProfiles.nexus
        val ledger = read(profile.toriiBaseUrl.trimEnd('/') + "/v1/accounts/capabilities")
        return ledger.text("network_id") == profile.networkId.literal && ledger.integer("network_prefix") == profile.networkPrefix
    }

    private suspend fun facts(profile: IrohaConnectProfile): Terms {
        val origin = profile.toriiBaseUrl.trimEnd('/')
        val ledger = read("$origin/v1/accounts/capabilities")
        require(ledger.text("network_id") == profile.networkId.literal && ledger.integer("network_prefix") == profile.networkPrefix)
        val node = read("$origin/v1/node/capabilities")
        val asset = read("$origin/v1/assets/definitions/xor%23universal")
        require(asset.text("alias") == "xor#universal")
        val root = read("$origin/v1/parameters").getAsJsonObject("custom").getAsJsonObject("root_fees_v1")
        require(root.text("id") == "root_fees_v1")
        val fees = root.getAsJsonObject("payload")
        return Terms(
            ledger.text("network_id"), ledger.integer("network_prefix"), node.integer("data_model_version"),
            node.text("signed_transaction_schema_hash_hex"), asset.text("id"), asset.getAsJsonObject("spec").integer("scale"),
            fees.text("fee_asset_id"), fees.text("base_fee"), fees.text("per_byte_fee"), fees.text("per_instruction_fee"),
            fees.text("per_gas_unit_fee")
        )
    }

    private fun JsonObject.text(key: String) = getAsJsonPrimitive(key).also { require(it.isString) }.asString
    private fun JsonObject.integer(key: String) = getAsJsonPrimitive(key).also { require(it.isNumber) }.asString.toInt()

    private object PublicLedgerFacts {
        private const val MAX_RESPONSE_BYTES = 1024L * 1024L
        private val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

        suspend fun get(url: String): JsonObject = withContext(Dispatchers.IO) {
            val request = okhttp3.Request.Builder().url(url).header("Accept", "application/json").get().build()
            client.newCall(request).execute().use {
                require(it.isSuccessful && it.request.url.isHttps)
                val body = requireNotNull(it.body)
                require(body.contentType()?.subtype == "json")
                val source = body.source()
                require(!source.request(MAX_RESPONSE_BYTES + 1))
                JsonParser.parseString(source.readUtf8()).asJsonObject
            }
        }
    }
}
