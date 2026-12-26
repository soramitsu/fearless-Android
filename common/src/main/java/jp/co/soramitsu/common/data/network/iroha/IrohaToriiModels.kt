package jp.co.soramitsu.common.data.network.iroha

import com.google.gson.JsonElement
import com.google.gson.JsonParseException
import com.google.gson.TypeAdapter
import com.google.gson.annotations.JsonAdapter
import com.google.gson.annotations.SerializedName
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter

data class IrohaAccountCapabilities(
    @SerializedName("network_id") val networkId: String,
    @SerializedName("network_prefix") val networkPrefix: Int
)

data class IrohaNodeCapabilities(
    /** Null when the node does not report it, which no network accepts. */
    @SerializedName("data_model_version") val dataModelVersion: Int? = null
)

data class IrohaAccountListResponse(
    @SerializedName("items")
    val items: List<IrohaAccountListItem>,
    @SerializedName("next_cursor")
    val nextCursor: String? = null
)

/** The account detail endpoint returns account_id. Collection rows keep their id field. */
@JsonAdapter(IrohaAccountDetailsAdapter::class, nullSafe = false)
data class IrohaAccountDetails(val account: IrohaAccountListItem)

class IrohaAccountDetailsAdapter : TypeAdapter<IrohaAccountDetails>() {
    override fun read(reader: JsonReader): IrohaAccountDetails {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) throw JsonParseException("Expected Torii account")
        val seen = mutableSetOf<String>()
        val text = mutableMapOf<String, String>()
        var hasAlias: Boolean? = null
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            if (!seen.add(key)) throw JsonParseException("Duplicate account field")
            if (key == "id") throw JsonParseException("Unexpected collection ID")
            if (reader.peek() == JsonToken.NULL) {
                reader.nextNull()
                continue
            }
            when (key) {
                "account_id", "primary_alias", "primary_alias_name", "primary_alias_dataspace", "primary_alias_domain" -> {
                    if (reader.peek() != JsonToken.STRING) throw JsonParseException("Invalid account text")
                    text[key] = reader.nextString()
                }
                "has_primary_alias" -> {
                    if (reader.peek() != JsonToken.BOOLEAN) throw JsonParseException("Invalid alias flag")
                    hasAlias = reader.nextBoolean()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        val id = text["account_id"]?.takeIf(String::isNotBlank) ?: throw JsonParseException("Missing account ID")
        return IrohaAccountDetails(
            IrohaAccountListItem(
                id = id,
                primaryAlias = text["primary_alias"],
                primaryAliasName = text["primary_alias_name"],
                primaryAliasDataspace = text["primary_alias_dataspace"],
                primaryAliasDomain = text["primary_alias_domain"],
                hasPrimaryAlias = hasAlias
            )
        )
    }

    override fun write(writer: JsonWriter, value: IrohaAccountDetails) {
        throw UnsupportedOperationException("Account details are read only")
    }
}

data class IrohaAccountListItem(
    @SerializedName("id")
    val id: String,
    @SerializedName("primary_alias")
    val primaryAlias: String? = null,
    @SerializedName("primary_alias_name")
    val primaryAliasName: String? = null,
    @SerializedName("primary_alias_dataspace")
    val primaryAliasDataspace: String? = null,
    @SerializedName("primary_alias_domain")
    val primaryAliasDomain: String? = null,
    @SerializedName("has_primary_alias")
    val hasPrimaryAlias: Boolean? = null
)

data class IrohaAccountAssetListResponse(
    @SerializedName("items")
    val items: List<IrohaAccountAssetListItem>,
    @SerializedName("next_cursor")
    val nextCursor: String? = null
)

data class IrohaAccountAssetListItem(
    @SerializedName("account_id")
    val accountId: String? = null,
    @SerializedName("asset")
    val asset: String,
    @SerializedName("asset_id")
    val assetId: String? = null,
    @SerializedName("asset_name")
    val assetName: String? = null,
    @SerializedName("asset_alias")
    val assetAlias: String? = null,
    @SerializedName("quantity")
    val quantity: String,
    @SerializedName("scope")
    val scope: String? = null
)

data class IrohaAssetDefinitionListResponse(
    @SerializedName("items")
    val items: List<IrohaAssetDefinitionListItem>,
    @SerializedName("next_cursor")
    val nextCursor: String? = null
)

data class IrohaAssetDefinitionListItem(
    @SerializedName("id")
    val id: String,
    @SerializedName("name")
    val name: String? = null,
    @SerializedName("alias")
    val alias: String? = null,
    @SerializedName("owned_by")
    val ownedBy: String? = null,
    @SerializedName("metadata")
    val metadata: Map<String, Any?>? = null,
    @SerializedName("alias_binding")
    val aliasBinding: Map<String, Any?>? = null,
    @SerializedName("spec")
    val spec: Map<String, Any?>? = null
)

data class IrohaTransactionSubmissionReceipt(
    @SerializedName("payload")
    val payload: IrohaTransactionSubmissionPayload,
    @SerializedName("signature")
    val signature: Any? = null
)

data class IrohaTransactionSubmissionPayload(
    // New external receipts can omit this legacy alias. A supplied alias must agree with both required hashes.
    @SerializedName("tx_hash")
    val txHash: String? = null,
    @SerializedName("entrypoint_hash")
    val entrypointHash: String,
    @SerializedName("signed_transaction_hash")
    val signedTransactionHash: String? = null,
    @SerializedName("submitted_at_ms")
    val submittedAtMs: Long,
    @SerializedName("submitted_at_height")
    val submittedAtHeight: Long,
    @SerializedName("signer")
    val signer: Any? = null
)

data class IrohaPipelineTransactionStatusResponse(
    @SerializedName("hash")
    val hash: String,
    @SerializedName("status")
    val status: IrohaPipelineTransactionStatus,
    @SerializedName("scope")
    val scope: String,
    @SerializedName("resolved_from")
    val resolvedFrom: String
)

data class IrohaPipelineTransactionStatus(
    @SerializedName("kind")
    val kind: String,
    @SerializedName("block_height")
    val blockHeight: Long? = null,
    @SerializedName("rejection_reason")
    val rejectionReason: Any? = null
)

data class IrohaErrorEnvelope(
    @SerializedName("code")
    val code: String,
    @SerializedName("message")
    val message: String,
    @SerializedName("details")
    val details: Any? = null
)

data class IrohaAccountHistoryPage(
    @SerializedName("items")
    val items: List<IrohaAccountHistoryItem> = emptyList(),
    @SerializedName("next_cursor")
    val nextCursor: String? = null
)

/** One account movement from `/v1/accounts/{account_id}/history`; absent fields are omitted by Torii. */
data class IrohaAccountHistoryItem(
    @SerializedName("id")
    val id: String? = null,
    @SerializedName("type")
    val type: String? = null,
    @SerializedName("status")
    val status: String? = null,
    @SerializedName("result_ok")
    val resultOk: Boolean? = null,
    @SerializedName("direction")
    val direction: String? = null,
    @SerializedName("account_id")
    val accountId: String? = null,
    @SerializedName("counterparty_account_id")
    val counterpartyAccountId: String? = null,
    @SerializedName("asset_id")
    val assetId: String? = null,
    @SerializedName("asset_definition_id")
    val assetDefinitionId: String? = null,
    @SerializedName("amount")
    val amount: String? = null,
    @SerializedName("tx_hash")
    val txHash: String? = null,
    @SerializedName("timestamp_ms")
    val timestampMs: Long? = null,
    @SerializedName("block_height")
    val blockHeight: Long? = null,
    @SerializedName("movement_index")
    val movementIndex: Long? = null,
    // Keep unsupported or malformed receipt projections local to the fee, without dropping the movement.
    @SerializedName("nexus_fee_receipt")
    val nexusFeeReceipt: JsonElement? = null
)
