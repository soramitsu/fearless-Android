package jp.co.soramitsu.runtime.multiNetwork.chain

import com.google.gson.Gson
import java.util.Collections
import jp.co.soramitsu.common.domain.GetAvailableFiatCurrencies
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.EmptyCoingeckoApi
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.FakeTonNetwork
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import retrofit2.HttpException

/** The balance, price and asset syncs of one unlock, counted at the HTTP layer against TonAPI without TI. */
class TonSyncDataRepositoryTest {

    private val network = FakeTonNetwork()
    private val waits = Collections.synchronizedList(mutableListOf<Long>())
    private val mainnet: Chain = tonWalletChains().single { it.id == "-239" }
    private var clock = 1_000_000L
    private val repository = TonSyncDataRepository(
        TonRemoteSource(
            tonApi = network.tonApi(),
            availableFiatCurrencies = GetAvailableFiatCurrencies(EmptyCoingeckoApi()),
            gson = Gson(),
            tonIndexerUrl = "https://ti.soramitsu.io",
            registryNodeFallback = true,
            now = { clock },
            log = {},
            wait = {
                waits += it
                clock += it
            }
        ),
        nowMillis = { clock }
    )

    init {
        network.get("$TON_API/v2/blockchain/masterchain-head", body = """{"global_id":-239,"seqno":1}""")
        account(balance = 5)
        network.get(JETTONS, body = """{"balances":[]}""")
    }

    @Test
    fun `the reads of one unlock share their requests`() = runBlocking {
        network.latencyMillis = 200

        // Balances ask for the account and its jettons; prices and the asset sync ask for the same jettons.
        List(3) { async { repository.getAccountData(mainnet, ADDRESS) } }.awaitAll()
        List(3) { async { repository.getJettonBalances(mainnet, ADDRESS) } }.awaitAll()
        repository.getJettonBalances(mainnet, ADDRESS, TonSyncDataRepository.METADATA_MAX_AGE_MILLIS)

        // One network check, one account and one jetton list for each wallet, well inside TonAPI's burst of about 10.
        assertEquals(1, requests("$TON_API/v2/blockchain/masterchain-head"))
        assertEquals(1, requests(ACCOUNT))
        assertEquals(1, requests(JETTONS))
    }

    @Test
    fun `a refresh after a payment reads the new balance, prices keep the older list`() = runBlocking {
        assertEquals(5L, repository.getAccountData(mainnet, ADDRESS).balance)
        repository.getJettonBalances(mainnet, ADDRESS)
        account(balance = 2)

        clock += TonSyncDataRepository.BALANCE_MAX_AGE_MILLIS - 1
        assertEquals(5L, repository.getAccountData(mainnet, ADDRESS).balance)
        clock += 1
        assertEquals(2L, repository.getAccountData(mainnet, ADDRESS).balance)

        repository.getJettonBalances(mainnet, ADDRESS, TonSyncDataRepository.METADATA_MAX_AGE_MILLIS)
        assertEquals(1, requests(JETTONS))
        repository.getJettonBalances(mainnet, ADDRESS)
        assertEquals(2, requests(JETTONS))
    }

    @Test
    fun `a failed read is not kept, the next refresh asks again`() = runBlocking {
        network.get(ACCOUNT, status = 500, body = "{}")
        assertThrows(HttpException::class.java) { runBlocking { repository.getAccountData(mainnet, ADDRESS) } }
        assertEquals(3, requests(ACCOUNT))

        account(balance = 9)

        assertEquals(9L, repository.getAccountData(mainnet, ADDRESS).balance)
    }

    @Test
    fun `a rate limit is waited out once and not multiplied by the other retries`() {
        network.refuse(ACCOUNT, times = 100)

        assertThrows(HttpException::class.java) { runBlocking { repository.getAccountData(mainnet, ADDRESS) } }

        assertEquals(4, requests(ACCOUNT))
        assertEquals(listOf(2_000L, 4_000L, 8_000L), waits.toList())
    }

    @Test
    fun `accounts are never mixed up`() = runBlocking {
        val other = "0:" + "22".repeat(32)
        network.get("$TON_API/v2/accounts/$other", body = """{"address":"$other","balance":77,"status":"active"}""")

        assertEquals(5L, repository.getAccountData(mainnet, ADDRESS).balance)
        assertEquals(77L, repository.getAccountData(mainnet, other).balance)
    }

    private fun account(balance: Long) =
        network.get(ACCOUNT, body = """{"address":"$ADDRESS","balance":$balance,"status":"active"}""")

    private fun requests(url: String): Int = network.calls.count { it.url == url }

    private companion object {
        const val TON_API = "https://tonapi.io"
        const val ADDRESS = "0:83dfd552e63729b472fcbcc8c45ebcc6691702558b68ec7527e1ba403a0f31a8"
        const val ACCOUNT = "$TON_API/v2/accounts/$ADDRESS"
        const val JETTONS = "$ACCOUNT/jettons"
    }
}
