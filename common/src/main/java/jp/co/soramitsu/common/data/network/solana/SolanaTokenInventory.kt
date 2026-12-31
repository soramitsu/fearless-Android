package jp.co.soramitsu.common.data.network.solana

import jp.co.soramitsu.common.model.UniversalWalletRegistry
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import java.util.IdentityHashMap

/**
 * Finds the token accounts of a wallet and reads what they hold.
 *
 * The app's nodes are asked first for the whole list. On mainnet, where nearly every public node refuses that query,
 * [listings] may name the accounts instead: they supply addresses only, and every owner, mint, program and amount is
 * read from one of the app's genesis-checked nodes. A service that refused is asked last for a while. A list is kept
 * for [LISTING_LIFETIME_MILLIS], during which only amounts are read again.
 */
internal class SolanaTokenInventory(
    private val listings: List<SolanaTokenAccountListing>,
    private val nowMillis: () -> Long
) {
    /**
     * Token accounts as a node reported them. When [complete] is false, a token that has no row here may still be
     * held, and must keep its last amount.
     */
    data class Reading(val accounts: List<SolanaRpcTokenAccount>, val complete: Boolean)

    private data class Key(val genesisHash: String, val wallet: String)

    /** Accounts by address with their mint; [listedAt] is null when no list was obtained yet. */
    private class Known(val mints: Map<String, String>, val listedAt: Long?, val complete: Boolean)

    private class Refusal(val askLastUntil: Long, val notBefore: Long)

    /** No node could read the accounts, so asking another service for their names would not help. */
    private class NodesUnavailable(cause: Throwable) : Exception(cause)

    private val lock = Any()
    private val remembered = LinkedHashMap<Key, Known>()
    private val refusals = IdentityHashMap<SolanaTokenAccountListing?, Refusal>()

    /** Accounts of [mint] seen in earlier reads; a send can use them while no list is available. */
    fun knownAccounts(wallet: String, genesisHash: String, mint: String): List<String> =
        recall(Key(genesisHash, wallet))?.mints.orEmpty().filterValues { it == mint }.keys.toList()

    /**
     * [heldMints] are the tokens last shown with an amount: each is read directly before a list that leaves it out
     * can change it. Throws when nothing could be read.
     */
    suspend fun read(client: SolanaRpcClient, wallet: String, genesisHash: String, heldMints: Set<String>): Reading {
        val key = Key(genesisHash, wallet)
        val known = recall(key)
        val mainnet = genesisHash == UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH
        val held = heldMints.filterTo(LinkedHashSet()) { runCatching { SolanaPublicKeyCodec.decode(it) }.isSuccess }
        val lookup = Lookup(client, wallet, if (mainnet) WATCHED_MINTS else emptyList(), held, known)

        var ownNodesOnly = !mainnet
        if (known?.listedAt != null && nowMillis() - known.listedAt in 0 until LISTING_LIFETIME_MILLIS) {
            try {
                lookup.amountsAgain(known)?.let { reading ->
                    remember(key, reading.accounts, known.listedAt, known.complete)
                    return reading
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The nodes failed, not the list: do not spend another service's requests on it.
                ownNodesOnly = true
            }
        }
        for (listing in inOrder(ownNodesOnly)) {
            try {
                val reading = if (listing == null) lookup.fromOwnNodes() else lookup.from(listing)
                remember(key, reading.accounts, nowMillis(), listing?.complete ?: true)
                accepted(listing)
                return reading
            } catch (error: CancellationException) {
                throw error
            } catch (_: NodesUnavailable) {
                break
            } catch (error: Exception) {
                refused(listing, error)
            }
        }
        val reading = lookup.withoutList()
        val seen = known?.mints.orEmpty() + reading.accounts.associate { it.address to it.mint }
        remember(key, seen, known?.listedAt, known?.complete ?: false)
        return reading
    }

    /** One refresh of one wallet. */
    private class Lookup(
        private val client: SolanaRpcClient,
        private val wallet: String,
        private val watched: List<String>,
        private val held: Set<String>,
        private val known: Known?
    ) {
        suspend fun fromOwnNodes(): Reading {
            val rows = SolanaTokenProgram.entries.flatMap { program ->
                client.tokenAccounts(wallet, program.programAddress).onEach { require(it.ownerProgram == program.programAddress) }
            }
            require(rows.all { it.walletOwner == wallet }) { "Invalid RPC token identity" }
            return Reading(validated(rows), complete = true)
        }

        suspend fun from(listing: SolanaTokenAccountListing): Reading {
            val named = listing.accountAddresses(wallet)
            if (named.size > MAX_ACCOUNTS) throw SolanaTokenAccountListingException("Too many token accounts")
            val others = known?.mints.orEmpty().keys + associatedAccounts()
            val (listed, found) = accounts(named, others)
                ?: throw SolanaTokenAccountListingException("A listed account does not belong to the wallet")
            if (listing.complete && found.isNotEmpty()) throw SolanaTokenAccountListingException("A funded account was left out")
            return judged(listed + found, listing.complete)
        }

        /** Null when a remembered account was closed or handed over, so the list has to be made again. */
        suspend fun amountsAgain(list: Known): Reading? {
            val (listed, found) = accounts(list.mints.keys.toList(), associatedAccounts()) ?: return null
            return judged(listed + found, list.complete)
        }

        /** Every service refused: accounts the wallet is known or expected to have, of which only funded ones say anything. */
        suspend fun withoutList(): Reading {
            val addresses = (known?.mints.orEmpty().keys + associatedAccounts()).toList()
            return Reading(validated(client.tokenAccountsAt(addresses).filterNotNull().filter(::isFunded)), complete = false)
        }

        /** Reads [named] and [others] from one node: all of the first, and the funded ones of the second. */
        private suspend fun accounts(named: List<String>, others: Set<String>): Pair<List<SolanaRpcTokenAccount>, List<SolanaRpcTokenAccount>>? {
            val unnamed = others - named.toSet()
            val rows = try {
                client.tokenAccountsAt(named + unnamed)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw NodesUnavailable(error)
            }
            val listed = rows.take(named.size)
            if (listed.any { it == null || it.walletOwner != wallet }) return null
            return listed.filterNotNull() to rows.drop(named.size).filterNotNull().filter(::isFunded)
        }

        private fun judged(rows: List<SolanaRpcTokenAccount>, complete: Boolean): Reading {
            if (complete) return Reading(validated(rows), complete = true)
            // Zero is believed for a token only when the accounts that used to hold it were read again.
            val unresolved = held - rows.filter { it.amount.signum() > 0 }.mapTo(mutableSetOf()) { it.mint } - known?.mints.orEmpty().values.toSet()
            return Reading(validated(rows.filterNot { it.mint in unresolved }), unresolved.isEmpty())
        }

        /** Where a wallet normally keeps the watched tokens and those held ones whose account was not seen yet. */
        private fun associatedAccounts(): Set<String> {
            val seen = known?.mints.orEmpty().values.toSet()
            val expected = watched.map { it to SolanaTokenProgram.SplToken } + (held - watched.toSet() - seen).take(MAX_DIRECT_MINTS)
                .flatMap { mint -> SolanaTokenProgram.entries.map { mint to it } }
            return expected.mapTo(LinkedHashSet()) { (mint, program) ->
                SolanaTransferTransactionBuilder.deriveAssociatedTokenAccountAddress(wallet, mint, program)
            }
        }

        private fun isFunded(row: SolanaRpcTokenAccount) = row.walletOwner == wallet && row.amount.signum() > 0

        private fun validated(rows: List<SolanaRpcTokenAccount>): List<SolanaRpcTokenAccount> {
            require(rows.size <= MAX_ACCOUNTS && rows.distinctBy { it.address }.size == rows.size) { "Duplicate RPC token account" }
            require(rows.groupBy { it.mint }.all { (_, accounts) -> accounts.distinctBy { it.decimals to it.ownerProgram }.size == 1 }) {
                "Inconsistent RPC token identity"
            }
            rows.forEach {
                require(it.amount.signum() >= 0 && it.amount.bitLength() <= Long.SIZE_BITS && it.decimals in 0..255) { "Invalid RPC token identity" }
                SolanaPublicKeyCodec.decode(it.address)
                SolanaPublicKeyCodec.decode(it.mint)
            }
            return rows
        }
    }

    /** The app's own nodes (null) and then the services, with those that refused lately at the end. */
    private fun inOrder(ownNodesOnly: Boolean): List<SolanaTokenAccountListing?> {
        if (ownNodesOnly) return listOf(null)
        val now = nowMillis()
        return synchronized(lock) {
            (listOf<SolanaTokenAccountListing?>(null) + listings)
                .filter { (refusals[it]?.notBefore ?: 0) <= now }
                .sortedBy { if ((refusals[it]?.askLastUntil ?: 0) > now) 1 else 0 }
        }
    }

    private fun refused(listing: SolanaTokenAccountListing?, error: Exception) {
        val now = nowMillis()
        val http = (error as? HttpException)?.takeIf { it.code() == HTTP_TOO_MANY_REQUESTS || it.code() == HTTP_UNAVAILABLE }
        val wait = http?.response()?.headers()?.get("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(1, MAX_RETRY_AFTER_SECONDS)
            ?.times(MILLIS_PER_SECOND) ?: if (http == null) 0 else RATE_LIMIT_MILLIS
        synchronized(lock) { refusals[listing] = Refusal(now + maxOf(ASK_LAST_MILLIS, wait), now + wait) }
    }

    private fun accepted(listing: SolanaTokenAccountListing?) = synchronized(lock) { refusals.remove(listing) }

    private fun recall(key: Key): Known? = synchronized(lock) { remembered[key] }

    private fun remember(key: Key, accounts: List<SolanaRpcTokenAccount>, listedAt: Long, complete: Boolean) =
        remember(key, accounts.associate { it.address to it.mint }, listedAt, complete)

    private fun remember(key: Key, mints: Map<String, String>, listedAt: Long?, complete: Boolean) = synchronized(lock) {
        remembered.remove(key)
        if (remembered.size >= MAX_WALLETS) remembered.remove(remembered.keys.first())
        remembered[key] = Known(mints, listedAt, complete)
    }

    companion object {
        const val LISTING_LIFETIME_MILLIS = 2 * 60_000L
        const val ASK_LAST_MILLIS = 5 * 60_000L
        private const val RATE_LIMIT_MILLIS = 30_000L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val MAX_RETRY_AFTER_SECONDS = 24 * 60 * 60L
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_UNAVAILABLE = 503
        private const val MAX_ACCOUNTS = 1_024
        private const val MAX_DIRECT_MINTS = 100
        private const val MAX_WALLETS = 32
        const val USDC_MINT = "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v"
        const val USDT_MINT = "Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB"
        private val WATCHED_MINTS = listOf(USDC_MINT, USDT_MINT)
    }
}
