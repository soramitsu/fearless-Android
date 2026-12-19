package jp.co.soramitsu.common.data.network.solana

import jp.co.soramitsu.common.model.UniversalWalletIndexedTransaction
import jp.co.soramitsu.common.model.UniversalWalletIndexerPageInfo
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.Base64

/** Merges finalized wallet and token-account activity without assuming an incoming credit names the wallet. */
internal class SolanaRpcHistory(
    private val client: RetrofitSolanaRpcClient,
    private val network: UniversalWalletRegistry.SolanaNetwork,
    private val wallet: String,
    private val assetId: String,
    private val native: Boolean,
    private val decimals: Int
) {
    data class Signature(val id: String, val slot: Long)

    suspend fun page(cursor: String?, requested: Int): SolanaTransactionHistoryPage {
        validate(cursor, requested)
        val limit = requested.coerceAtMost(MAX_TRANSFERS)
        val program = if (native) null else tokenProgram()
        val accounts = if (program == null) listOf(wallet) else tokenFeeds(program)
        // Never apply a saved position to a different set or ordering of accounts.
        val identity = (listOf(network.genesisHash, assetId, program?.programAddress.orEmpty()) + accounts).joinToString(":")
        val prefix = CURSOR_PREFIX + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())) + ":"
        val positions = if (cursor == null) {
            MutableList(accounts.size) { START }
        } else {
            require(cursor.startsWith(prefix))
            cursor.removePrefix(prefix).split(':').toMutableList().also { saved ->
                require(saved.size == accounts.size)
                saved.filterNot { it == START || it == END }.forEach { SolanaPublicKeyCodec.decodeFixedSize(it, 64) }
            }
        }
        val queues = accounts.mapIndexed { index, address ->
            val position = positions[index]
            if (position == END) ArrayDeque() else {
                val before = position.takeUnless { it == START }
                ArrayDeque(client.historySignatures(address, before, MAX_SCANNED + 1))
            }
        }
        val entries = mutableListOf<UniversalWalletIndexedTransaction>()
        val now = System.currentTimeMillis()
        val parser = SolanaRpcTransferParser(network, wallet, assetId, program, decimals, now)
        val emitted = mutableSetOf<String>()
        var scanned = 0
        while (scanned < MAX_SCANNED && entries.size < limit) {
            val next = queues.mapNotNull { it.firstOrNull() }.maxByOrNull { it.slot } ?: break
            val sources = queues.indices.filter { queues[it].firstOrNull() == next }
            for (index in sources) {
                queues[index].removeFirst()
                positions[index] = next.id
            }
            scanned++
            if (next.id in emitted) continue
            val body = client.historyTransaction(next) ?: continue
            val indexes = sources.map { accounts[it] }
            parser.transfer(body, next, accounts, indexes)?.let {
                entries.add(it)
                emitted.add(next.id)
            }
        }
        queues.indices.filter { queues[it].isEmpty() }.forEach { positions[it] = END }
        val next = if (positions.all { it == END }) null else prefix + positions.joinToString(":")
        require(next == null || next != cursor)
        val info = UniversalWalletIndexerPageInfo(nextCursor = next, limit = limit, syncedAtMillis = now)
        require(info.validationErrors().isEmpty())
        return SolanaTransactionHistoryPage(wallet, network.id, network.chainId, assetId, native, entries, info)
    }

    private fun validate(cursor: String?, requested: Int) {
        val valid = runCatching {
            require(requested > 0 && decimals in 0..255)
            SolanaPublicKeyCodec.decode(wallet)
            if (native) {
                require(assetId == network.nativeAsset.id && decimals == network.nativeAsset.decimals)
            } else {
                SolanaPublicKeyCodec.decode(assetId)
            }
            if (cursor != null) require(cursor.length <= 512 && cursor.startsWith(CURSOR_PREFIX))
        }
        if (valid.isFailure) throw SolanaTransactionHistoryException(SolanaTransactionHistoryException.Code.INVALID_INPUT)
    }

    private suspend fun tokenProgram(): SolanaTokenProgram {
        val mint = requireNotNull(client.accountInfo(assetId, SolanaRpcCommitment.Finalized))
        require(!mint.executable)
        return SolanaTokenProgram.entries.single { it.programAddress == mint.ownerProgram }
    }

    private suspend fun tokenFeeds(program: SolanaTokenProgram): List<String> {
        val associated = SolanaTransferTransactionBuilder.deriveAssociatedTokenAccountAddress(wallet, assetId, program)
        val owned = try {
            client.historyTokenAccounts(wallet, program)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Some public providers refuse owner queries. The deterministic ATA is still known.
            emptyList()
        }
        val extras = owned.filter {
            it.mint == assetId && it.walletOwner == wallet && it.ownerProgram == program.programAddress &&
                it.decimals == decimals && it.address != associated && it.address != wallet
        }.map { it.address }.distinct().sorted().take(MAX_EXTRA_ACCOUNTS)
        return listOf(wallet, associated) + extras
    }

    companion object {
        const val CURSOR_PREFIX = "solrpc1:"
        private const val START = "-"
        private const val END = "~"
        private const val MAX_TRANSFERS = 4
        private const val MAX_SCANNED = 8
        // Five independent 88-character signatures plus the feed identity fit the 512-byte cursor contract.
        private const val MAX_EXTRA_ACCOUNTS = 3
    }
}
