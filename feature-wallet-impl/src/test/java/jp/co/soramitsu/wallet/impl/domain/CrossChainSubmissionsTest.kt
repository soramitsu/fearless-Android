package jp.co.soramitsu.wallet.impl.domain

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.math.BigInteger
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.SendOutcomeUnknown
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.testshared.InMemoryKeyringPreferences
import jp.co.soramitsu.testshared.submission.ExtrinsicNode
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.testshared.submission.accountSubmissionGate
import jp.co.soramitsu.testshared.submission.walletExtrinsicService
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionJournal
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionPendingException
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionReconciler
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionTracking
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossChainSubmissionsTest {

    private val preferences = InMemoryKeyringPreferences()
    private val journal = CrossChainSubmissionJournal(preferences)
    private val reader = mockk<FinalizedExtrinsicReader> {
        coEvery { anchor(CHAIN) } returns ANCHOR
    }
    private val node = ExtrinsicNode()
    private val extrinsics = walletExtrinsicService(node, preferences, journal)
    private val submissions = CrossChainSubmissions(journal, reader, accountSubmissionGate(node, preferences, journal))
    private val chain = mockk<Chain> { every { id } returns CHAIN }
    private val provider = mockk<KeypairProvider>()

    @Test
    fun `the scope is the wallet, the origin network and the sender account`() {
        val chain = mockk<Chain> { every { id } returns "0x" + CHAIN.uppercase() }

        val scope = submissions.scope(7, chain, ByteArray(32) { 1 })

        assertEquals(CrossChainSubmissionJournal.Scope(7, CHAIN, "01".repeat(32)), scope)
    }

    @Test
    fun `a transfer is sent with a tracked, wallet-bound submission anchored before signing`() = runBlocking<Unit> {
        val result = submissions.send(SCOPE, DETAILS, provider) { submission ->
            assertEquals(SCOPE.walletId, submission.walletId)
            assertSame(provider, submission.keypairProvider)
            assertTrue(submission.tracking is CrossChainSubmissionTracking)
            "0xhash"
        }

        assertEquals("0xhash", result)
        coVerify(exactly = 1) { reader.anchor(CHAIN) }
    }

    @Test
    fun `no transfer is signed while an earlier one is unsettled`() = runBlocking<Unit> {
        journal.retain(SCOPE, DETAILS, "0x01020304", "aa".repeat(32), ANCHOR, null)
        var sent = false

        assertThrows(CrossChainSubmissionPendingException::class.java) {
            runBlocking { submissions.send(SCOPE, DETAILS, provider) { sent = true } }
        }

        assertEquals(false, sent)
        assertEquals("0x01020304", submissions.pending(SCOPE)?.signedExtrinsic)
        coVerify(exactly = 0) { reader.anchor(any()) }
    }

    @Test
    fun `an unanswered cross-chain transfer holds every other operation until its own screen shows the outcome`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        assertThrows(SendOutcomeUnknown::class.java) { runBlocking { sendCrossChain() } }
        val pending = checkNotNull(submissions.pending(SCOPE))
        assertEquals(node.executed.single().hash, pending.transactionHash)

        assertTrue(extrinsics.submitExtrinsic(chain, ACCOUNT) {}.exceptionOrNull() is PriorSendUnresolved)
        assertThrows(CrossChainSubmissionPendingException::class.java) { runBlocking { sendCrossChain() } }

        // The cross-chain screen finds it in a finalized block, so the next operation need not report it again.
        val inclusion = inclusionOf(pending)
        coEvery { reader.search(CHAIN, pending.signedExtrinsic, any(), any(), any()) } returns
            FinalizedExtrinsicReader.SearchResult(inclusion, null, 1)
        assertEquals(CrossChainSubmissionReconciler.Outcome.Included(pending, inclusion), submissions.check(SCOPE, pending.attemptId))
        assertTrue(extrinsics.submitExtrinsic(chain, ACCOUNT) {}.exceptionOrNull() is PriorSendUnresolved)
        UserScreen.showsOutcome(pending.transactionHash)
        extrinsics.submitExtrinsic(chain, ACCOUNT) {}.getOrThrow()
        assertEquals(2, node.executed.size)
    }

    @Test
    fun `an acknowledged cross-chain transfer stays for its own screen and holds nothing else`() = runBlocking<Unit> {
        UserScreen.showsReceipt(sendCrossChain())

        assertEquals(true, submissions.pending(SCOPE)?.acknowledged)
        extrinsics.submitExtrinsic(chain, ACCOUNT) {}.getOrThrow()
        assertEquals(2, node.executed.size)
    }

    @Test
    fun `an unanswered operation also holds back a cross-chain transfer, which keeps no record of its own`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        extrinsics.submitExtrinsic(chain, ACCOUNT) {}

        assertThrows(PriorSendUnresolved::class.java) { runBlocking { sendCrossChain() } }

        assertEquals(null, submissions.pending(SCOPE))
        assertEquals(1, node.executed.size)
    }

    private suspend fun sendCrossChain(): String = submissions.send(SCOPE, DETAILS, provider) { submission ->
        extrinsics.submitTrackedExtrinsicForWallet(chain, ACCOUNT, SCOPE.walletId, { AllowAll }, submission.tracking) {}.getOrThrow()
    }

    private fun inclusionOf(submission: CrossChainSubmissionJournal.Submission) = FinalizedExtrinsicReader.Inclusion(
        genesisHash = "0x$CHAIN",
        transactionHash = submission.transactionHash,
        blockHash = "0x" + "ee".repeat(32),
        blockNumber = BigInteger.valueOf(1_001),
        extrinsicIndex = 2,
        finalizedHeadHash = "0x" + "bb".repeat(32),
        finalizedHeadNumber = BigInteger.valueOf(1_010)
    )

    private object AllowAll : MutationExecutionGuard {
        override fun <T> runIfAuthorized(intentSha256: String, operation: () -> T): T = operation()
    }

    private companion object {
        val CHAIN = "6b".repeat(32)
        val SCOPE = CrossChainSubmissionJournal.Scope(1, CHAIN, "01".repeat(32))
        val DETAILS = CrossChainSubmissionJournal.Details(
            destinationChainId = "7e".repeat(32),
            assetId = "lld",
            symbol = "LLD",
            precision = 12,
            recipient = "recipient",
            amountInPlanks = BigInteger.TEN
        )
        val ANCHOR = FinalizedExtrinsicReader.Anchor("0x$CHAIN", BigInteger.valueOf(1_000), "0x" + "bb".repeat(32))
        val ACCOUNT = ByteArray(32) { 1 }
    }
}
