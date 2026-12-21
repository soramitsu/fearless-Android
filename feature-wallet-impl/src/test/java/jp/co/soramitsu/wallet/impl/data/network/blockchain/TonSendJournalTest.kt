package jp.co.soramitsu.wallet.impl.data.network.blockchain

import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.ConcurrentHashMap
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.submission.SendGateDecision
import jp.co.soramitsu.testshared.submission.UserScreen
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TonSendJournalTest {
    private val values = ConcurrentHashMap<String, String>()
    private var failWrites = false
    private val preferences = mockk<Preferences> {
        every { getString(any()) } answers { values[firstArg()] }
        every { replaceStringsDurably(any(), any()) } answers {
            if (failWrites) return@answers false
            secondArg<Set<String>>().forEach(values::remove)
            values.putAll(firstArg<Map<String, String>>())
            true
        }
    }
    private val journal = TonSendJournal(preferences)
    private val intent = TonSendJournal.intentOf("wallet", CHAIN, "ton", "recipient", "1000", "")
    private val record = TonPendingSend(intent, boc = "te6cckEBAQEAAgAAAEysuc0=", hash = "c".repeat(64), seqno = 4, validUntil = 1_000, accepted = false)

    @Test fun anIntentOverAListIsTheSameAsOverItsFieldsAndKeepsTheirBoundaries() {
        assertEquals(TonSendJournal.intentOf("dapp", "-239", "a", "1"), TonSendJournal.intentOf(listOf("dapp", "-239", "a", "1")))
        assertNotEquals(TonSendJournal.intentOf("dapp", "ab", "c"), TonSendJournal.intentOf("dapp", "a", "bc"))
        assertTrue(Regex("[0-9a-f]{64}").matches(TonSendJournal.intentOf(emptyList())))
    }

    @Test fun aSavedMessageSurvivesARestartAndIsKeptPerWalletAndNetwork() {
        journal.save(CHAIN, SENDER, null, record)

        assertEquals(record, TonSendJournal(preferences).read(CHAIN, SENDER))
        assertEquals(record, journal.read(CHAIN, SENDER.uppercase()))
        assertNull(journal.read("-3", SENDER))
        assertNull(journal.read(CHAIN, "0:" + "2".repeat(64)))
        assertTrue(values.keys.single().startsWith("wallet.ton.pending.v1."))
        assertTrue(values.keys.none { SENDER in it })
    }

    @Test fun aNodeAcceptanceIsRecordedOnceItWasShownAndTheHashOfTheRecordedMessageIsKnown() = runBlocking {
        journal.save(CHAIN, SENDER, null, record)

        assertEquals(record.hash, journal.recordedHash(record.boc))
        assertNull(journal.recordedHash("te6other"))
        journal.accepted(record.boc)
        assertEquals(record, journal.read(CHAIN, SENDER))
        UserScreen.showsReceipt(record.hash)

        assertEquals(record.copy(accepted = true), journal.read(CHAIN, SENDER))
    }

    @Test fun admissionReadsTheSeqnoOnlyForARecordAndDropsWhatItResolves() = runBlocking {
        var reads = 0
        assertEquals(SendGateDecision.SEND to null, journal.admit(CHAIN, SENDER, intent, { 900L }) { reads++; 4 })
        assertEquals(0, reads)

        journal.save(CHAIN, SENDER, null, record)
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME) to record, journal.admit(CHAIN, SENDER, intent, { 900L }) { 4 })
        assertEquals(SendGateDecision.REFUSE to record, journal.admit(CHAIN, SENDER, "d".repeat(64), { 900L }) { error("offline") })
        assertEquals(record, journal.read(CHAIN, SENDER))

        val reported = journal.admit(CHAIN, SENDER, "d".repeat(64), { 900L }) { 5 }
        assertEquals(SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = record.hash) to record, reported)
        assertEquals(record, journal.read(CHAIN, SENDER))
        UserScreen.showsOutcome(record.hash)
        assertNull(journal.read(CHAIN, SENDER))
        assertNull(journal.recordedHash(record.boc))
    }

    @Test fun aFailedWriteSendsNothingAndBlocksTheWalletUntilRestart() {
        failWrites = true
        assertThrows(IllegalStateException::class.java) { journal.save(CHAIN, SENDER, null, record) }
        failWrites = false
        assertThrows(IllegalStateException::class.java) { journal.read(CHAIN, SENDER) }
        assertNull(TonSendJournal(preferences).read(CHAIN, SENDER))
    }

    @Test fun aChangedRecordIsNeverOverwrittenAndABadOneIsNeverRead() {
        journal.save(CHAIN, SENDER, null, record)
        assertThrows(IllegalStateException::class.java) { journal.save(CHAIN, SENDER, null, record.copy(seqno = 5)) }
        assertThrows(IllegalArgumentException::class.java) { journal.save(CHAIN, SENDER, record, record.copy(hash = "C".repeat(64))) }
        values.replaceAll { _, _ -> "1\nnot a record" }
        assertThrows(IllegalStateException::class.java) { journal.read(CHAIN, SENDER) }
    }

    private companion object {
        const val CHAIN = "-239"
        val SENDER = "0:" + "1".repeat(64)
    }
}
