package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import java.io.IOException
import java.util.UUID
import jp.co.soramitsu.common.data.network.send.PendingWalletSend
import jp.co.soramitsu.common.data.network.send.ReviewedWalletSend
import jp.co.soramitsu.common.data.network.send.SolanaSendNetworkIdentity
import jp.co.soramitsu.common.data.network.send.WalletSendJournal
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.sendGateMessage
import jp.co.soramitsu.testshared.InMemoryKeyringPreferences
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.testshared.submission.submissionMessages
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.NativeSendNeverLandedException.Reason
import jp.co.soramitsu.wallet.impl.presentation.send.NativeSendError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A Bitcoin or Solana payment that went through while the user was not told, and is then entered again: the second one
 * is stopped until a screen said so. The first one can be in the same wallet or in another one with the same key.
 */
class UntoldPaymentTest {
    @Before
    fun start() = UserScreen.restarts()

    @Test
    fun `a payment whose reply was lost is reported until a screen shows it, then the next one goes`() = everyCase { f, again ->
        val first = f.wallet(1)
        first.send { throw IOException("reply lost") }
        // The screen only names the hash of a payment that nobody confirmed.
        UserScreen.showsReceipt(first.id)
        f.assertReportedThenSent(first, again)
    }

    @Test
    fun `a payment whose screen was closed after the broadcast is reported until a screen shows it`() = everyCase { f, again ->
        val first = f.wallet(1)
        val taken = CompletableDeferred<Unit>()
        val screen = launch { first.send { taken.complete(Unit); awaitCancellation() } }
        taken.await()
        screen.cancelAndJoin()
        f.assertReportedThenSent(first, again)
    }

    @Test
    fun `a payment that a node took but no screen called sent is reported`() = everyCase { f, again ->
        val first = f.wallet(1)
        assertEquals(first.id, first.send())
        UserScreen.restarts()
        f.assertReportedThenSent(first, again)
    }

    @Test
    fun `a record that an earlier version settled counts as not told`() = everyCase { f, again ->
        val first = f.wallet(1)
        f.journal.settle(f.journal.retain(first.binding.scope, first.payment), PendingWalletSend.State.Confirmed)
        f.assertReportedThenSent(first, again)
    }

    @Test
    fun `a success that the user saw never stops the next payment`() = everyCase { f, again ->
        val first = f.wallet(1)
        UserScreen.showsReceipt(first.send())
        f.confirmed += first.id
        UserScreen.restarts()

        assertEquals(again.id, again.send())
        assertEquals(listOf(first.id, again.id), f.sent)
    }

    @Test
    fun `a payment that failed or can never land is not said to have gone through`() = everyCase { f, again ->
        val first = f.wallet(1)
        first.send { throw IOException("reply lost") }
        f.outcome = { payment -> PendingWalletSend.State.Failed.takeIf { payment.transactionId == first.id } }
        assertEquals(again.id, again.send())

        for (reason in listOf(Reason.REPLACED, Reason.EXPIRED)) {
            val g = Fixture(f.kind)
            g.wallet(1).send { throw IOException("reply lost") }
            g.outcome = { throw NativeSendNeverLandedException(reason, corroborated = true) }
            val stop = g.wallet(again.binding.metaId, quoteId = UUID.randomUUID().toString()).attempt()
            assertTrue("$reason", stop is NativeSendException)
            assertNull(resources.sendGateMessage(requireNotNull(stop)))
        }
    }

    @Test
    fun `two untold payments are reported one after the other, and none while one can still land`() = runTest {
        for (kind in PendingWalletSend.Kind.entries) {
            val f = Fixture(kind)
            val own = f.wallet(1)
            val elsewhere = f.wallet(2)
            for (payment in listOf(own, elsewhere)) f.journal.retain(payment.binding.scope, payment.payment)
            val again = f.wallet(1, quoteId = UUID.randomUUID().toString())

            f.confirmed += own.id
            val held = again.attempt()
            assertEquals(NativeSendException.Code.PAYMENT_PENDING, (held as NativeSendException).code)
            assertEquals(elsewhere.id, held.transactionId)

            f.confirmed += elsewhere.id
            val reported = List(2) { (again.attempt() as PriorSendWentThrough).also { UserScreen.shows(resources.sendGateMessage(it)) }.transactionHash }
            assertEquals(listOf(own.id, elsewhere.id), reported)
            assertEquals(again.id, again.send())
            assertEquals(listOf(again.id), f.sent)
        }
    }

    @Test
    fun `a mark that cannot be stored costs one more report`() = runTest {
        val f = Fixture(PendingWalletSend.Kind.Bitcoin)
        val first = f.wallet(1)
        first.send { throw IOException("reply lost") }
        f.confirmed += first.id
        val again = f.wallet(1, quoteId = UUID.randomUUID().toString())
        assertTrue(again.attempt() is PriorSendWentThrough)

        f.marksFail = true
        UserScreen.shows(resources.sendGateMessage(PriorSendWentThrough(first.id)))
        val report = again.attempt()
        assertTrue(report is PriorSendWentThrough)

        f.marksFail = false
        UserScreen.shows(resources.sendGateMessage(requireNotNull(report)))
        assertEquals(again.id, again.send())
    }

    @Test
    fun `a payment too old to verify is reported until a screen shows it, then the next one goes`() = runTest {
        for (wallet in listOf(1L, 2L)) {
            val f = Fixture(PendingWalletSend.Kind.Solana)
            val first = f.wallet(1, signedAt = NOW - NativeSendExecutor.VERIFIABLE_FOR_MILLIS - 1)
            f.journal.retain(first.binding.scope, first.payment)
            f.outcome = { if (it.transactionId == first.id) throw NativeSendNeverLandedException(Reason.EXPIRED, corroborated = true) else null }
            val again = f.wallet(wallet, quoteId = UUID.randomUUID().toString())

            repeat(2) {
                val stop = again.attempt() as NativeSendException
                assertEquals(NativeSendException.Code.PRIOR_PAYMENT_UNVERIFIED, stop.code)
                UserScreen.restarts()
                assertEquals(first.payment, f.journal.read(first.binding.scope))
            }
            val text = NativeSendError.display(requireNotNull(again.attempt()), resources).message
            assertTrue(requireNotNull(text).endsWith(first.id))
            assertEquals(emptyList<String>(), f.sent)
            UserScreen.shows(text)
            assertEquals(again.id, again.send())
        }
    }

    /** Every kind of payment, entered again in the same wallet and in another one with the same key. */
    private fun everyCase(check: suspend TestScope.(Fixture, Fixture.Wallet) -> Unit) = runTest {
        for (kind in PendingWalletSend.Kind.entries) for (wallet in listOf(1L, 2L)) {
            UserScreen.restarts()
            val f = Fixture(kind)
            check(f, f.wallet(wallet, quoteId = UUID.randomUUID().toString()))
        }
    }

    private class Fixture(val kind: PendingWalletSend.Kind) {
        var marksFail = false
        private val store = InMemoryKeyringPreferences()
        private val preferences = object : Preferences by store {
            override fun replaceStringsDurably(valuesToPut: Map<String, String>, keysToRemove: Set<String>): Boolean {
                if (marksFail && valuesToPut.keys.any { ".told." in it }) return false
                return store.replaceStringsDurably(valuesToPut, keysToRemove)
            }
        }
        val journal = WalletSendJournal(preferences)
        val sent = mutableListOf<String>()
        private var wallets = 1
        val confirmed = mutableSetOf<String>()
        var outcome: suspend (PendingWalletSend) -> PendingWalletSend.State? = { payment ->
            PendingWalletSend.State.Confirmed.takeIf { payment.transactionId in confirmed }
        }
        private val executor = NativeSendExecutor(journal, nowMillis = { NOW })

        fun wallet(id: Long, quoteId: String = "11111111-1111-4111-8111-11111111111$id", signedAt: Long = NOW - 60_000) =
            Wallet(NativeSendBinding(id, CHAIN, "asset", null, 8, "sender", "recipient", "50000", false), quoteId, signedAt)

        /** [first] went through. [again] is refused, also after the app started again, until a screen showed why. */
        suspend fun assertReportedThenSent(first: Wallet, again: Wallet) {
            val before = sent.toList()
            confirmed += first.id
            repeat(2) {
                val stop = again.attempt()
                assertTrue("$kind: $stop", stop is PriorSendWentThrough)
                assertEquals(first.id, (stop as PriorSendWentThrough).transactionHash)
                UserScreen.restarts()
            }
            val report = resources.sendGateMessage(requireNotNull(again.attempt()))
            assertEquals("$kind: nothing new was sent", before, sent)
            UserScreen.shows(report)
            assertEquals(again.id, again.send())
            assertEquals(before + again.id, sent)
        }

        inner class Wallet(val binding: NativeSendBinding, quoteId: String, signedAt: Long) {
            private val solana = kind == PendingWalletSend.Kind.Solana
            private val number = ++wallets
            val payment = PendingWalletSend(WalletSendJournal.scopeHash(binding.scope), quoteId, binding.fingerprint, kind,
                if (solana) "1".repeat(63) + number else number.toString().repeat(64), if (solana) "AQID" else "00aa", "282", "0",
                if (solana) 100 else null, signedAt,
                reviewed = ReviewedWalletSend(binding.chainId, "Network", "asset", null, "COIN", 8, binding.sender, "recipient", "50000"),
                solanaNetwork = if (solana) SolanaSendNetworkIdentity(GENESIS, GENESIS) else null)
            val id = payment.transactionId

            suspend fun send(submit: suspend () -> Unit = {}): String = executor.execute(binding, payment.quoteId, kind, {}, { payment },
                { sent += it.transactionId; submit() }, { outcome(it) })

            suspend fun attempt(): Throwable? = runCatching { send() }.exceptionOrNull()
        }
    }

    private companion object {
        const val NOW = 1_790_000_000_000L
        const val CHAIN = "chain"
        const val GENESIS = UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH
        val resources = submissionMessages()
    }
}
