package jp.co.soramitsu.runtime.multiNetwork.chain.remote

import kotlinx.coroutines.CancellationException
import retrofit2.HttpException

/**
 * TonAPI without a key answers a short burst of requests and refuses the rest with HTTP 429, without saying when to
 * come back. A wallet that opens with several TON accounts goes over that, so a refused read waits and asks again.
 */
internal object TonRateLimit {
    val WAITS_MILLIS = listOf(2_000L, 4_000L, 8_000L)
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private const val MAX_CAUSES = 8

    /** Also true when the refused request was the check that an endpoint serves the right network. */
    fun isRefusal(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(MAX_CAUSES)
            .any { it is HttpException && it.code() == HTTP_TOO_MANY_REQUESTS }

    /** Runs [read], and again after each of [WAITS_MILLIS] while it is refused for its rate. Reads only, never a broadcast. */
    suspend fun <T> retrying(wait: suspend (Long) -> Unit, read: suspend () -> T): T {
        for (millis in WAITS_MILLIS) {
            try {
                return read()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isRefusal(error)) throw error
                wait(millis)
            }
        }
        return read()
    }
}
