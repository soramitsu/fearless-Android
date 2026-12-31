package jp.co.soramitsu.common.wallet

import jp.co.soramitsu.common.data.network.WalletProviderPool
import jp.co.soramitsu.common.data.network.solana.RetrofitSolanaRpcClient
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSyncResult
import jp.co.soramitsu.common.data.network.solana.SolanaRequestPacer
import jp.co.soramitsu.common.data.network.solana.SolanaRpcBalanceSource
import jp.co.soramitsu.common.data.network.solana.SolanaRpcEndpoints
import jp.co.soramitsu.common.data.network.solana.SolanaTokenProgram
import jp.co.soramitsu.common.data.network.solana.SolanaTransferTransactionBuilder
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Account
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.JUPITER
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.MAINNET_BETA
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.MOLTNODE
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.NODES
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.PUBLICNODE
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.SPL
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.SYSTEM
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.TOKEN_2022
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.VIBESTATION
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.http
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.refused
import jp.co.soramitsu.common.wallet.SolanaFakeNetwork.Companion.timedOut
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Token balances through the production balance source, RPC client and listing services, against a fake network. */
class SolanaTokenInventoryTest {
    private val network = SolanaFakeNetwork()
    private var clock = 1_800_000_000_000L
    private val usdcAccount = associated(USDC)
    private val stockAccount = associated(STOCK, SolanaTokenProgram.Token2022)

    init {
        network.put(Account(usdcAccount, WALLET, USDC, "42000000", SPL))
        network.put(Account(stockAccount, WALLET, STOCK, "7", TOKEN_2022, decimals = 0))
        // The state of 2026-12-31: only mainnet-beta answers an owner query.
        network.fail(PUBLICNODE, method = LIST) { throw http(403, "Request blocked") }
        network.fail(VIBESTATION, with = ::refused)
    }

    private val source = SolanaRpcBalanceSource(
        RetrofitSolanaRpcClient(network, providers = WalletProviderPool { clock }, pacer = SolanaRequestPacer({ 0 }) { clock }),
        network.listings()
    ) { clock }

    private fun balances(held: Set<String> = emptySet()): SolanaBalanceSyncResult =
        runBlocking { source.balances(WALLET, fallbackUrls = SolanaRpcEndpoints.PUBLIC_MAINNET.drop(1), heldMints = held) }

    private fun SolanaBalanceSyncResult.amounts() = tokenBalances.associate { it.assetId to it.amount }

    private val everything = mapOf(USDC to "42000000", STOCK to "7")

    @Test
    fun `the first node alone lists both token programs and no listing service is asked`() {
        val result = balances()

        assertTrue(result.tokensAvailable)
        assertEquals(everything, result.amounts())
        assertEquals(listOf("spl-token", "token-2022"), result.tokenBalances.map { it.tokenProgram })
        assertEquals(emptyList<Any>(), network.requestsTo(MOLTNODE, JUPITER))
        // Balance and both lists, each after its own genesis check.
        assertEquals(6, network.asked(MAINNET_BETA))
    }

    @Test
    fun `with the first node down in any way MoltNode names the accounts and publicnode reads them`() {
        val outages = mapOf<String, () -> String?>(
            "refused connection" to ::refused,
            "timeout" to ::timedOut,
            "403" to { throw http(403) },
            "429" to { throw http(429, retryAfter = "20") },
            "503" to { throw http(503) },
            "malformed" to { """{"jsonrpc":"2.0","id":0}""" },
            "server error" to { """{"jsonrpc":"2.0","id":${'$'}id,"error":{"code":-32603,"message":"internal"}}""" },
            "another cluster" to { """{"jsonrpc":"2.0","id":${'$'}id,"result":"EtWTRABZaYq6iMfeYKouRu166VU2xqa1wcaWoxPkrZBG"}""" }
        )
        for ((name, outage) in outages) {
            val fresh = SolanaTokenInventoryTest()
            fresh.network.fail(MAINNET_BETA, with = outage)

            val result = fresh.balances()

            assertTrue(name, result.tokensAvailable)
            assertEquals(name, everything, result.amounts())
            assertEquals(name, "2500000000", result.nativeBalance.amount)
            assertEquals(name, 2, fresh.network.asked(MOLTNODE))
            assertEquals(name, 0, fresh.network.asked(JUPITER))
            assertTrue(name, fresh.network.batches.all { it.first == PUBLICNODE })
        }
    }

    @Test
    fun `the listing services are only ever asked for a list`() {
        network.fail(*NODES, method = LIST) { throw http(403) }
        network.fail(MOLTNODE, with = ::refused)
        balances()

        assertEquals(setOf(MOLTNODE to LIST, JUPITER to "holdings"), network.requestsTo(MOLTNODE, JUPITER).toSet())
        assertTrue(network.requests.filter { it.second == READ }.all { it.first in NODES })
    }

    @Test
    fun `an account list is kept for two minutes and only amounts are read again`() {
        network.fail(MAINNET_BETA, method = LIST) { throw http(429) }
        balances()
        assertEquals(2, network.asked(MOLTNODE))
        network.put(network.accounts.getValue(usdcAccount).copy(amount = "41000000"))

        repeat(11) { clock += 10_000; assertEquals("41000000", balances().amounts()[USDC]) }
        assertEquals(2, network.asked(MOLTNODE))

        // Then the service that answered is asked again: 720 listings, 1,440 requests, in a whole day of use.
        clock += 10_000
        assertEquals(mapOf(USDC to "41000000", STOCK to "7"), balances().amounts())
        assertEquals(4, network.asked(MOLTNODE))
    }

    @Test
    fun `USDC that arrives in a new account shows before the list is made again`() {
        network.accounts.remove(usdcAccount)
        assertEquals(mapOf(STOCK to "7"), balances().amounts())
        network.put(Account(usdcAccount, WALLET, USDC, "5", SPL))
        clock += 1_000

        assertEquals(mapOf(USDC to "5", STOCK to "7"), balances().amounts())
        assertEquals(2, network.requests.count { it == MAINNET_BETA to LIST })
    }

    @Test
    fun `a closed account makes the list again so that its token becomes zero`() {
        balances()
        network.accounts.remove(stockAccount)
        clock += 1_000

        val result = balances(setOf(USDC, STOCK))

        assertTrue(result.tokensAvailable)
        assertEquals(mapOf(USDC to "42000000"), result.amounts())
        assertEquals(4, network.requests.count { it == MAINNET_BETA to LIST })
    }

    @Test
    fun `a listed account of someone else or one that is no token account fails that list`() {
        network.fail(*NODES, method = LIST) { throw http(403) }
        val stranger = "J6SUEb4E6DSQWtBpYNMzDsZMGMGdDZ7tPpxbBwFLhb8r"
        network.put(Account(stranger, OTHER_WALLET, USDC, "999000000", SPL))
        val missing = "BNrmzq2GNxwxHf8dSiaEJdtUiQBg4VGCFi9ovhAK6WrK"
        for (wrong in listOf(stranger, missing, OTHER_WALLET.also { network.put(Account(it, it, "", "0", SYSTEM)) })) {
            network.moltNodeList = listOf(usdcAccount, wrong)
            network.requests.clear()
            clock += 10 * 60_000

            val result = balances()

            // Jupiter's list is used instead, and nothing of the wrong account is shown.
            assertEquals(everything, result.amounts())
            assertEquals(1, network.asked(JUPITER))
        }
    }

    @Test
    fun `a list that leaves out a funded account the app knows is refused`() {
        network.fail(*NODES, method = LIST) { throw http(403) }
        network.moltNodeList = emptyList()
        network.jupiterList = listOf(stockAccount)

        val result = balances(setOf(USDC, STOCK))

        assertEquals(everything, result.amounts())
        assertEquals(listOf(2, 1), listOf(network.asked(MOLTNODE), network.asked(JUPITER)))
    }

    @Test
    fun `a token Jupiter leaves out keeps its last amount unless its own accounts say otherwise`() {
        network.fail(*NODES, method = LIST) { throw http(403) }
        network.fail(MOLTNODE, with = ::refused)
        // Held in an account that only a complete list would find.
        val art = "J6SUEb4E6DSQWtBpYNMzDsZMGMGdDZ7tPpxbBwFLhb8r"
        network.put(Account(art, WALLET, ART, "1", SPL, decimals = 0))
        network.jupiterList = listOf(usdcAccount, stockAccount)

        val unsure = balances(setOf(USDC, ART))
        assertFalse(unsure.tokensAvailable)
        assertEquals(everything, unsure.amounts())

        // Once a complete list named that account, Jupiter's silence is checked against the account itself.
        network.failures.remove(MOLTNODE to LIST)
        clock += 10 * 60_000
        assertEquals(everything + (ART to "1"), balances(setOf(USDC, ART)).amounts())
        network.fail(MOLTNODE, with = ::refused)
        clock += 10 * 60_000
        val kept = balances(setOf(USDC, ART))
        assertTrue(kept.tokensAvailable)
        assertEquals("1", kept.amounts()[ART])

        network.accounts.remove(art)
        clock += 10 * 60_000
        val gone = balances(setOf(USDC, ART))
        assertTrue(gone.tokensAvailable)
        assertEquals(everything, gone.amounts())
    }

    @Test
    fun `an empty Jupiter answer counts as no answer`() {
        network.fail(*NODES, method = LIST) { throw http(403) }
        network.fail(MOLTNODE, with = ::refused)
        network.jupiterList = emptyList()
        network.accounts.remove(usdcAccount)

        val result = balances()

        assertFalse(result.tokensAvailable)
        assertEquals(emptyMap<String, String>(), result.amounts())
    }

    @Test
    fun `with every list refused funded known accounts are current and an empty one says nothing`() {
        network.fail(*NODES, method = LIST) { throw http(403) }
        network.fail(MOLTNODE, JUPITER, with = ::timedOut)
        network.put(Account(associated(ART), WALLET, ART, "0", SPL, decimals = 0))

        val result = balances(setOf(STOCK, ART))

        assertFalse(result.tokensAvailable)
        assertEquals(everything, result.amounts())
        assertEquals("2500000000", result.nativeBalance.amount)
        assertEquals(listOf(result.nativeBalance) + result.tokenBalances, result.balances)
        // Accounts found this way can be used by a send.
        assertEquals(listOf(usdcAccount), source.knownTokenAccounts(WALLET, UniversalWalletRegistry.solanaMainnet, USDC))
    }

    @Test
    fun `with no node able to read accounts SOL is an error and no service is asked twice for nothing`() {
        balances()
        network.fail(*NODES, method = LIST) { throw http(403) }
        network.fail(*NODES, method = READ, with = ::refused)
        clock += 10 * 60_000

        val result = balances(setOf(USDC, STOCK))

        assertFalse(result.tokensAvailable)
        assertEquals(emptyMap<String, String>(), result.amounts())
        assertEquals(2, network.asked(MOLTNODE))
        assertEquals(0, network.asked(JUPITER))
    }

    @Test
    fun `coins sent to an address before its token account exists do not hide other tokens`() {
        network.fail(*NODES, method = LIST) { throw http(403) }
        network.put(Account(associated(USDT), WALLET, "", "0", SYSTEM))

        assertEquals(everything, balances().amounts())
    }

    @Test
    fun `a service that refused is asked last for a while and then in its turn again`() {
        network.fail(*NODES, method = LIST) { throw http(403) }
        network.fail(MOLTNODE, with = ::refused)
        balances()
        assertEquals(listOf(1, 1), listOf(network.asked(MOLTNODE), network.asked(JUPITER)))

        network.failures.remove(MOLTNODE to LIST)
        clock += 121_000
        balances()
        assertEquals("Jupiter answered last time", listOf(1, 2), listOf(network.asked(MOLTNODE), network.asked(JUPITER)))

        clock += 6 * 60_000
        balances()
        assertEquals("MoltNode is first again", listOf(3, 2), listOf(network.asked(MOLTNODE), network.asked(JUPITER)))

        // Refused, and nobody else answers: it is still asked, at the end.
        network.fail(MOLTNODE, with = ::refused)
        clock += 121_000
        balances()
        network.fail(JUPITER, with = ::refused)
        network.failures.remove(MOLTNODE to LIST)
        clock += 121_000
        assertTrue(balances().tokensAvailable)
    }

    @Test
    fun `a rate limit is respected for as long as the service says`() {
        network.fail(*NODES, method = LIST) { throw http(403) }
        network.fail(MOLTNODE) { throw http(429, retryAfter = "3600") }
        network.fail(JUPITER, with = ::refused)
        balances()
        assertEquals(1, network.asked(MOLTNODE))

        repeat(5) { clock += 11 * 60_000; balances() }
        assertEquals(1, network.asked(MOLTNODE))
        clock += 6 * 60_000
        balances()
        assertEquals(2, network.asked(MOLTNODE))
    }

    @Test
    fun `publicnode is asked for ten accounts at a time and mainnet beta for a hundred`() {
        val many = (1..23).map { index -> associatedAccountOf(index) }
        many.forEachIndexed { index, address -> network.put(Account(address, WALLET, mint(index + 1), "1", SPL)) }
        network.fail(MAINNET_BETA, with = ::refused)
        assertEquals(25, balances().tokenBalances.size)
        // 25 accounts and the associated account of USDT, which this wallet does not have.
        assertEquals(listOf(10, 10, 6), network.batches.map { it.second })

        network.batches.clear()
        network.failures.keys.removeAll { it.first == MAINNET_BETA }
        network.fail(PUBLICNODE, with = ::refused)
        clock += 10_000
        assertEquals(25, balances().tokenBalances.size)
        assertEquals(listOf(MAINNET_BETA to 26), network.batches)
    }

    @Test
    fun `other clusters never reach the mainnet listing services`() {
        val devnet = UniversalWalletRegistry.solanaDevnet
        network.genesis = NODES.associateWith { devnet.genesisHash }.toMutableMap()
        network.fail(*NODES, method = LIST) { throw http(403) }

        val result = runBlocking { source.balances(WALLET, devnet, "https://$MAINNET_BETA") }

        assertFalse(result.tokensAvailable)
        assertEquals(emptyList<Any>(), network.requestsTo(MOLTNODE, JUPITER))
    }

    private fun associatedAccountOf(index: Int) = associated(mint(index))

    private fun mint(index: Int) =
        jp.co.soramitsu.common.data.network.solana.SolanaPublicKeyCodec.encode(ByteArray(32) { if (it == 0) 9 else index.toByte() })

    private fun associated(mint: String, program: SolanaTokenProgram = SolanaTokenProgram.SplToken) =
        SolanaTransferTransactionBuilder.deriveAssociatedTokenAccountAddress(WALLET, mint, program)

    private companion object {
        const val LIST = "getTokenAccountsByOwner"
        const val READ = "getMultipleAccounts"
        const val WALLET = "AKnL4NNf3DGWZJS6cPknBuEGnVsV4A4m5tgebLHaRSZ9"
        const val OTHER_WALLET = "9hSR6S7WPtxmTojgo6GG3k4yDPecgJY292j7xrsUGWBu"
        const val USDC = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        const val USDT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
        const val STOCK = "2b1kV6DkPAnxd5ixfnxCpjxmKwqjjaYmCZfHsFu24GXo"
        const val ART = "CKfatsPMUf8SkiURsDXs7eK6GWb4Jsd6UDbs7twMCWxo"
    }
}
