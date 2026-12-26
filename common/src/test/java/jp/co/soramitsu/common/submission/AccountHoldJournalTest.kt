package jp.co.soramitsu.common.submission

import io.mockk.every
import io.mockk.spyk
import java.math.BigInteger
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.testshared.InMemoryKeyringPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AccountHoldJournalTest {
    private val preferences = InMemoryKeyringPreferences()
    private val journal = AccountHoldJournal(preferences)

    @Test
    fun `a hold is read back after a restart, by any wallet that has the account`() {
        val hold = journal.retain(SCOPE, HASH, NONCE, WINDOW)

        val restarted = AccountHoldJournal(preferences)
        assertEquals(hold, restarted.read(AccountHoldJournal.Scope("0x" + CHAIN.uppercase(), ByteArray(32) { 1 })))
        assertEquals(SubstratePendingSend(HASH, NONCE, BigInteger.valueOf(163), acknowledged = false), hold.pending)
    }

    @Test
    fun `the key is the network and the account only`() {
        assertEquals("account.extrinsic.hold.v1.c8121e32cf511071aa0876ca3586eb89b1cafc4717f04efaa25757471f488dfd", SCOPE.key)
        assertNotEquals(SCOPE.key, SCOPE.copy(chainId = "7e".repeat(32)).key)
        assertNotEquals(SCOPE.key, SCOPE.copy(accountId = "02".repeat(32)).key)
        assertThrows(IllegalArgumentException::class.java) { AccountHoldJournal.Scope("ton", ByteArray(32)) }
        assertThrows(IllegalArgumentException::class.java) { AccountHoldJournal.Scope(CHAIN, ByteArray(19)) }
        assertThrows(IllegalArgumentException::class.java) { AccountHoldJournal.Scope(CHAIN, ByteArray(33)) }
    }

    @Test
    fun `a second extrinsic is never recorded over an unresolved one`() {
        val hold = journal.retain(SCOPE, HASH, NONCE, WINDOW)

        assertThrows(IllegalStateException::class.java) { journal.retain(SCOPE, OTHER_HASH, NONCE, WINDOW) }

        assertEquals(hold, journal.read(SCOPE))
    }

    @Test
    fun `only the recorded extrinsic releases the account`() {
        val hold = journal.retain(SCOPE, HASH, NONCE, WINDOW)

        journal.release(SCOPE, OTHER_HASH)
        assertThrows(IllegalStateException::class.java) { journal.release(hold.copy(nonce = BigInteger.ONE)) }
        assertEquals(hold, journal.read(SCOPE))

        journal.release(SCOPE, HASH)
        assertNull(journal.read(SCOPE))
        journal.release(SCOPE, HASH)
    }

    @Test
    fun `a record that cannot be read is never taken for no record`() {
        val valid = preferences.apply { journal.retain(SCOPE, HASH, NONCE, WINDOW) }.getString(SCOPE.key)!!
        val otherAccount = valid.replace("01".repeat(32), "02".repeat(32))
        for (record in listOf("", "2" + valid.drop(1), valid.substringBeforeLast('\n'), otherAccount, valid + "x".repeat(1_024))) {
            preferences.putString(SCOPE.key, record)
            assertThrows(record.take(8), Exception::class.java) { journal.read(SCOPE) }
        }
    }

    @Test
    fun `a write that may not have reached the disk blocks the account for the session`() {
        val failing = spyk<Preferences>(InMemoryKeyringPreferences()) {
            every { replaceStringsDurably(any(), any()) } returns false
        }

        assertThrows(IllegalStateException::class.java) { AccountHoldJournal(failing).retain(SCOPE, HASH, NONCE, WINDOW) }

        assertThrows(IllegalStateException::class.java) { AccountHoldJournal(failing).read(SCOPE) }
        assertNull(AccountHoldJournal(failing).read(SCOPE.copy(accountId = "02".repeat(32))))
    }

    private companion object {
        val CHAIN = "6b".repeat(32)
        val SCOPE = AccountHoldJournal.Scope(CHAIN, "01".repeat(32))
        val HASH = "0x" + "ab".repeat(32)
        val OTHER_HASH = "0x" + "cd".repeat(32)
        val NONCE: BigInteger = BigInteger.valueOf(5)
        val WINDOW = ExtrinsicValidity(BigInteger.valueOf(100), 64)
    }
}
