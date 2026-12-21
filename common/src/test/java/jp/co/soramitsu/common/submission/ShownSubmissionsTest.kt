package jp.co.soramitsu.common.submission

import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ShownSubmissionsTest {
    private val dropped = mutableListOf<String>()

    @Before
    fun unlock() = WalletSessionLock.unlock()

    @After
    fun forget() {
        ShownSubmissions.forgetWaiting()
        WalletSessionLock.unlock()
    }

    @Test
    fun `a record is dropped once, by the whole message about its transaction`() = runBlocking<Unit> {
        ShownSubmissions.whenOutcomeShown("0xAb01") { dropped += "first" }
        ShownSubmissions.whenOutcomeShown("ab02") { dropped += "second" }
        val message = ShownSubmissions.message("ab01", "Your earlier payment went through\n\nab01")

        shows("Your earlier payment went through")
        shows("The status of ab01 is unknown")
        assertTrue(dropped.isEmpty())
        shows("Nothing was sent. $message")
        shows(message)
        assertEquals(listOf("first"), dropped)
    }

    @Test
    fun `a sheet about an unknown outcome that is still open does not tell what was learned later`() = runBlocking<Unit> {
        val stillOpen = "Transaction 0xab06 could not be confirmed. It may have been sent."
        ShownSubmissions.whenOutcomeShown("0xab06") { dropped += "went through" }
        val unseen = ShownSubmissions.message("0xab06", "Your earlier payment went through\n\n0xab06")

        shows(stillOpen)
        assertTrue(dropped.isEmpty())
        shows(unseen)
        assertEquals(listOf("went through"), dropped)
    }

    @Test
    fun `a receipt counts for what was returned as sent, not for what was learned later`() = runBlocking<Unit> {
        ShownSubmissions.whenSentShown("ab07") { dropped += "sent" }
        ShownSubmissions.whenOutcomeShown("ab07") { dropped += "outcome" }

        receipt("0xAB07")
        receipt("0xAB07")
        assertEquals(listOf("sent"), dropped)

        ShownSubmissions.outcomeShown("ab07")
        ShownSubmissions.settleShown()
        assertEquals(listOf("sent", "outcome"), dropped)
    }

    @Test
    fun `every record that waits for the transaction is dropped, also after one of them fails`() = runBlocking<Unit> {
        ShownSubmissions.whenSentShown("0xab03") { error("storage unavailable") }
        ShownSubmissions.whenSentShown("ab03") { dropped += "gate" }

        receipt("0xab03")

        assertEquals(listOf("gate"), dropped)
    }

    @Test
    fun `nothing counts while the wallet is locked, or after a restart`() = runBlocking<Unit> {
        ShownSubmissions.whenOutcomeShown("ab04") { dropped += "outcome" }
        ShownSubmissions.whenSentShown("ab04") { dropped += "sent" }
        val message = ShownSubmissions.message("ab04", "went through: ab04")

        WalletSessionLock.lock()
        shows(message)
        receipt("ab04")
        ShownSubmissions.outcomeShown("ab04")
        ShownSubmissions.settleShown()
        assertTrue(dropped.isEmpty())

        WalletSessionLock.unlock()
        ShownSubmissions.forgetWaiting()
        shows(message)
        receipt("ab04")
        assertTrue(dropped.isEmpty())
    }

    @Test
    fun `a gate waits for the drop of what was shown`() = runBlocking<Unit> {
        val written = CompletableDeferred<Unit>()
        ShownSubmissions.whenSentShown("ab05") { written.await(); dropped += "written" }
        ShownSubmissions.receiptShown("ab05")

        val gate = async { ShownSubmissions.settleShown(); dropped.toList() }
        yield()
        assertFalse(gate.isCompleted)
        written.complete(Unit)

        assertEquals(listOf("written"), gate.await())
    }

    @Test
    fun `a transaction without a hash is refused`() {
        assertThrows(IllegalArgumentException::class.java) { ShownSubmissions.whenSentShown("0x") { } }
    }

    private suspend fun shows(text: String) {
        ShownSubmissions.textShown(text)
        ShownSubmissions.settleShown()
    }

    private suspend fun receipt(hash: String) {
        ShownSubmissions.receiptShown(hash)
        ShownSubmissions.settleShown()
    }
}
