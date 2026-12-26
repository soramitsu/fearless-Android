package jp.co.soramitsu.polkaswap.impl.data

import java.math.BigInteger
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionGate
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionTracking
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.core.rpc.RpcCalls
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256
import jp.co.soramitsu.polkaswap.api.domain.SwapScope
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraMainChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraTestChainId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class SwapOutcome { UNKNOWN, SUBMITTED, INCLUDED, EXPIRED, DISPATCH_SUCCEEDED, DISPATCH_FAILED }

internal data class SwapReceipt(val scope: SwapScope, val id: String, val hash: String, val outcome: SwapOutcome) {
    val settled: Boolean get() = when (outcome) {
        SwapOutcome.UNKNOWN, SwapOutcome.SUBMITTED -> false
        SwapOutcome.INCLUDED, SwapOutcome.EXPIRED, SwapOutcome.DISPATCH_SUCCEEDED, SwapOutcome.DISPATCH_FAILED -> true
    }
}

internal class PreviousSwap(val receipt: SwapReceipt) : IllegalStateException("Check the previous swap before confirming another one")

/**
 * Serializes an account's swap through the final socket write. This record is what the recovery screen shows and
 * checks; the account's other operations are held by its shared record while the outcome is unknown. Only the
 * original signed bytes in a finalized block, or a complete finalized search through their mortal era, settle an
 * attempt. Signed bytes never leave the journal for signing or transmission on recovery.
 */
@Singleton
class SwapSubmissions internal constructor(
    private val accounts: AccountRepository,
    private val chains: ChainRegistry,
    private val preferences: Preferences,
    private val reader: FinalizedExtrinsicReader,
    private val gate: ExtrinsicSubmissionGate
) {
    @Inject
    constructor(
        accounts: AccountRepository,
        chains: ChainRegistry,
        preferences: Preferences,
        rpc: RpcCalls,
        gate: ExtrinsicSubmissionGate
    ) : this(accounts, chains, preferences, FinalizedExtrinsicReader(rpc), gate)

    private val locks = ConcurrentHashMap<String, Mutex>()
    private val unavailable = ConcurrentHashMap.newKeySet<String>()

    internal suspend fun selection(chainId: String): SwapScope = withContext(Dispatchers.IO) {
        require(chainId == soraMainChainId || chainId == soraTestChainId)
        val chain = chains.getChain(chainId)
        check(chain.id == chainId)
        val wallet = accounts.getSelectedMetaAccount()
        val account = checkNotNull(wallet.accountId(chain)) { "Add a SORA account before swapping" }
        SwapScope(wallet.id, chainId, account.toHexString(withPrefix = false))
    }

    internal suspend fun pending(scope: SwapScope): SwapReceipt? = withContext(Dispatchers.IO) {
        read(scope)?.receipt?.also { settleForAccount(it) }
    }

    /**
     * A settled swap no longer holds the account's other operations: one that may have moved funds once the recovery
     * screen showed it, one that expired or failed now.
     */
    private suspend fun settleForAccount(receipt: SwapReceipt) {
        if (!receipt.settled) return
        val executed = receipt.outcome != SwapOutcome.EXPIRED && receipt.outcome != SwapOutcome.DISPATCH_FAILED
        gate.settled(receipt.scope.chainId, receipt.scope.accountHex.fromHex(), receipt.hash, executed)
    }

    internal suspend fun submit(scope: SwapScope, send: suspend (ExtrinsicSubmissionTracking) -> String): String =
        withContext(Dispatchers.IO) {
            locks.getOrPut(key(scope)) { Mutex() }.withLock {
                pending(scope)?.let { throw PreviousSwap(it) }
                val tracking = Tracking(scope, reader.anchor(scope.chainId))
                try {
                    send(tracking)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A failed acknowledgement commit can poison the in-memory preferences.
                    // Keep the admitted hash visible even then, without permitting a retry.
                    tracking.admittedReceipt?.let { throw PreviousSwap(it) }
                    read(scope)?.let { throw PreviousSwap(it.receipt) }
                    throw error
                }
            }
        }

    /** Check one bounded page. Persist progress only after the entire era has finalized. */
    internal suspend fun checkStatus(expected: SwapReceipt): SwapReceipt = withContext(Dispatchers.IO) {
        val scope = expected.scope
        locks.getOrPut(key(scope)) { Mutex() }.withLock {
            check(selection(scope.chainId) == scope)
            val record = checkNotNull(read(scope))
            check(record.receipt.id == expected.id)
            val included = record.receipt.outcome == SwapOutcome.INCLUDED
            if (record.receipt.settled && !included) return@withLock record.receipt.also { settleForAccount(it) }
            val head = reader.anchor(scope.chainId)
            check(head.genesisHash == record.anchor.genesisHash)
            val last = record.validity.deathBlock - BigInteger.ONE
            val completeEra = head.number >= last
            val end = if (included || completeEra) record.before ?: last.min(head.number) else head.number
            if (end <= record.anchor.number) return@withLock record.receipt
            val count = (end - record.anchor.number).min(PAGE_SIZE).toInt()
            val result = reader.search(scope.chainId, record.signed, end, count, record.anchor)
            val match = result.inclusion
            val next = when {
                match != null -> {
                    check(match.genesisHash == record.anchor.genesisHash && match.transactionHash == record.receipt.hash)
                    check(match.blockNumber > record.anchor.number && match.blockNumber in record.validity.birthBlock..end)
                    check(match.finalizedHeadNumber >= match.blockNumber)
                    val outcome = dispatchOutcome(scope.chainId, match)
                    // Reuse the bounded search cursor so a retry can find the same block after restart.
                    record.copy(receipt = record.receipt.copy(outcome = outcome), before = match.blockNumber)
                }
                included -> record // A later miss can never turn a known inclusion into expiry.
                !completeEra -> record
                else -> {
                    val before = (end - count.toBigInteger()).takeIf { it > record.anchor.number }
                    // A lagging reconnect can clamp the reader's start height. Never skip a block.
                    check(result.checkedBlocks == count && result.nextBeforeHeight == before)
                    if (before == null) record.copy(receipt = record.receipt.copy(outcome = SwapOutcome.EXPIRED))
                    else record.copy(before = before)
                }
            }
            check(selection(scope.chainId) == scope)
            if (next != record) save(scope, record, next)
            settleForAccount(next.receipt)
            next.receipt
        }
    }

    private suspend fun dispatchOutcome(chainId: String, match: FinalizedExtrinsicReader.Inclusion): SwapOutcome {
        return try {
            withTimeoutOrNull(15_000L) {
                reader.dispatchEvents(chainId, match).swapDispatch(match.extrinsicIndex)
            } ?: SwapOutcome.INCLUDED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Pruned state, unsupported metadata or malformed events leave dispatch unknown.
            SwapOutcome.INCLUDED
        }
    }

    /** The user must see the terminal result before a fresh review may submit. */
    internal suspend fun dismiss(expected: SwapReceipt) = withContext(Dispatchers.IO) {
        val scope = expected.scope
        locks.getOrPut(key(scope)) { Mutex() }.withLock {
            check(selection(scope.chainId) == scope)
            val record = checkNotNull(read(scope))
            check(record.receipt == expected && expected.settled)
            save(scope, record, null)
        }
    }

    private inner class Tracking(
        private val scope: SwapScope,
        private val anchor: FinalizedExtrinsicReader.Anchor
    ) : ExtrinsicSubmissionTracking {
        private var validity: ExtrinsicValidity? = null
        private var retained: Record? = null
        private var closed = false
        @Volatile
        var admittedReceipt: SwapReceipt? = null
            private set

        override fun validity(window: ExtrinsicValidity) {
            validity = window
        }

        override fun guard(signedExtrinsic: String, intent: String, authority: MutationExecutionGuard): MutationExecutionGuard {
            authority.check(intent)
            val window = checkNotNull(validity) { "A recoverable swap needs a mortal transaction" }
            check(anchor.genesisHash == "0x" + scope.chainId && window.deathBlock > anchor.number + BigInteger.ONE)
            val receipt = SwapReceipt(scope, UUID.randomUUID().toString(), hash(signedExtrinsic), SwapOutcome.UNKNOWN)
            val record = Record(receipt, signedExtrinsic, anchor, window)
            save(scope, null, record)
            retained = record
            authority.check(intent)
            return object : MutationExecutionGuard by authority {
                override fun <T> runSubmissionIfAuthorized(intentSha256: String, operation: () -> T): T =
                    authority.runSubmissionIfAuthorized(intentSha256) {
                        synchronized(this@Tracking) {
                            check(!closed && admittedReceipt == null && intentSha256 == intent)
                            admittedReceipt = receipt
                        }
                        operation()
                    }
            }
        }

        @Synchronized
        override fun acknowledged(transactionHash: String) {
            val record = checkNotNull(retained)
            check(admittedReceipt != null && !closed && transactionHash == record.receipt.hash)
            val confirmed = record.receipt.copy(outcome = SwapOutcome.SUBMITTED)
            admittedReceipt = confirmed
            save(scope, record, record.copy(receipt = confirmed))
        }

        @Synchronized
        override fun finished() {
            if (closed) return
            closed = true
            if (admittedReceipt == null) retained?.let { save(scope, it, null) }
        }
    }

    private data class Record(
        val receipt: SwapReceipt,
        val signed: String,
        val anchor: FinalizedExtrinsicReader.Anchor,
        val validity: ExtrinsicValidity,
        val before: BigInteger? = null
    )

    private fun key(scope: SwapScope): String {
        require(scope.walletId > 0 && scope.chainId in setOf(soraMainChainId, soraTestChainId))
        require(ACCOUNT.matches(scope.accountHex))
        // An alias of the same signing account must not bypass a pending swap.
        return "polkaswap.pending.v1." + digest(scope.chainId + scope.accountHex)
    }

    @Synchronized
    private fun read(scope: SwapScope): Record? {
        val key = key(scope)
        check(key !in unavailable) { "Swap recovery storage is unavailable" }
        val value = preferences.getString(key) ?: return null
        require(value.length <= MAX_LENGTH + 1024)
        val fields = value.split('\n')
        require(fields.size == 10 && fields.last() == digest(key + value.substringBeforeLast('\n')))
        val id = fields[0]
        require(UUID.fromString(id).toString() == id)
        val receipt = SwapReceipt(scope, id, fields[1], SwapOutcome.valueOf(fields[2]))
        require(hash(fields[3]) == receipt.hash)
        val anchor = FinalizedExtrinsicReader.Anchor("0x" + scope.chainId, fields[4].toBigInteger(), fields[5])
        val window = ExtrinsicValidity(fields[6].toBigInteger(), fields[7].toInt())
        val before = fields[8].takeIf(String::isNotEmpty)?.toBigInteger()
        require(window.deathBlock > anchor.number + BigInteger.ONE)
        require(before == null || before > anchor.number && before < window.deathBlock)
        return Record(receipt, fields[3], anchor, window, before)
    }

    @Synchronized
    private fun save(scope: SwapScope, expected: Record?, next: Record?) {
        check(read(scope) == expected)
        val key = key(scope)
        val encoded = next?.let {
            val payload = listOf(
                it.receipt.id, it.receipt.hash, it.receipt.outcome.name, it.signed, it.anchor.number,
                it.anchor.blockHash, it.validity.birthBlock, it.validity.period, it.before ?: ""
            ).joinToString("\n")
            payload + "\n" + digest(key + payload)
        }
        val stored = try {
            val changes = encoded?.let { mapOf(key to it) }.orEmpty()
            preferences.replaceStringsDurably(changes, if (encoded == null) setOf(key) else emptySet()) &&
                preferences.getString(key) == encoded
        } catch (_: Exception) {
            false
        }
        if (!stored) {
            // Failed commits may still change Android's in-memory preferences.
            unavailable += key
            error("Swap recovery storage is unavailable")
        }
    }

    private companion object {
        const val MAX_LENGTH = 1_000_000
        val PAGE_SIZE = BigInteger.valueOf(32)
        val ACCOUNT = Regex("[0-9a-f]{64}")
        val BYTES = Regex("0x(?:[0-9a-f]{2})+")

        fun hash(signed: String): String {
            require(signed.length <= MAX_LENGTH && BYTES.matches(signed))
            return signed.fromHex().blake2b256().toHexString(withPrefix = true)
        }

        fun digest(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).toHexString(false)
    }
}
