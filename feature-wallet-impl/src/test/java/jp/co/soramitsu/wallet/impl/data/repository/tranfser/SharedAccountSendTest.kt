package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import java.io.IOException
import java.util.UUID
import jp.co.soramitsu.common.data.network.send.PendingWalletSend
import jp.co.soramitsu.common.data.network.send.ReviewedWalletSend
import jp.co.soramitsu.common.data.network.send.SolanaSendNetworkIdentity
import jp.co.soramitsu.common.data.network.send.WalletSendJournal
import jp.co.soramitsu.common.data.network.send.WalletSendJournalException
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.testshared.InMemoryKeyringPreferences
import jp.co.soramitsu.testshared.submission.UserScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same key in two wallets is one account: the network counts what both of them send. */
class SharedAccountSendTest {
    @Test
    fun `a payment one wallet left pending holds the account's next one in another wallet`() = runTest {
        for (kind in PendingWalletSend.Kind.entries) {
            val f = Fixture(kind)
            val first = f.wallet(1)
            // The reply is lost: the payment may have landed.
            assertEquals(first.payment.transactionId, first.send { throw IOException() })
            val blocked = runCatching { f.wallet(2).send() }.exceptionOrNull()
            assertEquals("$kind", NativeSendException.Code.PAYMENT_PENDING, (blocked as? NativeSendException)?.code)
            assertEquals(first.payment.transactionId, (blocked as NativeSendException).transactionId)
            assertEquals("$kind", listOf(first.payment.transactionId), f.sent)
            // The record stays where it was and nothing is written for the second wallet.
            assertEquals(first.payment, f.journal.read(first.binding.scope))
            assertNull(f.journal.read(f.wallet(2).binding.scope))
        }
    }

    @Test
    fun `the payment of a deleted wallet still holds the same account imported again`() = runTest {
        val f = Fixture(PendingWalletSend.Kind.Solana)
        f.wallet(1).send { throw IOException() }
        val restarted = NativeSendExecutor(WalletSendJournal(f.preferences), nowMillis = { NOW })
        val imported = f.wallet(8)
        val blocked = runCatching {
            restarted.execute(imported.binding, imported.payment.quoteId, imported.payment.kind, {}, { error("Nothing new is signed") },
                { error("Nothing new is sent") }, { null })
        }.exceptionOrNull()
        assertEquals(NativeSendException.Code.PAYMENT_PENDING, (blocked as? NativeSendException)?.code)
    }

    @Test
    fun `two wallets of one account cannot send at the same moment`() = runTest {
        for (kind in PendingWalletSend.Kind.entries) {
            val f = Fixture(kind)
            val submitting = CompletableDeferred<Unit>()
            val first = async { runCatching { f.wallet(1).send { submitting.await() } } }
            runCurrent()
            val second = async { runCatching { f.wallet(2).send() } }
            runCurrent()
            assertEquals("$kind: the second wallet waits", listOf(f.wallet(1).payment.transactionId), f.sent)
            submitting.complete(Unit)
            assertTrue(first.await().isSuccess)
            assertEquals(NativeSendException.Code.PAYMENT_PENDING, (second.await().exceptionOrNull() as? NativeSendException)?.code)
            assertEquals("$kind", listOf(f.wallet(1).payment.transactionId), f.sent)
        }
    }

    @Test
    fun `the other wallet's payment is settled in its own record and then frees the account`() = runTest {
        for (decided in listOf(PendingWalletSend.State.Confirmed, PendingWalletSend.State.Failed)) {
            val f = Fixture(PendingWalletSend.Kind.Bitcoin)
            val first = f.wallet(1); val second = f.wallet(2)
            first.send { throw IOException() }
            f.status = { if (it == first.payment) decided else null }
            if (decided == PendingWalletSend.State.Confirmed) {
                // It went through, and nobody was told: the second wallet's payment may be the same one again.
                val stop = runCatching { second.send() }.exceptionOrNull() as PriorSendWentThrough
                assertEquals(first.payment.transactionId, stop.transactionHash)
                UserScreen.showsOutcome(stop.transactionHash)
            }
            assertEquals(second.payment.transactionId, second.send())
            assertEquals(first.payment.copy(state = decided), f.journal.read(first.binding.scope))
            assertEquals(second.payment, f.journal.read(second.binding.scope))
            assertEquals(listOf(first, second).map { it.payment.transactionId }, f.sent)
        }
    }

    @Test
    fun `an expiry of the other wallet's payment follows the same rule and ends the call`() = runTest {
        val f = Fixture(PendingWalletSend.Kind.Solana)
        val first = f.wallet(1); val second = f.wallet(2)
        first.send { throw IOException() }
        suspend fun next(corroborated: Boolean): NativeSendException.Code? {
            f.status = { throw NativeSendNeverLandedException(NativeSendNeverLandedException.Reason.EXPIRED, corroborated) }
            return (runCatching { second.send() }.exceptionOrNull() as? NativeSendException)?.code
        }
        assertEquals(NativeSendException.Code.PAYMENT_PENDING, next(corroborated = false))
        assertEquals(first.payment, f.journal.read(first.binding.scope))
        assertEquals(NativeSendException.Code.PRIOR_PAYMENT_EXPIRED, next(corroborated = true))
        assertNull(f.journal.read(first.binding.scope))
        // The user knows now: the next confirmation is sent.
        f.status = { null }
        assertEquals(second.payment.transactionId, second.send())
    }

    @Test
    fun `another account or network and a settled payment hold nothing`() = runTest {
        val f = Fixture(PendingWalletSend.Kind.Solana)
        f.wallet(1).send { throw IOException() }
        for (other in listOf(f.wallet(2, sender = "another sender"), f.wallet(3, chainId = "another chain"))) {
            assertEquals(other.payment.transactionId, other.send())
        }
        val settled = Fixture(PendingWalletSend.Kind.Solana).apply { status = { PendingWalletSend.State.Confirmed } }
        UserScreen.showsReceipt(settled.wallet(1).send())
        assertEquals(settled.wallet(2).payment.transactionId, settled.wallet(2).send())
    }

    @Test
    fun `a record that names the account but cannot be read refuses and one that names none holds its own wallet only`() = runTest {
        val f = Fixture(PendingWalletSend.Kind.Bitcoin)
        val first = f.wallet(1)
        first.send { throw IOException() }
        val key = KEY + WalletSendJournal.scopeHash(first.binding.scope)
        val record = requireNotNull(f.preferences.getString(key))
        f.preferences.putString(key, record.replace("\nPending\n", "\nLost\n"))
        val refused = runCatching { f.wallet(2).send() }.exceptionOrNull()
        assertEquals(WalletSendJournalException.Code.CORRUPT_RECORD, (refused as? WalletSendJournalException)?.code)
        // Written by no released version: a payment without what the user reviewed.
        f.preferences.putString(key, record.split('\n').take(12).toMutableList().also { it[0] = "1" }.joinToString("\n"))
        assertEquals(NativeSendException.Code.PAYMENT_PENDING,
            (runCatching { f.wallet(1, quoteId = UUID.randomUUID().toString()).send() }.exceptionOrNull() as? NativeSendException)?.code)
        assertEquals(f.wallet(2).payment.transactionId, f.wallet(2).send())
    }

    private class Fixture(private val kind: PendingWalletSend.Kind) {
        val preferences = InMemoryKeyringPreferences()
        val journal = WalletSendJournal(preferences)
        val sent = mutableListOf<String>()
        var status: suspend (PendingWalletSend) -> PendingWalletSend.State? = { null }
        private val executor = NativeSendExecutor(journal, nowMillis = { NOW })

        fun wallet(id: Long, sender: String = SENDER, chainId: String = CHAIN, quoteId: String = quote(id)) =
            Wallet(NativeSendBinding(id, chainId, "asset", null, 8, sender, "recipient", "50000", false), quoteId)

        inner class Wallet(val binding: NativeSendBinding, quoteId: String) {
            private val solana = kind == PendingWalletSend.Kind.Solana
            private val digit = binding.metaId.toString()
            val payment = PendingWalletSend(WalletSendJournal.scopeHash(binding.scope), quoteId, binding.fingerprint, kind,
                if (solana) "1".repeat(63) + (binding.metaId + 1) else digit.repeat(64), if (solana) "AQID" else "00aa", "282", "0",
                if (solana) 100 else null, NOW - 60_000,
                reviewed = ReviewedWalletSend(binding.chainId, "Network", "asset", null, "COIN", 8, binding.sender, "recipient", "50000"),
                solanaNetwork = if (solana) SolanaSendNetworkIdentity(GENESIS, GENESIS) else null)

            suspend fun send(submit: suspend () -> Unit = {}) = executor.execute(binding, payment.quoteId, kind, {}, { payment },
                { sent += it.transactionId; submit() }, { status(it) })
        }
    }

    private companion object {
        const val KEY = "wallet.send.pending.v1."
        const val NOW = 1_790_000_000_000L
        const val SENDER = "sender"
        const val CHAIN = "chain"
        const val GENESIS = UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH
        fun quote(id: Long) = "11111111-1111-4111-8111-11111111111$id"
    }
}
