package jp.co.soramitsu.wallet.impl.data.repository

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.math.BigInteger
import jp.co.soramitsu.common.data.model.CursorPage
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.coredb.model.OperationLocal
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.data.historySource.HistorySource
import jp.co.soramitsu.wallet.impl.data.historySource.HistorySourceProvider
import jp.co.soramitsu.wallet.impl.data.network.blockchain.balance.InMemoryPreferences
import jp.co.soramitsu.wallet.impl.data.network.subquery.HistoryNotSupportedException
import jp.co.soramitsu.wallet.impl.data.storage.TransferCursorStorage
import jp.co.soramitsu.wallet.impl.domain.CurrentAccountAddressUseCase
import jp.co.soramitsu.wallet.impl.domain.interfaces.TransactionFilter
import jp.co.soramitsu.wallet.impl.domain.model.Operation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryRepositoryTest {

    private val dot = WalletTestModels.asset()
    private val history = Chain.ExternalApi(null, Chain.ExternalApi.Section(Chain.ExternalApi.Section.Type.SUBQUERY, "https://h"), null)
    private val chain = WalletTestModels.chain(assets = listOf(dot), externalApi = history)
    private val accountId = WalletTestModels.substrateAccountId
    private val source = mockk<HistorySource>()
    private val sources = mockk<HistorySourceProvider> { every { this@mockk.invoke("https://h", any()) } returns source }
    private val dao = mockk<OperationDao>(relaxed = true)
    private val preferences = InMemoryPreferences()
    private val cursors = TransferCursorStorage(preferences)
    private val currentAddress = mockk<CurrentAccountAddressUseCase>()
    private val repository = HistoryRepository(sources, dao, cursors, currentAddress)

    private fun transfer(id: String) = Operation(
        id, "me", Operation.Type.Transfer("0x$id", "me", BigInteger.ONE, "you", "me", Operation.Status.COMPLETED, null), 1L, dot
    )

    @Test
    fun boundedSolanaHistoryDoesNotFetchFiftyRowsBeforeDisplayingTheFirstPayment(): Unit = runBlocking {
        val rpc = Chain.ExternalApi(null, Chain.ExternalApi.Section(Chain.ExternalApi.Section.Type.SOLANA, "https://h"), null)
        val wallet = "HAgk14JpMQLgt6rVgv7cBQFJWFto5Dqxi472uT3DKpqk"
        val solana = chain.copy(id = "solana-mainnet", externalApi = rpc)
        val first = CursorPage("solrpc1:next", listOf(transfer("1")))
        coEvery { source.getOperations(100, null, any(), accountId, solana, dot, wallet) } returns first
        val page = repository.syncOperationsFirstPage(100, setOf(TransactionFilter.TRANSFER), accountId, solana, dot, wallet)
        assertEquals(first.nextCursor, page.nextCursor)
        coVerify(exactly = 1) { source.getOperations(any(), any(), any(), any(), any(), any(), any()) }
        assertEquals(first.nextCursor, cursors.awaitCursor(solana.id, dot.id, accountId))
    }

    @Test
    fun boundedBitcoinHistoryDoesNotFetchFiftyRowsBeforeDisplayingTheFirstPayment(): Unit = runBlocking {
        val rpc = Chain.ExternalApi(null, Chain.ExternalApi.Section(Chain.ExternalApi.Section.Type.BITCOIN, "https://h"), null)
        val wallet = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
        val bitcoin = chain.copy(id = "bitcoin-mainnet", externalApi = rpc)
        val first = CursorPage("btc84:next", listOf(transfer("1")))
        coEvery { source.getOperations(100, null, any(), accountId, bitcoin, dot, wallet) } returns first
        val page = repository.syncOperationsFirstPage(100, setOf(TransactionFilter.TRANSFER), accountId, bitcoin, dot, wallet)
        assertEquals(first.nextCursor, page.nextCursor)
        coVerify(exactly = 1) { source.getOperations(any(), any(), any(), any(), any(), any(), any()) }
        assertEquals(first.nextCursor, cursors.awaitCursor(bitcoin.id, dot.id, accountId))
    }

    @Test
    fun bitcoinRefreshReplacesWrappedHistoryOnlyAfterSuccessfulDiscovery(): Unit = runBlocking {
        val rpc = Chain.ExternalApi(null, Chain.ExternalApi.Section(Chain.ExternalApi.Section.Type.BITCOIN, "https://h"), null)
        val wallet = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
        val bitcoin = chain.copy(id = "bitcoin-mainnet", externalApi = rpc)
        val pages = mutableListOf<List<OperationLocal>>()
        coEvery { dao.replaceBitcoinHistory(wallet, bitcoin.id, dot.id, capture(pages)) } returns Unit
        coEvery { source.getOperations(100, null, any(), accountId, bitcoin, dot, wallet) } returns
            CursorPage("btc84:wrapped", listOf(transfer("1"))) andThenThrows
            IllegalStateException("provider offline") andThen CursorPage(null, emptyList())
        suspend fun refresh() = repository.syncOperationsFirstPage(
            100, setOf(TransactionFilter.TRANSFER), accountId, bitcoin, dot, wallet
        )
        refresh()
        assertTrue(runCatching { refresh() }.isFailure)
        assertEquals("0x1", pages.single().single().hash)
        assertEquals("btc84:wrapped", cursors.awaitCursor(bitcoin.id, dot.id, accountId))
        refresh()
        assertTrue(pages.last().isEmpty())
        assertEquals(2, pages.size)
        coVerify(exactly = 0) { dao.insertFromSubquery(any(), any(), any(), any()) }
    }

    @Test
    fun bitcoinReplacementNeverPurgesPendingAppRowsByAgeOrSource(): Unit = runBlocking {
        val real = org.mockito.Mockito.mock(OperationDao::class.java, org.mockito.Mockito.CALLS_REAL_METHODS)
        real.replaceBitcoinHistory("me", "bitcoin-mainnet", "btc", emptyList())
        val calls = org.mockito.Mockito.mockingDetails(real).invocations
        assertEquals(
            setOf(OperationLocal.Source.BLOCKCHAIN, OperationLocal.Source.SUBQUERY),
            calls.filter { it.method.name == "clearBySource" }.map { it.arguments[3] }.toSet()
        )
        assertTrue(calls.none { it.method.name == "clearOld" || it.method.name == "clearByHashes" })
    }

    @Test
    fun operationsComeFromTheChainsHistorySource(): Unit = runBlocking {
        coEvery { source.getOperations(10, "c", any(), accountId, chain, dot, "me") } returns CursorPage("next", listOf(transfer("1")))

        val page = repository.getOperations(10, "c", setOf(TransactionFilter.TRANSFER), accountId, chain, dot, "me")

        assertEquals("next", page.nextCursor)
        assertEquals("1", page.single().id)
    }

    @Test
    fun chainsWithoutHistoryOrNonUtilitySquidAssetsAreUnsupported() {
        val noHistory = WalletTestModels.chain(assets = listOf(dot))
        val squid = WalletTestModels.chain(
            assets = listOf(dot),
            externalApi = Chain.ExternalApi(null, Chain.ExternalApi.Section(Chain.ExternalApi.Section.Type.SUBSQUID, "https://s"), null)
        )
        val token = WalletTestModels.asset(id = "usdt", isUtility = false)

        assertThrows(HistoryNotSupportedException::class.java) {
            runBlocking { repository.getOperations(10, null, emptySet(), accountId, noHistory, dot) }
        }
        assertThrows(HistoryNotSupportedException::class.java) {
            runBlocking { repository.getOperations(10, null, emptySet(), accountId, squid, token) }
        }
    }

    @Test
    fun missingSourceGivesAnEmptyPage(): Unit = runBlocking {
        every { sources.invoke(any(), any()) } returns null

        val page = repository.getOperations(10, null, emptySet(), accountId, chain, dot)

        assertTrue(page.isEmpty())
    }

    @Test
    fun firstPageSyncFetchesUntilHalfAPageAndStoresItWithTheCursor(): Unit = runBlocking {
        coEvery { source.getOperations(4, null, any(), any(), any(), any(), any()) } returns CursorPage("p2", listOf(transfer("1")))
        coEvery { source.getOperations(4, "p2", any(), any(), any(), any(), any()) } returns CursorPage("p3", listOf(transfer("2"), transfer("3")))
        val stored = slot<List<OperationLocal>>()
        coEvery { dao.insertFromSubquery(any(), chain.id, dot.id, capture(stored)) } returns Unit
        every { dao.observe(any(), chain.id, dot.id) } answers { flowOf(stored.captured) }

        val page = repository.syncOperationsFirstPage(4, TransactionFilter.entries.toSet(), accountId, chain, dot)
        val observed = repository.operationsFirstPageFlow(accountId, chain, dot).first()

        assertEquals("p3", page.nextCursor)
        assertEquals(listOf("0x1", "0x2", "0x3"), stored.captured.map { it.hash })
        assertEquals("p3", observed.nextCursor)
        assertEquals(3, observed.size)
    }

    @Test
    fun operationAddressesAreReadForTheCurrentAccount(): Unit = runBlocking {
        coEvery { currentAddress.invoke("polkadot") } returns "me"
        coEvery { currentAddress.invoke("none") } returns null
        every { dao.observeOperationAddresses("polkadot", "me", 5) } returns flowOf(listOf("a", "a", "b"))
        every { dao.getOperationAddresses("polkadot", "me", -1) } returns listOf("a", "", "c")

        assertEquals(setOf("a", "b"), repository.getOperationAddressWithChainIdFlow("polkadot", 5).first())
        assertEquals(setOf("a", "c"), repository.getOperationAddressWithChainId("polkadot", null))
        assertEquals(emptySet<String>(), repository.getOperationAddressWithChainId("none", 3))
        coVerify(exactly = 0) { dao.getOperationAddresses("none", any(), any()) }
    }
}
