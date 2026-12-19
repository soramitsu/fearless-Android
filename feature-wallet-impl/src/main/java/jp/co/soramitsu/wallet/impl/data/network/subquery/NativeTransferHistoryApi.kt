package jp.co.soramitsu.wallet.impl.data.network.subquery

import com.google.gson.JsonObject
import java.util.concurrent.TimeUnit
import jp.co.soramitsu.common.data.network.NetworkApiCreator
import okhttp3.OkHttpClient
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query
import retrofit2.http.Url

/** Keep account URLs and query bodies off redirects, disk caches and HTTP logs. */
internal interface NativeTransferHistoryApi {
    @GET
    suspend fun getNeuroWebAccount(@Url url: String): JsonObject

    @POST
    suspend fun getPolkawalletTransfers(
        @Url url: String,
        @Body body: JsonObject
    ): JsonObject

    @GET
    suspend fun getStatescanTransfers(
        @Url url: String,
        @Query("page") page: Int,
        @Query("page_size") pageSize: Int
    ): JsonObject

    companion object {
        internal val client by lazy {
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        val instance: NativeTransferHistoryApi by lazy {
            NetworkApiCreator(client, "https://api.polkawallet.io/").create(NativeTransferHistoryApi::class.java)
        }
    }
}
