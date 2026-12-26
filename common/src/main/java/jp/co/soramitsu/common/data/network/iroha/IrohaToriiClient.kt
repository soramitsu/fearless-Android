package jp.co.soramitsu.common.data.network.iroha

import java.io.IOException
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.HttpException
import retrofit2.Response

interface IrohaToriiClient {
    suspend fun health(baseUrl: String? = null): String

    suspend fun accounts(
        baseUrl: String? = null,
        limit: Int? = null,
        cursor: String? = null
    ): IrohaAccountListResponse

    suspend fun account(
        accountId: String,
        baseUrl: String? = null,
        network: UniversalWalletRegistry.IrohaNetwork = UniversalWalletRegistry.taira
    ): IrohaAccountListItem

    suspend fun accountAssets(
        accountId: String,
        baseUrl: String? = null,
        limit: Int? = null,
        cursor: String? = null,
        network: UniversalWalletRegistry.IrohaNetwork = UniversalWalletRegistry.taira
    ): IrohaAccountAssetListResponse

    /**
     * Account movements, newest first. A filtered page may be empty and still carry a
     * `next_cursor`; callers follow it until it is null.
     */
    suspend fun accountHistory(
        accountId: String,
        baseUrl: String? = null,
        limit: Int? = null,
        cursor: String? = null,
        filter: String? = null,
        network: UniversalWalletRegistry.IrohaNetwork = UniversalWalletRegistry.taira
    ): IrohaAccountHistoryPage

    suspend fun assetDefinitions(baseUrl: String? = null): IrohaAssetDefinitionListResponse

    /**
     * Paged asset-definition catalog. The default preserves source compatibility for custom
     * clients, while production clients override it so discovery can exhaust catalogs larger
     * than Torii's 500-item page limit.
     */
    suspend fun assetDefinitionsPage(
        baseUrl: String? = null,
        limit: Int? = null,
        cursor: String? = null
    ): IrohaAssetDefinitionListResponse = assetDefinitions(baseUrl)

    suspend fun submitTransaction(
        noritoBytes: ByteArray,
        baseUrl: String? = null
    ): IrohaTransactionSubmissionReceipt

    suspend fun transactionStatus(
        hash: String,
        baseUrl: String? = null,
        scope: IrohaToriiRoutes.TransactionStatusScope = IrohaToriiRoutes.TransactionStatusScope.Auto
    ): IrohaPipelineTransactionStatusResponse
}

class RetrofitIrohaToriiClient(
    private val api: IrohaToriiApi,
    private val defaultNetwork: UniversalWalletRegistry.IrohaNetwork = UniversalWalletRegistry.taira
) : IrohaToriiClient {

    override suspend fun health(baseUrl: String?): String {
        return api.health(IrohaToriiRoutes.healthUrl(resolveBaseUrl(baseUrl)))
    }

    override suspend fun accounts(
        baseUrl: String?,
        limit: Int?,
        cursor: String?
    ): IrohaAccountListResponse {
        return api.accounts(
            IrohaToriiRoutes.accountsUrl(
                baseUrl = resolveBaseUrl(baseUrl),
                limit = limit,
                cursor = cursor
            )
        ).requireCompleteIrohaRouting()
    }

    override suspend fun account(
        accountId: String,
        baseUrl: String?,
        network: UniversalWalletRegistry.IrohaNetwork
    ): IrohaAccountListItem {
        val id = normalizeWalletAccountId(accountId, network)
        val origin = verifiedAccountEndpoint(baseUrl, network)
        val account = api.account(IrohaToriiRoutes.accountUrl(id, origin)).requireCompleteIrohaRouting().account
        if (account.id != id) throw IOException("Unexpected Torii account reply")
        return account
    }

    override suspend fun accountAssets(
        accountId: String,
        baseUrl: String?,
        limit: Int?,
        cursor: String?,
        network: UniversalWalletRegistry.IrohaNetwork
    ): IrohaAccountAssetListResponse {
        return api.accountAssets(
            IrohaToriiRoutes.accountAssetsUrl(
                accountId = normalizeWalletAccountId(accountId, network),
                baseUrl = verifiedAccountEndpoint(baseUrl, network),
                limit = limit,
                cursor = cursor
            )
        ).requireCompleteIrohaRouting()
    }

    override suspend fun accountHistory(
        accountId: String,
        baseUrl: String?,
        limit: Int?,
        cursor: String?,
        filter: String?,
        network: UniversalWalletRegistry.IrohaNetwork
    ): IrohaAccountHistoryPage {
        return api.accountHistory(
            IrohaToriiRoutes.accountHistoryUrl(
                accountId = normalizeWalletAccountId(accountId, network),
                baseUrl = verifiedAccountEndpoint(baseUrl, network),
                limit = limit,
                cursor = cursor,
                filter = filter
            )
        ).requireCompleteIrohaRouting()
    }

    override suspend fun assetDefinitions(baseUrl: String?): IrohaAssetDefinitionListResponse {
        return api.assetDefinitions(IrohaToriiRoutes.assetDefinitionsUrl(resolveBaseUrl(baseUrl))).requireCompleteIrohaRouting()
    }

    override suspend fun assetDefinitionsPage(
        baseUrl: String?,
        limit: Int?,
        cursor: String?
    ): IrohaAssetDefinitionListResponse {
        return api.assetDefinitions(
            IrohaToriiRoutes.assetDefinitionsUrl(
                baseUrl = resolveBaseUrl(baseUrl),
                limit = limit,
                cursor = cursor
            )
        ).requireCompleteIrohaRouting()
    }

    override suspend fun submitTransaction(
        noritoBytes: ByteArray,
        baseUrl: String?
    ): IrohaTransactionSubmissionReceipt {
        return api.submitTransaction(
            IrohaToriiRoutes.submitTransactionUrl(resolveBaseUrl(baseUrl)),
            noritoBytes.toRequestBody(NORITO_MEDIA_TYPE)
        )
    }

    override suspend fun transactionStatus(
        hash: String,
        baseUrl: String?,
        scope: IrohaToriiRoutes.TransactionStatusScope
    ): IrohaPipelineTransactionStatusResponse {
        return api.transactionStatus(
            IrohaToriiRoutes.transactionStatusUrl(
                hash = hash,
                baseUrl = resolveBaseUrl(baseUrl),
                scope = scope
            )
        )
    }

    // The paged REST endpoints can return 200 with incomplete fanout. Never replace a
    // saved balance or history from a partial page. Non-routed endpoints (e.g. status)
    // do not advertise these headers.
    private fun <T : Any> Response<T>.requireCompleteIrohaRouting(): T {
        if (!isSuccessful) throw HttpException(this)
        val headers = headers()
        if (code() != 200 || headers.values("Content-Range").isNotEmpty()) {
            throw IOException("Partial or unconfirmed Torii page")
        }
        fun field(name: String) = headers.values(name).singleOrNull()
        val fanout = headers.names().any { it.startsWith("x-iroha-fanout-routes-", ignoreCase = true) }
        val complete = if (fanout) {
            val attempted = field("x-iroha-fanout-routes-attempted")
            attempted != null && attempted.toUIntOrNull()?.toString() == attempted && attempted != "0" &&
                field("x-iroha-fanout-routes-succeeded") == attempted &&
                field("x-iroha-fanout-routes-failed") == "0" &&
                field("x-iroha-fanout-routes-denied") == "0" &&
                field("x-iroha-fanout-routes-unavailable") == "0" &&
                field("x-iroha-fanout-routes-not-found") == "0"
        } else {
            field("x-iroha-route-lane-id") == "0" &&
                field("x-iroha-route-dataspace-id") == "0" &&
                field("x-iroha-routed-by") in setOf("local", "proxy", "external")
        }
        val media = field("Content-Type")?.substringBefore(';')?.trim()
        if (!complete || !media.equals("application/json", ignoreCase = true)) {
            throw IOException("Incomplete or invalid Torii page")
        }
        return body() ?: throw IOException("Missing Torii page")
    }

    private fun normalizeWalletAccountId(
        accountId: String,
        network: UniversalWalletRegistry.IrohaNetwork
    ): String {
        return IrohaAddressCodec.parse(accountId, network.chainDiscriminant).i105
    }

    // Check the ledger before disclosing an address, including on a custom Torii endpoint.
    private suspend fun verifiedAccountEndpoint(
        baseUrl: String?,
        network: UniversalWalletRegistry.IrohaNetwork
    ): String {
        require(network == UniversalWalletRegistry.taira || network == UniversalWalletRegistry.nexus)
        val origin = IrohaToriiRoutes.normalizeBaseUrl(resolveBaseUrl(baseUrl, network))
        val capabilities = api.accountCapabilities("$origin/v1/accounts/capabilities")
        check(capabilities.networkId == network.networkId && capabilities.networkPrefix == network.chainDiscriminant) {
            "Torii ledger identity does not match the selected SORA network"
        }
        // An address of another data model names another account or none, so its balance says nothing about this wallet.
        check(api.nodeCapabilities("$origin/v1/node/capabilities").dataModelVersion == network.dataModel.version) {
            "Torii data model does not match the selected SORA network"
        }
        return origin
    }

    private fun resolveBaseUrl(
        baseUrl: String?,
        network: UniversalWalletRegistry.IrohaNetwork = defaultNetwork
    ): String {
        return baseUrl ?: IrohaToriiRoutes.requireToriiBaseUrl(network)
    }

    private companion object {
        val NORITO_MEDIA_TYPE = "application/x-norito".toMediaType()
    }
}
