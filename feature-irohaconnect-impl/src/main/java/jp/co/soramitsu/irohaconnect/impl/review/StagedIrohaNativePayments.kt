package jp.co.soramitsu.irohaconnect.impl.review

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiRoutes
import jp.co.soramitsu.common.utils.IrohaDataModel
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

/** Preflight fetches public ledger facts. It sends the sender's address to a verified ledger, and never a recipient or an amount. */
internal class StagedIrohaNativePayments(
    private val find: suspend (String) -> JsonObject? = PublicLedgerFacts::find,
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
        val signed = IrohaNativeTransferCodec.finalize(quote, facts(payment), signature, clock())
        return Signed(signed.bytes, signed.transactionHashHex)
    }

    private fun profile(payment: Payment): IrohaConnectProfile {
        val profile = requireNotNull(IrohaConnectProfiles.forPrefix(payment.prefix))
        require(profile.networkId.literal == payment.networkId && profile.nativeAssetDefinition == payment.assetDefinition)
        return profile
    }

    private suspend fun review(payment: Payment): IrohaNativeTransferCodec.Quote {
        val terms = facts(payment)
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

    private suspend fun read(url: String): JsonObject = requireNotNull(find(url))

    private suspend fun facts(payment: Payment): Terms {
        val profile = profile(payment)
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
            fees.text("per_gas_unit_fee"), senderKeyRecorded(profile, payment.authority, origin)
        )
    }

    private suspend fun senderKeyRecorded(
        profile: IrohaConnectProfile,
        sender: String,
        origin: String
    ): Boolean {
        // An address of data model 4 holds the key. A ledger that does not know the account yet has no key of it either.
        if (profile.dataModel == IrohaDataModel.KEYED) return true
        val account = find(IrohaToriiRoutes.accountUrl(sender, origin))
        return account?.getAsJsonObject("controller")?.text("status") == "recorded"
    }

    private fun JsonObject.text(key: String) = getAsJsonPrimitive(key).also { require(it.isString) }.asString
    private fun JsonObject.integer(key: String) = getAsJsonPrimitive(key).also { require(it.isNumber) }.asString.toInt()

    private object PublicLedgerFacts {
        private const val MAX_RESPONSE_BYTES = 1024L * 1024L
        private const val HTTP_NOT_FOUND = 404
        private val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

        /** Null when the ledger answers that it does not know the resource. */
        suspend fun find(url: String): JsonObject? = withContext(Dispatchers.IO) {
            val request = okhttp3.Request.Builder().url(url).header("Accept", "application/json").get().build()
            client.newCall(request).execute().use {
                if (it.code == HTTP_NOT_FOUND) return@withContext null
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
