package jp.co.soramitsu.wallet.impl.domain

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionTracking
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.data.network.blockchain.FakeSubstrateNode
import jp.co.soramitsu.wallet.impl.data.network.blockchain.PriorSendUnresolved
import jp.co.soramitsu.wallet.impl.data.network.blockchain.PriorSendWentThrough
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SendOutcomeUnknown
import jp.co.soramitsu.wallet.impl.data.network.blockchain.finality
import jp.co.soramitsu.wallet.impl.data.network.blockchain.submitTracked
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionJournal
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionPendingException
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionTracking
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossChainSubmissionsTest {

    private val values = ConcurrentHashMap<String, String>()
    private val preferences = mockk<Preferences> {
        every { durableStorageIdentity } returns Any()
        every { getString(any()) } answers { values[firstArg()] }
        every { replaceStringsDurably(any(), any()) } answers {
            secondArg<Set<String>>().forEach(values::remove)
            values.putAll(firstArg<Map<String, String>>())
            true
        }
    }
    private val journal = CrossChainSubmissionJournal(preferences)
    private val reader = mockk<FinalizedExtrinsicReader> {
        coEvery { anchor(CHAIN) } returns ANCHOR
    }
    private val submissions = CrossChainSubmissions(journal, reader)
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
    fun `a plain transfer is kept with its nonce while it is sent and dropped once a node acknowledges it`() = runBlocking<Unit> {
        val node = FakeSubstrateNode()
        val gated = CrossChainSubmissions(journal, node.finality())
        var kept: CrossChainSubmissionJournal.Submission? = null

        val hash = gated.sendTransfer(SCOPE, PLAIN) { tracking ->
            node.submitTracked(object : ExtrinsicSubmissionTracking by tracking {
                override fun acknowledged(transactionHash: String) {
                    kept = journal.read(SCOPE)
                    tracking.acknowledged(transactionHash)
                }
            }).getOrThrow()
        }

        assertEquals(kept?.transactionHash, hash)
        assertEquals(BigInteger.valueOf(5), kept?.nonce)
        assertEquals(null, journal.read(SCOPE))
    }

    @Test
    fun `an unanswered plain transfer is in doubt and refuses the next one until its nonce or window settles it`() = runBlocking<Unit> {
        val node = FakeSubstrateNode()
        val gated = CrossChainSubmissions(journal, node.finality())
        node.loseNextReply = true
        val unknown = assertThrows(SendOutcomeUnknown::class.java) { runBlocking { gated.sendTransfer(SCOPE, PLAIN) { node.submitTracked(it).getOrThrow() } } }
        val record = checkNotNull(journal.read(SCOPE))
        assertEquals(record.transactionHash, unknown.transactionHash)

        // Pooled, not final: the nonce in the finalized head has not moved and the window is open.
        assertThrows(PriorSendUnresolved::class.java) { runBlocking { gated.sendTransfer(SCOPE, OTHER) { node.submitTracked(it).getOrThrow() } } }
        // A lookup that fails keeps the record.
        coEvery { reader.anchor(CHAIN) } throws IllegalStateException("offline")
        assertThrows(PriorSendUnresolved::class.java) {
            runBlocking { CrossChainSubmissions(journal, reader).sendTransfer(SCOPE, OTHER) { error("must not sign") } }
        }
        assertEquals(record, journal.read(SCOPE))
        assertEquals(1, node.submitted.size)

        // Finalized with its nonce: reported once with its hash, then the next transfer goes on.
        node.finalizedNonce += BigInteger.ONE
        val reported = assertThrows(PriorSendWentThrough::class.java) {
            runBlocking { gated.sendTransfer(SCOPE, OTHER) { error("must not sign") } }
        }
        assertEquals(record.transactionHash, reported.transactionHash)
        assertEquals(null, journal.read(SCOPE))
        gated.sendTransfer(SCOPE, OTHER) { node.submitTracked(it).getOrThrow() }
        assertEquals(2, node.submitted.size)
    }

    @Test
    fun `an unused nonce past the finalized window lets the next transfer go on`() = runBlocking<Unit> {
        val node = FakeSubstrateNode()
        val gated = CrossChainSubmissions(journal, node.finality())
        node.loseNextReply = true
        assertThrows(SendOutcomeUnknown::class.java) { runBlocking { gated.sendTransfer(SCOPE, PLAIN) { node.submitTracked(it).getOrThrow() } } }
        val lastValid = checkNotNull(journal.read(SCOPE)?.validity).deathBlock - BigInteger.ONE

        node.finalizedHead = lastValid - BigInteger.ONE
        assertThrows(PriorSendUnresolved::class.java) { runBlocking { gated.sendTransfer(SCOPE, PLAIN) { error("must not sign") } } }
        node.finalizedHead = lastValid
        node.submitted.clear()
        gated.sendTransfer(SCOPE, PLAIN) { node.submitTracked(it).getOrThrow() }

        assertEquals(1, node.submitted.size)
        assertEquals(null, journal.read(SCOPE))
    }

    @Test
    fun `a failure before the bytes leave is not in doubt and keeps nothing`() = runBlocking<Unit> {
        val node = FakeSubstrateNode()
        val gated = CrossChainSubmissions(journal, node.finality())
        val refused = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                gated.sendTransfer(SCOPE, PLAIN) { tracking ->
                    try {
                        tracking.validity(jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity(BigInteger.valueOf(100), 64))
                        tracking.nonce(BigInteger.valueOf(5))
                        tracking.guard("0x04010707", "aa".repeat(32), allowAll)
                        error("socket closed before the write")
                    } finally {
                        tracking.finished()
                    }
                }
            }
        }
        assertEquals("socket closed before the write", refused.message)
        assertEquals(null, journal.read(SCOPE))
    }

    @Test
    fun `a transfer without a known nonce or window is never retained or sent`() = runBlocking<Unit> {
        val node = FakeSubstrateNode()
        val gated = CrossChainSubmissions(journal, node.finality())
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                gated.sendTransfer(SCOPE, PLAIN) { tracking ->
                    try {
                        tracking.nonce(BigInteger.valueOf(5))
                        tracking.guard("0x04010707", "aa".repeat(32), allowAll)
                        "0x"
                    } finally {
                        tracking.finished()
                    }
                }
            }
        }
        assertEquals(null, journal.read(SCOPE))
    }

    @Test
    fun `an unsettled cross-chain transfer refuses a plain one and stays`() = runBlocking<Unit> {
        val retained = journal.retain(SCOPE, DETAILS, "0x01020304", "aa".repeat(32), ANCHOR, null)

        assertThrows(PriorSendUnresolved::class.java) {
            runBlocking { submissions.sendTransfer(SCOPE, PLAIN) { error("must not sign") } }
        }

        assertEquals(retained, journal.read(SCOPE))
    }

    @Test
    fun `a plain transfer record also holds back a cross-chain transfer`() = runBlocking<Unit> {
        val node = FakeSubstrateNode()
        node.loseNextReply = true
        assertThrows(SendOutcomeUnknown::class.java) {
            runBlocking { CrossChainSubmissions(journal, node.finality()).sendTransfer(SCOPE, PLAIN) { node.submitTracked(it).getOrThrow() } }
        }

        assertThrows(CrossChainSubmissionPendingException::class.java) {
            runBlocking { submissions.send(SCOPE, DETAILS, provider) { error("must not sign") } }
        }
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
        val PLAIN = DETAILS.copy(destinationChainId = CHAIN)
        val OTHER = PLAIN.copy(recipient = "another recipient", amountInPlanks = BigInteger.ONE)
        val allowAll = object : MutationExecutionGuard {
            override fun <T> runIfAuthorized(intentSha256: String, operation: () -> T): T = operation()
        }
    }
}
