package jp.co.soramitsu.common.data.network.bitcoin

import java.security.MessageDigest
import java.util.Base64

/** Merge one bounded Esplora page per active address, preserving each address's own chain position. */
internal class BitcoinAccountHistory(
    private val client: BitcoinIndexerClient,
    private val primary: String,
    private val network: BitcoinIndexerRoutes.Network,
    private val baseUrl: String?,
    private val requireCurrent: () -> Unit
) {
    suspend fun page(
        feeds: List<String>,
        cursor: String?,
        limit: Int,
        normalize: (BitcoinEsploraTransaction) -> BitcoinTransactionHistoryEntry?
    ): BitcoinTransactionHistoryPage {
        require(limit > 0 && feeds.size in 1..MAX_FEEDS)
        val identity = (listOf(network.name, baseUrl.orEmpty()) + feeds).joinToString("|").toByteArray()
        val prefix = PREFIX + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(identity)) + ":"
        val positions = if (cursor == null) {
            MutableList(feeds.size) { FIRST }
        } else {
            require(cursor.startsWith(prefix) && cursor.length <= prefix.length + feeds.size * 66)
            cursor.removePrefix(prefix).split(':').toMutableList().also { saved ->
                require(saved.size == feeds.size && saved.all { it == FIRST || it == DONE || POSITION.matches(it) })
            }
        }
        val known = mutableMapOf<String, BitcoinEsploraTransaction>()
        val more = BooleanArray(feeds.size)
        val queues = feeds.mapIndexed { index, address ->
            val position = positions[index]
            if (position == DONE) return@mapIndexed ArrayDeque<BitcoinEsploraTransaction>()
            requireCurrent()
            val before = position.takeIf { it.startsWith('c') }?.drop(1)
            val raw = read(address, before)
            requireCurrent()
            val confirmed = raw.count { it.status.confirmed }
            require(confirmed <= LONGEST_CHAIN_PAGE && raw.size - confirmed <= MEMPOOL_PAGE)
            require(before == null || confirmed == raw.size)
            more[index] = confirmed >= CHAIN_PAGE
            val seen = mutableSetOf<String>()
            var lastHeight = Long.MAX_VALUE
            val items = raw.map { item ->
                val id = BitcoinIndexerRoutes.normalizeTxid(item.txid)
                require(id != before && seen.add(id))
                val height = if (item.status.confirmed) requireNotNull(item.status.blockHeight) else Long.MAX_VALUE
                require(height in 0..lastHeight)
                lastHeight = height
                val normalized = item.copy(txid = id)
                val previous = known.put(id, normalized)
                require(previous == null || previous == normalized)
                normalized
            }
            // Esplora rejects an unconfirmed txid as a chain cursor. Reopen the first page
            // and resume after that mempool row. If it has since confirmed, refresh instead.
            val start = if (position.startsWith('p')) {
                val anchor = items.indexOfFirst { it.txid == position.drop(1) && !it.status.confirmed }
                require(anchor >= 0)
                anchor + 1
            } else 0
            ArrayDeque(items.drop(start))
        }
        val entries = mutableListOf<BitcoinTransactionHistoryEntry>()
        while (entries.size < limit) {
            val next = queues.mapNotNull { it.firstOrNull() }.maxByOrNull { it.status.blockHeight ?: Long.MAX_VALUE } ?: break
            val heads = queues.indices.filter { queues[it].firstOrNull()?.txid == next.txid }
            for (index in heads) {
                queues[index].removeFirst()
                positions[index] = (if (next.status.confirmed) "c" else "p") + next.txid
            }
            // The same transaction can occupy different positions in same-block address feeds.
            // One canonical feed owns it, including when the other occurrence falls on a later page.
            val touched = next.vin.orEmpty().mapNotNull { it.prevout?.scriptPubKeyAddress?.bitcoinOwnershipKey() }.toSet() +
                next.vout.orEmpty().mapNotNull { it.scriptPubKeyAddress?.bitcoinOwnershipKey() }
            require(heads.all { feeds[it] in touched })
            if (feeds.indexOfFirst { it in touched } in heads) normalize(next)?.let(entries::add)
            // A drained full page may have older rows newer than the other queues' heads.
            if (heads.any { queues[it].isEmpty() && more[it] }) break
        }
        queues.indices.filter { queues[it].isEmpty() && !more[it] }.forEach { positions[it] = DONE }
        val continuation = if (positions.all { it == DONE }) null else prefix + positions.joinToString(":")
        require(continuation == null || continuation != cursor)
        requireCurrent()
        return BitcoinTransactionHistoryPage(primary, network, entries, continuation)
    }

    /**
     * One page. mempool.space's first page holds 50 rows in all, so pending payments push confirmed ones off it: a full
     * page with few or none of them says nothing about older ones, and those are read from the chain instead.
     */
    private suspend fun read(address: String, before: String?): List<BitcoinEsploraTransaction> {
        val page = client.transactions(address, network, baseUrl, lastSeenTxid = before)
        val crowdedOut = before == null && page.size >= FULL_FIRST_PAGE && page.count { it.status.confirmed } < CHAIN_PAGE
        if (!crowdedOut) return page
        requireCurrent()
        val chain = client.confirmedTransactions(address, network, baseUrl)
        require(chain.all { it.status.confirmed })
        // A payment that confirmed between the two reads is listed once, as confirmed.
        val nowConfirmed = chain.mapTo(mutableSetOf()) { BitcoinIndexerRoutes.normalizeTxid(it.txid) }
        return page.filter { !it.status.confirmed && BitcoinIndexerRoutes.normalizeTxid(it.txid) !in nowConfirmed } + chain
    }

    companion object {
        const val PREFIX = "btc84:"
        private const val FIRST = "-"
        private const val DONE = "~"
        private const val MAX_FEEDS = 201
        // A page with fewer confirmed payments is the last one. mempool.space puts up to 50 on an address's first page.
        private const val CHAIN_PAGE = 25
        private const val LONGEST_CHAIN_PAGE = 50
        private const val MEMPOOL_PAGE = 50
        private const val FULL_FIRST_PAGE = 50
        private val POSITION = Regex("[cp][0-9a-f]{64}")
    }
}
