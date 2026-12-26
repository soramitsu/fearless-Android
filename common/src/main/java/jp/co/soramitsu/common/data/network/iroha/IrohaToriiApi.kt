package jp.co.soramitsu.common.data.network.iroha

import okhttp3.RequestBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.Url

interface IrohaToriiApi {
    @GET
    suspend fun health(@Url url: String): String

    @GET
    suspend fun accountCapabilities(@Url url: String): IrohaAccountCapabilities

    @GET
    suspend fun nodeCapabilities(@Url url: String): IrohaNodeCapabilities

    @GET
    @Headers("Accept: application/json")
    suspend fun accounts(@Url url: String): Response<IrohaAccountListResponse>

    @GET
    @Headers("Accept: application/json")
    suspend fun account(@Url url: String): Response<IrohaAccountDetails>

    @GET
    @Headers("Accept: application/json")
    suspend fun accountAssets(@Url url: String): Response<IrohaAccountAssetListResponse>

    @GET
    @Headers("Accept: application/json")
    suspend fun accountHistory(@Url url: String): Response<IrohaAccountHistoryPage>

    @GET
    @Headers("Accept: application/json")
    suspend fun assetDefinitions(@Url url: String): Response<IrohaAssetDefinitionListResponse>

    @GET
    suspend fun transactionStatus(@Url url: String): IrohaPipelineTransactionStatusResponse

    @Headers("Content-Type: application/x-norito", "Accept: application/json")
    @POST
    suspend fun submitTransaction(
        @Url url: String,
        @Body body: RequestBody
    ): IrohaTransactionSubmissionReceipt
}
