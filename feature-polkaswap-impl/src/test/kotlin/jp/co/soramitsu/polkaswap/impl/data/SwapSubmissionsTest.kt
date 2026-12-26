package jp.co.soramitsu.polkaswap.impl.data

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionGate
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256
import jp.co.soramitsu.polkaswap.api.domain.SwapScope
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraMainChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraTestChainId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Synthetic bytes and a simulated socket boundary. There is no signing key or live node. */
class SwapSubmissionsTest {
    private val scope = SwapScope(7, soraMainChainId, "07".repeat(32))
    private val signed = "0x10203040"
    private val hash = signed.fromHex().blake2b256().toHexString(withPrefix = true)
    private val anchor = FinalizedExtrinsicReader.Anchor("0x" + scope.chainId, 100.toBigInteger(), "0x" + "ab".repeat(32))
    private val window = ExtrinsicValidity(101.toBigInteger(), 64)
    private val disk = mutableMapOf<String, String>()
    private var failCommit = false
    private val accounts = mockk<AccountRepository>()
    private val registry = mockk<ChainRegistry>()
    private val reader = mockk<FinalizedExtrinsicReader>()
    private val gate = mockk<ExtrinsicSubmissionGate> { coEvery { settled(any(), any(), any(), any()) } returns Unit }
    private val preferences = mockk<Preferences>()
    private var writes = 0

    private val authority = object : MutationExecutionGuard {
        override fun <T> runIfAuthorized(intentSha256: String, operation: () -> T): T {
            check(intentSha256 == "reviewed")
            return operation()
        }
    }

    private fun restarted() = SwapSubmissions(accounts, registry, preferences, reader, gate)

    @Before fun setUp() {
        val chain = mockk<Chain> {
            every { id } returns soraMainChainId
            every { ecosystem } returns Ecosystem.Substrate
            every { externalApi } returns null
        }
        val wallet = mockk<MetaAccount> {
            every { id } returns 7
            every { chainAccounts } returns emptyMap()
            every { substrateAccountId } returns ByteArray(32) { 7 }
        }
        coEvery { accounts.getSelectedMetaAccount() } returns wallet
        coEvery { registry.getChain(soraMainChainId) } returns chain
        coEvery { reader.anchor(soraMainChainId) } returns anchor
        every { preferences.getString(any()) } answers { disk[firstArg()] }
        every { preferences.replaceStringsDurably(any(), any()) } answers {
            if (!failCommit) {
                disk.putAll(firstArg<Map<String, String>>())
                secondArg<Set<String>>().forEach { disk.remove(it) }
            }
            !failCommit
        }
    }

    private suspend fun interrupted(acknowledge: Boolean = false): SwapReceipt {
        val journal = restarted()
        val call = runCatching {
            journal.submit(scope) { tracker ->
                tracker.validity(window)
                val gate = tracker.guard(signed, "reviewed", authority)
                gate.runSubmissionIfAuthorized("reviewed") {
                    assertTrue(disk.values.single().contains(signed))
                    writes++
                }
                if (!acknowledge) throw CancellationException("process stopped after socket admission")
                tracker.acknowledged(hash)
                tracker.finished()
                hash
            }
        }
        if (acknowledge) assertEquals(hash, call.getOrThrow()) else assertTrue(call.exceptionOrNull() is CancellationException)
        return checkNotNull(restarted().pending(scope))
    }

    @Test fun interruptedOutputSurvivesRestartAndBlocksTheAccountBeforeAnyNewSubmission() = runBlocking {
        val receipt = interrupted()
        val next = restarted()
        assertEquals(hash, receipt.hash)
        assertEquals(SwapOutcome.UNKNOWN, receipt.outcome)
        assertEquals(scope, next.selection(scope.chainId))
        for (sender in listOf(scope, scope.copy(walletId = 8))) {
            val error = runCatching { next.submit(sender) { writes++; "unexpected" } }.exceptionOrNull()
            assertTrue(error is PreviousSwap)
        }
        assertEquals(1, writes)
        coVerify(exactly = 1) { reader.anchor(soraMainChainId) }
        assertNull(next.pending(scope.copy(chainId = soraTestChainId)))
        assertNull(next.pending(scope.copy(accountHex = "09".repeat(32))))
        assertTrue(runCatching { next.dismiss(receipt) }.isFailure)
        assertEquals(receipt, restarted().pending(scope))
    }

    @Test fun onlyExactFinalizedInclusionSettlesAndItMustBeSeenBeforeRelease() = runBlocking {
        val receipt = interrupted(acknowledge = true)
        assertEquals(SwapOutcome.SUBMITTED, receipt.outcome)
        val height = 103.toBigInteger()
        val head = anchor.copy(number = height, blockHash = "0x" + "34".repeat(32))
        val included = FinalizedExtrinsicReader.Inclusion(head.genesisHash, hash, head.blockHash, height, 1, head.blockHash, height)
        coEvery { reader.anchor(soraMainChainId) } returns head
        coEvery { reader.search(soraMainChainId, signed, height, 3, anchor) } returnsMany listOf(
            FinalizedExtrinsicReader.SearchResult(included.copy(transactionHash = "0x" + "00".repeat(32)), null, 1),
            FinalizedExtrinsicReader.SearchResult(included, null, 1)
        )
        assertTrue(runCatching { restarted().checkStatus(receipt) }.isFailure)
        assertEquals(receipt, restarted().pending(scope))
        val result = restarted().checkStatus(receipt)
        assertEquals(SwapOutcome.INCLUDED, result.outcome)
        assertEquals(result, restarted().pending(scope))
        coVerify(atLeast = 1) { gate.settled(scope.chainId, match { it.contentEquals(ByteArray(32) { 7 }) }, hash, executed = true) }
        assertTrue(runCatching { restarted().submit(scope) { writes++; "unexpected" } }.exceptionOrNull() is PreviousSwap)
        assertTrue(runCatching { restarted().dismiss(result.copy(id = "different")) }.isFailure)
        restarted().dismiss(result)
        assertNull(restarted().pending(scope))
        assertEquals(1, writes)
    }

    @Test fun dispatchIsDurableAndAnInclusionCanRetryWithoutResubmissionOrExpiry() = runBlocking {
        for (outcome in listOf(SwapOutcome.DISPATCH_SUCCEEDED, SwapOutcome.DISPATCH_FAILED)) {
            coEvery { reader.anchor(soraMainChainId) } returns anchor
            val receipt = interrupted()
            val height = 103.toBigInteger()
            val head = anchor.copy(number = height, blockHash = "0x" + "34".repeat(32))
            val index = if (outcome == SwapOutcome.DISPATCH_SUCCEEDED) 0 else 1
            val hit = FinalizedExtrinsicReader.Inclusion(head.genesisHash, hash, head.blockHash, height, index, head.blockHash, height)
            val page = FinalizedExtrinsicReader.SearchResult(hit, null, 1)
            coEvery { reader.anchor(soraMainChainId) } returns head
            coEvery { reader.search(soraMainChainId, signed, height, 3, anchor) } returnsMany listOf(
                page, FinalizedExtrinsicReader.SearchResult(null, null, 3), page
            )
            coEvery { reader.dispatchEvents(soraMainChainId, hit) } throws IOException("pruned")
            val included = restarted().checkStatus(receipt)
            assertEquals(SwapOutcome.INCLUDED, included.outcome)
            coEvery { reader.anchor(soraMainChainId) } returns head.copy(number = 900.toBigInteger())
            assertEquals(included, restarted().checkStatus(included))
            coEvery { reader.dispatchEvents(soraMainChainId, hit) } returns
                SwapDispatchTest.dispatch("08" + SwapDispatchTest.SUCCESS + SwapDispatchTest.FAILED)
            val result = restarted().checkStatus(included)
            assertEquals(outcome, result.outcome)
            // Only a swap that failed in a finalized block changed nothing.
            coVerify(atLeast = 1) { gate.settled(scope.chainId, any(), hash, executed = outcome == SwapOutcome.DISPATCH_SUCCEEDED) }
            assertEquals(result, restarted().pending(scope))
            assertTrue(runCatching { restarted().submit(scope) { writes++; "unexpected" } }.exceptionOrNull() is PreviousSwap)
            assertTrue(runCatching { restarted().dismiss(included) }.isFailure)
            restarted().dismiss(result)
            assertNull(restarted().pending(scope))
        }
        assertEquals(2, writes)
    }

    @Test fun missesAndPrunedOrLaggingPagesCannotUnlockAnExpiredSwap() = runBlocking {
        val receipt = interrupted()
        val recent = anchor.copy(number = 110.toBigInteger())
        val old = anchor.copy(number = 900.toBigInteger())
        coEvery { reader.anchor(soraMainChainId) } returnsMany listOf(recent, old)
        coEvery { reader.search(soraMainChainId, signed, recent.number, 10, anchor) } returns
            FinalizedExtrinsicReader.SearchResult(null, null, 10)
        assertEquals(receipt, restarted().checkStatus(receipt))
        coVerify(exactly = 0) { gate.settled(any(), any(), any(), any()) }
        coEvery { reader.search(soraMainChainId, signed, 164.toBigInteger(), 32, anchor) } throws IOException("pruned")
        assertTrue(runCatching { restarted().checkStatus(receipt) }.isFailure)
        coEvery { reader.search(soraMainChainId, signed, 164.toBigInteger(), 32, anchor) } returnsMany listOf(
            FinalizedExtrinsicReader.SearchResult(null, 130.toBigInteger(), 32),
            FinalizedExtrinsicReader.SearchResult(null, 132.toBigInteger(), 32)
        )
        assertTrue(runCatching { restarted().checkStatus(receipt) }.isFailure)
        assertEquals(receipt, restarted().checkStatus(receipt))
        // Restart between the two pages. Only a full final page can settle this attempt.
        coEvery { reader.search(soraMainChainId, signed, 132.toBigInteger(), 32, anchor) } returnsMany listOf(
            FinalizedExtrinsicReader.SearchResult(null, null, 31),
            FinalizedExtrinsicReader.SearchResult(null, null, 32)
        )
        assertTrue(runCatching { restarted().checkStatus(receipt) }.isFailure)
        val result = restarted().checkStatus(receipt)
        assertEquals(SwapOutcome.EXPIRED, result.outcome)
        assertEquals(result, restarted().pending(scope))
        coVerify(atLeast = 1) { gate.settled(scope.chainId, any(), hash, executed = false) }
        restarted().dismiss(result)
        assertTrue(disk.isEmpty())
        assertEquals(1, writes)
    }

    @Test fun failedPersistenceMalformedRecordsAndMissingMortalityFailClosed() = runBlocking {
        val live = restarted()
        assertTrue(runCatching { live.submit(scope) { it.guard(signed, "reviewed", authority); "unexpected" } }.isFailure)
        assertTrue(disk.isEmpty())
        failCommit = true
        assertTrue(runCatching {
            live.submit(scope) {
                it.validity(window)
                it.guard(signed, "reviewed", authority).runSubmissionIfAuthorized("reviewed") { writes++ }
                "unexpected"
            }
        }.isFailure)
        assertTrue(runCatching { live.pending(scope) }.isFailure)
        assertEquals(0, writes)
        failCommit = false
        interrupted()
        val key = disk.keys.single()
        disk[key] = disk.getValue(key).replace(signed, "0xff")
        assertTrue(runCatching { restarted().submit(scope) { writes++; "unexpected" } }.isFailure)
        assertEquals(1, writes)
    }

    @Test fun failedAcknowledgementCommitStillDisplaysTheHashAndBlocksAnotherSignature() = runBlocking {
        val journal = restarted()
        val error = runCatching {
            journal.submit(scope) {
                it.validity(window)
                it.guard(signed, "reviewed", authority).runSubmissionIfAuthorized("reviewed") { writes++ }
                failCommit = true
                try {
                    it.acknowledged(hash)
                } finally {
                    it.finished()
                }
                hash
            }
        }.exceptionOrNull() as PreviousSwap
        assertEquals(hash, error.receipt.hash)
        assertEquals(SwapOutcome.SUBMITTED, error.receipt.outcome)
        assertTrue(runCatching { journal.submit(scope) { writes++; hash } }.isFailure)
        assertEquals(SwapOutcome.UNKNOWN, restarted().pending(scope)?.outcome)
        assertEquals(1, writes)
    }

    @Test fun provenPreflightVetoReleasesButTheClosedWriterCannotRunLater() = runBlocking {
        lateinit var gate: MutationExecutionGuard
        val result = runCatching {
            restarted().submit(scope) {
                it.validity(window)
                gate = it.guard(signed, "reviewed", authority)
                it.finished()
                throw IOException("not sent")
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(runCatching { gate.runSubmissionIfAuthorized("reviewed") { writes++ } }.isFailure)
        assertNull(restarted().pending(scope))
        assertEquals(0, writes)
    }

    @Test fun twoScreensCannotEnterTheSendBlockTogetherOrUseTheWriterTwice() = runBlocking {
        val journal = restarted()
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val first = async {
            runCatching {
                journal.submit(scope) { tracking ->
                    entered.complete(Unit)
                    proceed.await()
                    tracking.validity(window)
                    val gate = tracking.guard(signed, "reviewed", authority)
                    gate.runSubmissionIfAuthorized("reviewed") { writes++ }
                    assertTrue(runCatching { gate.runSubmissionIfAuthorized("reviewed") { writes++ } }.isFailure)
                    tracking.finished()
                    throw IOException("reply lost")
                }
            }
        }
        entered.await()
        val second = async { runCatching { journal.submit(scope) { writes++; "unexpected" } } }
        proceed.complete(Unit)
        assertTrue(first.await().exceptionOrNull() is PreviousSwap)
        assertTrue(second.await().exceptionOrNull() is PreviousSwap)
        assertEquals(1, writes)
    }

    @Test fun aMismatchedNodeReplyCannotReplaceTheLocallyComputedHash() = runBlocking {
        val failure = runCatching {
            restarted().submit(scope) {
                it.validity(window)
                it.guard(signed, "reviewed", authority).runSubmissionIfAuthorized("reviewed") { writes++ }
                try {
                    it.acknowledged("0x" + "01".repeat(32))
                } finally {
                    it.finished()
                }
                "wrong"
            }
        }.exceptionOrNull() as PreviousSwap
        assertEquals(hash, failure.receipt.hash)
        assertEquals(SwapOutcome.UNKNOWN, failure.receipt.outcome)
        assertEquals(failure.receipt, restarted().pending(scope))
        assertEquals(1, writes)
    }

    @Test fun aChangedAccountOrChainCannotReleaseAnOldResult() = runBlocking {
        val receipt = interrupted()
        assertTrue(runCatching { restarted().checkStatus(receipt.copy(scope = scope.copy(walletId = 9))) }.isFailure)
        assertTrue(runCatching { restarted().selection("another chain") }.isFailure)
        assertFalse(receipt.settled)
        assertEquals(receipt, restarted().pending(scope))
    }
}
