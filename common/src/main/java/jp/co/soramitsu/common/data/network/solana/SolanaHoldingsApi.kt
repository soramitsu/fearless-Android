package jp.co.soramitsu.common.data.network.solana

import com.google.gson.JsonObject
import retrofit2.http.GET
import retrofit2.http.Url

interface SolanaHoldingsApi {
    @GET
    suspend fun holdings(@Url url: String): JsonObject
}
