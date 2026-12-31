package jp.co.soramitsu.runtime.multiNetwork.chain

import java.util.concurrent.ConcurrentHashMap
import jp.co.soramitsu.common.data.network.ton.JettonsBalances
import jp.co.soramitsu.common.data.network.ton.TokenRate
import jp.co.soramitsu.common.data.network.ton.TonAccountData
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.ChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRateLimit
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay

/**
 * TON reads shared by the balance, price and asset syncs, which ask for the same accounts at the same moment. Requests
 * that overlap are one request. An answer serves later callers for as long as they accept its age; a failure serves
 * only the callers that were already waiting for it.
 */
class TonSyncDataRepository(
    private val tonRemoteSource: TonRemoteSource,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private class Read<T>(val result: Deferred<T>, val startedAt: Long)

    private val jettons = ConcurrentHashMap<Pair<ChainId, String>, Read<JettonsBalances>>()
    private val accounts = ConcurrentHashMap<Pair<ChainId, String>, Read<TonAccountData>>()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    suspend fun getAccountData(chain: Chain, accountId: String, maxAgeMillis: Long = BALANCE_MAX_AGE_MILLIS): TonAccountData =
        accounts.shared(chain.id to accountId, maxAgeMillis) { tonRemoteSource.loadAccountData(chain, accountId) }

    suspend fun getJettonBalances(chain: Chain, accountId: String, maxAgeMillis: Long = BALANCE_MAX_AGE_MILLIS): JettonsBalances =
        jettons.shared(chain.id to accountId, maxAgeMillis) { tonRemoteSource.loadJettonBalances(chain, accountId) }

    suspend fun getTonCoinPrices(): TokenRate {
        return tonRemoteSource.getTonCoinPrices()
    }

    private suspend fun <T> ConcurrentHashMap<Pair<ChainId, String>, Read<T>>.shared(
        key: Pair<ChainId, String>,
        maxAgeMillis: Long,
        load: suspend () -> T
    ): T {
        val read = compute(key) { _, last ->
            last?.takeIf { it.serves(maxAgeMillis) } ?: Read(scope.async { retry(load) }, nowMillis())
        }
        return requireNotNull(read).result.await()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun Read<*>.serves(maxAgeMillis: Long): Boolean = when {
        !result.isCompleted -> true
        result.getCompletionExceptionOrNull() != null -> false
        else -> nowMillis() - startedAt < maxAgeMillis
    }

    private suspend fun <T> retry(block: suspend () -> T): T {
        repeat(ATTEMPTS - 1) {
            try {
                return block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                // A refused rate was already waited out by the source.
                if (TonRateLimit.isRefusal(e)) throw e
                delay(RETRY_DELAY_MILLIS)
            }
        }
        return block()
    }

    companion object {
        /** Long enough for the syncs of one refresh to share a read, too short to hide a payment from the next one. */
        const val BALANCE_MAX_AGE_MILLIS = 10_000L

        /** For prices and names, which do not follow the wallet's own payments. */
        const val METADATA_MAX_AGE_MILLIS = 5 * 60_000L
        private const val ATTEMPTS = 3
        private const val RETRY_DELAY_MILLIS = 1_000L
    }
}
