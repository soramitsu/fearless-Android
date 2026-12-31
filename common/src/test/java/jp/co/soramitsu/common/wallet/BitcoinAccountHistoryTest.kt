package jp.co.soramitsu.common.wallet

import com.google.gson.JsonPrimitive
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraStats
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransaction
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransactionInput
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransactionOutput
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTxStatus
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinTransactionHistorySync
import jp.co.soramitsu.common.utils.BitcoinKeyDerivation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

class BitcoinAccountHistoryTest {
    private val network = BitcoinIndexerRoutes.Network.Mainnet
    private val feeds = mutableMapOf<String, List<BitcoinEsploraTransaction>>()
    private val positions = mutableListOf<Pair<String, String?>>()

    /** Confirmed payments on an address's first page: 25 at blockstream.info, 50 at mempool.space. Later pages hold 25. */
    private var firstPage = 25
    private val sync = BitcoinTransactionHistorySync(object : BitcoinIndexerClient by mock(BitcoinIndexerClient::class.java) {
        override suspend fun address(address: String, network: BitcoinIndexerRoutes.Network, baseUrl: String?): BitcoinEsploraAddress {
            val empty = BitcoinEsploraStats(0, 0, 0, 0, 0)
            return BitcoinEsploraAddress(address, empty.copy(txCount = feeds[address]?.size ?: 0), empty)
        }

        override suspend fun transactions(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?,
            lastSeenTxid: String?,
            mempool: Boolean
        ): List<BitcoinEsploraTransaction> {
            positions.add(address to lastSeenTxid)
            val items = feeds[address].orEmpty()
            val from = if (lastSeenTxid == null) 0 else items.indexOfFirst { it.txid == lastSeenTxid && it.status.confirmed } + 1
            require(lastSeenTxid == null || from > 0)
            val page = items.drop(from)
            return page.takeWhile { !it.status.confirmed } + page.filter { it.status.confirmed }.take(if (lastSeenTxid == null) firstPage else 25)
        }
    })

    @Test
    fun separatesChangeAndFeesFromPaymentsAndDeduplicatesAcrossFeeds() = runBlocking {
        val payment = tx(8, receive, listOf(peer to 6_000, change to 3_850))
        val self = tx(7, receive, listOf(change to 9_850))
        val receipt = tx(6, peer, listOf(receive to 3_850, peer to 6_000))
        feeds[receive] = listOf(payment, self, receipt)
        feeds[change] = listOf(payment, self)
        val page = load()
        assertEquals(listOf(payment.txid, receipt.txid), page.entries.map { it.txid })
        assertEquals(listOf(6_000L, 3_850L), page.entries.map { it.amountSats })
        assertEquals(listOf(150L, 0L), page.entries.map { it.feeSats })
        assertEquals(listOf(primary, peer), page.entries.map { it.from })
        assertEquals(listOf(peer, primary), page.entries.map { it.to })
        assertNull(page.nextLastSeenTxid)
    }

    @Test
    fun resumesAfterMempoolAndOnlyUsesConfirmedPositionsForEsplora() = runBlocking {
        val pending = tx(0, peer, listOf(change to 9_850))
        val older = tx(6, peer, listOf(change to 9_850))
        feeds[change] = listOf(pending, older)
        feeds[primary] = listOf(tx(8, peer, listOf(primary to 9_850)), tx(4, peer, listOf(primary to 9_850)))
        val first = load(limit = 1)
        val cursor = requireNotNull(first.nextLastSeenTxid)
        assertTrue(BitcoinTransactionHistorySync.isAccountCursor(cursor))
        assertFalse(first.entries.single().confirmed)
        val second = load(cursor, 2)
        assertEquals(listOf(8L, 6L), second.entries.map { it.blockHeight })
        val last = load(requireNotNull(second.nextLastSeenTxid))
        assertEquals(4L, last.entries.single().blockHeight)
        assertNull(last.nextLastSeenTxid)
        assertTrue(positions.none { it.second == pending.txid })
        assertTrue(positions.contains(primary to second.entries.first().txid))
    }

    @Test
    fun continuesAfterAFullPageWithoutExternalTransfers() = runBlocking {
        val self = (30 downTo 6).map { tx(it, primary, listOf(primary to 9_850)) }
        feeds[primary] = self + tx(5, peer, listOf(primary to 9_850))
        feeds[change] = listOf(tx(4, peer, listOf(change to 9_850)))
        val first = load()
        assertTrue(first.entries.isEmpty())
        val last = load(requireNotNull(first.nextLastSeenTxid))
        assertEquals(listOf(5L, 4L), last.entries.map { it.blockHeight })
        assertNull(last.nextLastSeenTxid)
    }

    @Test
    fun readsEveryPaymentFromAnIndexerWithALongerFirstPage() = runBlocking {
        firstPage = 50
        for (count in listOf(30, 50, 62, 80)) {
            feeds[primary] = (count downTo 1).map { tx(it, peer, listOf(primary to 9_850)) }
            val heights = mutableListOf<Long?>()
            var cursor: String? = null
            do {
                val page = load(cursor)
                heights += page.entries.map { it.blockHeight }
                cursor = page.nextLastSeenTxid
            } while (cursor != null)
            assertEquals((count.toLong() downTo 1L).toList(), heights)
        }
    }

    @Test
    fun rejectsConflictingCopiesWrongWalletCursorAndOwnerChanges() = runBlocking {
        val shared = tx(8, receive, listOf(peer to 6_000, change to 3_850))
        feeds[receive] = listOf(shared)
        feeds[change] = listOf(shared.copy(fee = 999))
        assertTrue(runCatching { load() }.isFailure)
        feeds[change] = listOf(shared, tx(6, peer, listOf(change to 9_850)))
        val cursor = requireNotNull(load(limit = 1).nextLastSeenTxid)
        positions.clear()
        assertTrue(runCatching { load(cursor.replace("btc84:", "btc84:bad")) }.isFailure)
        feeds.remove(change)
        assertTrue(runCatching { load(cursor) }.isFailure)
        assertTrue(positions.isEmpty())
    }

    @Test
    fun rejectsMalformedOrSharedOwnershipWithoutReportingChangeAsIncome() = runBlocking {
        val valid = tx(6, primary, listOf(peer to 6_000, change to 3_850))
        val invalidPrevout = BitcoinEsploraTransactionInput(BitcoinEsploraTransactionOutput(primary, JsonPrimitive("10000")))
        val shared = BitcoinEsploraTransactionInput(BitcoinEsploraTransactionOutput(peer, JsonPrimitive(100)))
        feeds[primary] = listOf(
            valid.copy(txid = "a".repeat(64), vin = listOf(invalidPrevout)),
            valid.copy(txid = "b".repeat(64), vin = valid.vin.orEmpty() + shared),
            valid.copy(txid = "c".repeat(64), fee = null)
        )
        assertTrue(load().entries.isEmpty())
    }

    @Test
    fun wrappedInputsAndNativeChangeStayInOneAccountAndBase58IsCaseSensitive() = runBlocking {
        val wrapped = "37VucYSaXLCAsxYyAPfbSi9eh4iEcbShgf"
        val payment = tx(30, wrapped, listOf(peer to 8_000, change to 1_850))
        feeds[wrapped] = listOf(payment)
        feeds[change] = listOf(payment)
        val inventory = sync.discovery.discoverAccount(words, gapLimit = 2, includeWrapped = true)
        assertTrue(inventory.usedAddresses.any { it.address == wrapped })
        val entry = sync.accountHistory(primary, inventory, network, null, null, 100) {}.entries.single()
        assertTrue(entry.outgoing)
        assertEquals(8_000L, entry.amountSats)
        assertEquals(150L, entry.feeSats)
        assertTrue(positions.any { it.first == wrapped })
        feeds[wrapped] = emptyList()
        feeds[change] = listOf(tx(31, wrapped.lowercase(), listOf(change to 1_850)))
        val different = sync.accountHistory(primary, inventory, network, null, null, 100) {}.entries.single()
        assertFalse(different.outgoing)
        assertEquals(1_850L, different.amountSats)
    }

    private suspend fun load(cursor: String? = null, limit: Int = 100) = sync.accountHistory(
        primary, sync.discovery.discoverAccount(words, gapLimit = 2), network, null, cursor, limit
    ) {}

    private fun tx(height: Int, from: String, outputs: List<Pair<String, Int>>) = BitcoinEsploraTransaction(
        height.toString().padStart(64, '0'),
        BitcoinEsploraTxStatus(height > 0, blockHeight = height.toLong().takeIf { it > 0 }),
        fee = 150,
        vin = listOf(BitcoinEsploraTransactionInput(BitcoinEsploraTransactionOutput(from, JsonPrimitive(10_000)))),
        vout = outputs.map { BitcoinEsploraTransactionOutput(it.first, JsonPrimitive(it.second)) }
    )

    private companion object {
        const val words = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val primary = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
        val receive = BitcoinKeyDerivation.deriveKey(words, derivationPath = "m/84'/0'/0'/0/1").address
        val change = BitcoinKeyDerivation.deriveKey(words, derivationPath = "m/84'/0'/0'/1/0").address
        val peer = BitcoinKeyDerivation.deriveKey(words, derivationPath = "m/84'/0'/0'/0/1000").address
    }
}
