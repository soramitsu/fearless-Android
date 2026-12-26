package jp.co.soramitsu.common.submission

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.math.BigInteger
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionTracking
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.models.IChain
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256
import jp.co.soramitsu.testshared.InMemoryKeyringPreferences
import jp.co.soramitsu.testshared.submission.ExtrinsicNode
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.testshared.submission.accountSubmissionGate
import jp.co.soramitsu.testshared.submission.submissionMessages
import jp.co.soramitsu.testshared.submission.walletExtrinsicService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSubmissionGateTest {
    private val node = ExtrinsicNode()
    private val preferences = InMemoryKeyringPreferences()
    private val journal = AccountHoldJournal(preferences)
    private val extrinsics = walletExtrinsicService(node, preferences)
    private val gate = accountSubmissionGate(node, preferences)
    private val chain = mockk<IChain> { every { id } returns CHAIN }

    @Test
    fun `an extrinsic is recorded before it is sent and dropped once a screen showed that it was sent`() = runBlocking<Unit> {
        var recorded: AccountHoldJournal.Hold? = null
        val hash = gate.submit(CHAIN, ACCOUNT) { tracking ->
            tracking.sendOnce { recorded = journal.read(SCOPE) }
        }

        assertEquals(hash, recorded?.transactionHash)
        assertEquals(BigInteger.valueOf(5), recorded?.nonce)
        assertEquals(recorded, journal.read(SCOPE))

        UserScreen.showsReceipt(hash)
        assertNull(journal.read(SCOPE))
    }

    @Test
    fun `a sent extrinsic whose screen was gone is reported until a screen shows it, also after a restart`() = runBlocking<Unit> {
        val hash = submit("Staking.bond_extra").getOrThrow()
        UserScreen.restarts()
        assertTrue(submit("Staking.bond_extra").exceptionOrNull() is PriorSendUnresolved)

        node.finalize()
        repeat(2) {
            // The app starts again before the message is on screen.
            assertEquals(hash, (submit("Staking.bond_extra").exceptionOrNull() as PriorSendWentThrough).transactionHash)
            UserScreen.restarts()
        }
        val report = submit("Staking.bond_extra").exceptionOrNull()
        assertEquals(ExtrinsicNode.wentThrough(hash), report?.message)
        assertEquals(1, node.executed.size)

        UserScreen.shows(report?.message)
        UserScreen.showsReceipt(submit("Staking.bond_extra").getOrThrow())
        submit("Staking.unbond").getOrThrow()
        assertEquals(3, node.executed.size)
    }

    @Test
    fun `an extrinsic that the user saw was sent does not stop the next one`() = runBlocking<Unit> {
        repeat(3) { UserScreen.showsReceipt(submit("Balances.transfer").getOrThrow()) }
        assertEquals(3, node.executed.size)
    }

    @Test
    fun `after a timeout any other operation of the account is refused until the finalized nonce settles it`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        val unknown = submit("Balances.transfer").exceptionOrNull() as SendOutcomeUnknown
        assertEquals(node.executed.single().hash, unknown.transactionHash)
        assertEquals(ExtrinsicNode.unconfirmed(unknown.transactionHash), unknown.message)

        val held = submit("Staking.bond_extra").exceptionOrNull()
        assertTrue(held is PriorSendUnresolved)
        assertEquals(ExtrinsicNode.UNRESOLVED, held?.message)

        node.finalize()
        val settled = submit("Staking.bond_extra").exceptionOrNull() as PriorSendWentThrough
        assertEquals(unknown.transactionHash, settled.transactionHash)
        assertEquals(ExtrinsicNode.wentThrough(unknown.transactionHash), settled.message)
        assertEquals(1, node.executed.size)
        UserScreen.shows(settled.message)
        submit("Staking.bond_extra").getOrThrow()
        assertEquals(listOf(listOf("Balances.transfer"), listOf("Staking.bond_extra")), node.executed.map { it.calls })
    }

    @Test
    fun `an extrinsic whose era ended unused lets the next one go in the same confirmation`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.NEVER_ARRIVED
        submit("Staking.bond_extra")
        assertTrue(submit("Staking.bond_extra").exceptionOrNull() is PriorSendUnresolved)

        node.expire()
        UserScreen.showsReceipt(submit("Staking.bond_extra").getOrThrow())

        assertEquals(1, node.executed.size)
        assertNull(journal.read(SCOPE))
    }

    @Test
    fun `a payment that emptied and removed its account is reported as unknown, not called unsent`() = runBlocking<Unit> {
        node.finalizeNonce(SCOPE.accountId, BigInteger.valueOf(7))
        node.nextReply = ExtrinsicNode.Reply.LOST
        val sent = submit("Balances.transfer").exceptionOrNull() as SendOutcomeUnknown
        assertEquals(BigInteger.valueOf(7), node.executed.single().nonce)

        // Included, and the balance left was under the existential deposit: the account's nonce starts again at 0.
        node.finalizeNonce(SCOPE.accountId, BigInteger.ZERO)
        assertTrue(submit("Balances.transfer").exceptionOrNull() is PriorSendUnresolved)
        node.expire()
        repeat(2) {
            assertEquals(ExtrinsicNode.unverified(sent.transactionHash), submit("Balances.transfer").exceptionOrNull()?.message)
            UserScreen.restarts()
        }
        assertEquals(1, node.executed.size)

        UserScreen.shows(submit("Balances.transfer").exceptionOrNull()?.message)
        submit("Balances.transfer").getOrThrow()
        assertEquals(2, node.executed.size)
    }

    @Test
    fun `the same account in another wallet is held, another account is not`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        extrinsics.submitExtrinsicForWallet(chain, ACCOUNT, walletId = 1) { call("Staking", "bond_extra", emptyMap()) }

        val otherWallet = extrinsics.submitExtrinsicForWallet(chain, ACCOUNT, walletId = 2) { call("Staking", "unbond", emptyMap()) }
        val otherAccount = extrinsics.submitExtrinsicForWallet(chain, ByteArray(32) { 2 }, walletId = 2) { call("Staking", "unbond", emptyMap()) }

        assertTrue(otherWallet.exceptionOrNull() is PriorSendUnresolved)
        assertTrue(otherAccount.isSuccess)
        assertEquals(listOf(SCOPE.accountId, "02".repeat(32)), node.executed.map { it.account })
    }

    @Test
    fun `the hold survives a restart of the app`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        submit("Staking.bond_extra")

        val restarted = walletExtrinsicService(node, preferences).submitExtrinsic(chain, ACCOUNT) { call("Staking", "bond_extra", emptyMap()) }

        assertTrue(restarted.exceptionOrNull() is PriorSendUnresolved)
        assertEquals(1, node.executed.size)
    }

    @Test
    fun `a second confirmation is refused, not queued, while the first is running`() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        val running = async {
            gate.submit(CHAIN, ACCOUNT) { tracking ->
                started.complete(Unit)
                reply.await()
                tracking.sendOnce()
            }
        }
        started.await()

        // Also by another gate over the same account, such as one of a second service.
        val second = runCatching { accountSubmissionGate(node, preferences).submit(CHAIN, ACCOUNT) { error("must not sign") } }

        assertTrue(second.exceptionOrNull() is PriorSendUnresolved)
        reply.complete(Unit)
        UserScreen.showsReceipt(running.await())
        submit("Staking.bond_extra").getOrThrow()
    }

    @Test
    fun `a failure before the write is not in doubt and holds nothing`() = runBlocking<Unit> {
        val failure = IllegalStateException("socket closed before the write")
        val result = runCatching {
            gate.submit(CHAIN, ACCOUNT) { tracking ->
                try {
                    tracking.prepare()
                    throw failure
                } finally {
                    tracking.finished()
                }
            }
        }

        assertEquals(failure.message, result.exceptionOrNull()?.message)
        assertTrue(result.exceptionOrNull() !is SendOutcomeUnknown)
        assertNull(journal.read(SCOPE))
    }

    @Test
    fun `a submission cancelled after the write stays recorded`() = runBlocking<Unit> {
        val result = runCatching {
            gate.submit(CHAIN, ACCOUNT) { tracking -> tracking.sendOnce { throw CancellationException("screen closed") } }
        }

        assertTrue(result.exceptionOrNull() is CancellationException)
        assertNotNull(journal.read(SCOPE))
        assertTrue(submit("Staking.bond_extra").exceptionOrNull() is PriorSendUnresolved)
    }

    @Test
    fun `nothing leaves without a record, a nonce and a window`() = runBlocking<Unit> {
        var written = 0
        for (known in listOf<(ExtrinsicSubmissionTracking) -> Unit>({}, { it.nonce(BigInteger.ONE) }, { it.validity(WINDOW) })) {
            val result = runCatching {
                gate.submit(CHAIN, ACCOUNT) { tracking ->
                    known(tracking)
                    tracking.guard(SIGNED, INTENT, AllowAll).runSubmissionIfAuthorized(INTENT) { written++ }
                    "sent"
                }
            }
            assertTrue(result.isFailure)
        }
        val full = spyk<Preferences>(InMemoryKeyringPreferences()) { every { replaceStringsDurably(any(), any()) } returns false }
        assertTrue(runCatching { accountSubmissionGate(node, full).submit(CHAIN, ACCOUNT) { it.sendOnce { written++ } } }.isFailure)
        assertEquals(0, written)
    }

    @Test
    fun `an attempt writes once and never after it was closed`() = runBlocking<Unit> {
        var written = 0
        lateinit var late: MutationExecutionGuard
        gate.submit(CHAIN, ACCOUNT) { tracking ->
            val guard = tracking.prepare()
            guard.runSubmissionIfAuthorized(INTENT) { written++ }
            assertThrows(IllegalStateException::class.java) { guard.runSubmissionIfAuthorized(INTENT) { written++ } }
            tracking.finished()
            HASH
        }
        // The unanswered one is resolved, then a guard of a closed attempt that never wrote.
        node.expire()
        runCatching {
            gate.submit(CHAIN, ACCOUNT) { tracking ->
                late = tracking.prepare()
                tracking.finished()
                HASH
            }
        }
        assertThrows(IllegalStateException::class.java) { late.runSubmissionIfAuthorized(INTENT) { written++ } }
        assertEquals(1, written)
    }

    @Test
    fun `a node that cannot be asked, or a record that cannot be read, refuses`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        submit("Staking.bond_extra")
        val offline = AccountSubmissionGate(
            journal,
            mockk { coEvery { finalizedNonce(any(), any()) } throws IllegalStateException("offline") },
            { emptyList() },
            submissionMessages()
        )
        assertThrows(PriorSendUnresolved::class.java) { runBlocking { offline.submit(CHAIN, ACCOUNT) { error("must not sign") } } }
        assertNotNull(journal.read(SCOPE))

        preferences.putString(SCOPE.key, "unreadable")
        assertThrows(PriorSendUnresolved::class.java) { runBlocking { gate.submit(CHAIN, ACCOUNT) { error("must not sign") } } }
    }

    @Test
    fun `a feature that proved the outcome frees the account once its screen showed it, another hash does not`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        submit("XCM.send")
        val hash = node.executed.single().hash
        val another = "0x" + "ee".repeat(32)

        gate.settled(CHAIN, ACCOUNT, another, executed = true)
        UserScreen.showsOutcome(another)
        gate.settled(CHAIN, ACCOUNT, another, executed = false)
        assertTrue(submit("Staking.bond_extra").exceptionOrNull() is PriorSendUnresolved)

        extrinsics.settled(chain, ACCOUNT, hash, executed = true)
        assertTrue(submit("Staking.bond_extra").exceptionOrNull() is PriorSendUnresolved)
        UserScreen.showsOutcome(hash)
        submit("Staking.bond_extra").getOrThrow()
        assertEquals(2, node.executed.size)
    }

    @Test
    fun `an extrinsic proven to have done nothing frees the account without a screen`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        submit("PoolXYK.swap")
        node.finalize()

        extrinsics.settled(chain, ACCOUNT, node.executed.single().hash, executed = false)

        assertNull(journal.read(SCOPE))
        submit("PoolXYK.swap").getOrThrow()
    }

    @Test
    fun `an old message that says the outcome is unknown never stands for the report that nobody saw`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        val stillOpen = submit("Balances.transfer").exceptionOrNull()?.message
        node.finalize()
        // A dApp's request asks for the account while that sheet is open, and its own report is never on screen.
        assertTrue(submit("Staking.bond_extra").exceptionOrNull() is PriorSendWentThrough)
        UserScreen.shows(stillOpen)

        val report = submit("Balances.transfer").exceptionOrNull()
        assertTrue(report is PriorSendWentThrough)
        assertEquals(1, node.executed.size)
        // A sheet may show the report with words of its own around it.
        UserScreen.shows("Not sent. ${report?.message} OK")
        submit("Balances.transfer").getOrThrow()
        assertEquals(2, node.executed.size)
    }

    @Test
    fun `a receipt that something was sent does not stand for the report that it went through`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        submit("Balances.transfer")
        node.finalize()
        val report = submit("Balances.transfer").exceptionOrNull() as PriorSendWentThrough

        UserScreen.showsReceipt(report.transactionHash)

        assertTrue(submit("Balances.transfer").exceptionOrNull() is PriorSendWentThrough)
    }

    @Test
    fun `a storage failure while a feature settles is no failure of its screen, and the hold stays`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.LOST
        submit("PoolXYK.swap")
        val hash = node.executed.single().hash
        val failing = object : Preferences by preferences {
            override val durableStorageIdentity: Any = this
            override fun replaceStringsDurably(updates: Map<String, String>, removals: Set<String>): Boolean = error("disk full")
        }

        accountSubmissionGate(node, failing).settled(CHAIN, ACCOUNT, hash, executed = false)

        assertEquals(hash, journal.read(SCOPE)?.transactionHash)
    }

    @Test
    fun `records of an earlier version hold and settle with the account's own`() = runBlocking<Unit> {
        val old = SubstratePendingSend("0x" + "cd".repeat(32), BigInteger.valueOf(5), BigInteger.valueOf(1_063), acknowledged = false)
        val unsettled = mutableListOf(old)
        val scopes = mutableListOf<AccountHoldJournal.Scope>()
        val updated = accountSubmissionGate(node, preferences) { scope ->
            scopes += scope
            unsettled.map { HeldSubmission(it) { unsettled -= it } }
        }

        assertTrue(runCatching { updated.submit(CHAIN, ACCOUNT) { error("must not sign") } }.exceptionOrNull() is PriorSendUnresolved)
        assertEquals(listOf(SCOPE), scopes)
        assertEquals(listOf(old), unsettled)

        node.expire()
        updated.submit(CHAIN, ACCOUNT) { it.sendOnce() }
        assertEquals(emptyList<SubstratePendingSend>(), unsettled)
    }

    private suspend fun submit(call: String): Result<String> = extrinsics.submitExtrinsic(chain, ACCOUNT) {
        call(call.substringBefore('.'), call.substringAfter('.'), emptyMap())
    }

    /** Records and writes one extrinsic as ExtrinsicService does; [onWrite] runs once it is on its way. */
    private fun ExtrinsicSubmissionTracking.sendOnce(onWrite: () -> Unit = {}): String = try {
        prepare().runSubmissionIfAuthorized(INTENT) { }
        onWrite()
        acknowledged(HASH)
        HASH
    } finally {
        finished()
    }

    private fun ExtrinsicSubmissionTracking.prepare(): MutationExecutionGuard {
        validity(WINDOW)
        nonce(BigInteger.valueOf(5))
        return guard(SIGNED, INTENT, AllowAll)
    }

    private object AllowAll : MutationExecutionGuard {
        override fun <T> runIfAuthorized(intentSha256: String, operation: () -> T): T = operation()
    }

    private companion object {
        val CHAIN = "6b".repeat(32)
        val ACCOUNT = ByteArray(32) { 1 }
        val SCOPE = AccountHoldJournal.Scope(CHAIN, ACCOUNT)
        val WINDOW = ExtrinsicValidity(BigInteger.valueOf(1_000), 64)
        val INTENT = "aa".repeat(32)
        const val SIGNED = "0x04010203"
        val HASH = SIGNED.fromHex().blake2b256().toHexString(withPrefix = true)
    }
}
