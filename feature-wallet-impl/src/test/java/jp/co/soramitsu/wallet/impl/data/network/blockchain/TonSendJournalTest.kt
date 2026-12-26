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
    private var phone = 700L
    private val journal = restarted()
    private val intent = TonSendJournal.intentOf("wallet", CHAIN, "ton", "recipient", "1000", "")
    private val record = TonPendingSend(intent, boc = "te6cckEBAQEAAgAAAEysuc0=", hash = "c".repeat(64), seqno = 4, validUntil = 1_000, recordedAt = 700)

    private fun restarted() = TonSendJournal(preferences) { phone }

    @Test fun anIntentOverAListIsTheSameAsOverItsFieldsAndKeepsTheirBoundaries() {
        assertEquals(TonSendJournal.intentOf("dapp", "-239", "a", "1"), TonSendJournal.intentOf(listOf("dapp", "-239", "a", "1")))
        assertNotEquals(TonSendJournal.intentOf("dapp", "ab", "c"), TonSendJournal.intentOf("dapp", "a", "bc"))
        assertTrue(Regex("[0-9a-f]{64}").matches(TonSendJournal.intentOf(emptyList())))
    }

    @Test fun aSavedMessageSurvivesARestartAndIsKeptPerWalletAndNetwork() {
        journal.save(CHAIN, SENDER, null, record)

        assertEquals(record, restarted().read(CHAIN, SENDER))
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

        assertEquals(record.copy(seen = true), journal.read(CHAIN, SENDER))
        assertEquals(record.copy(seen = true), restarted().read(CHAIN, SENDER))
    }

    @Test fun aKeptMessageCarriesThePhonesTimeAndItsIntent() {
        phone = 750
        journal.keep(CHAIN, SENDER, intent, record.copy(intent = "", recordedAt = null))
        assertEquals(record.copy(recordedAt = 750), restarted().read(CHAIN, SENDER))
    }

    @Test fun aRecordOfAReleasedVersionIsReadAndItsAcceptanceIsNotTakenForWhatTheUserSaw() = runBlocking {
        for (accepted in listOf("true", "false")) {
            values.clear()
            journal.save(CHAIN, SENDER, null, record)
            values.replaceAll { _, _ -> listOf("1", intent, record.hash, "4", "1000", accepted, record.boc).joinToString("\n") }
            assertEquals(record.copy(recordedAt = null), restarted().read(CHAIN, SENDER))

            // One stop after the update, and then the next send goes out.
            val reported = restarted().admit(CHAIN, SENDER, "d".repeat(64), { 5_000L }) { 4 }
            assertEquals(SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = record.hash), reported.decision)
            assertEquals(record.copy(recordedAt = null), restarted().read(CHAIN, SENDER))
            UserScreen.showsOutcome(record.hash)
            assertEquals(SendGateDecision.SEND, restarted().admit(CHAIN, SENDER, "d".repeat(64), { 5_000L }) { 4 }.decision)
        }
    }

    @Test fun aMessageSentAgainAfterARestartIsFoundByItsBytesAndMarkedAsSeen() = runBlocking {
        journal.save(CHAIN, SENDER, null, record)
        UserScreen.restarts()
        val restarted = restarted()
        assertEquals(SendGateDecision.Action.RESEND_SAME, restarted.admit(CHAIN, SENDER, intent, { 900L }) { 4 }.decision.action)
        assertEquals(record.hash, restarted.recordedHash(record.boc))
        restarted.accepted(record.boc)
        UserScreen.showsReceipt(record.hash)
        assertEquals(record.copy(seen = true), restarted.read(CHAIN, SENDER))
    }

    @Test fun anUnknownOutcomeIsKeptUntilAScreenShowedIt() = runBlocking {
        journal.save(CHAIN, SENDER, null, record)
        val unknown = SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = record.hash)
        phone = 1_061
        repeat(2) {
            // A website's request without a screen, or a process that ended first, forgets nothing.
            assertEquals(TonAdmission(unknown, record, 4), restarted().admit(CHAIN, SENDER, intent, { 900L }) { 4 })
            UserScreen.restarts()
        }
        assertEquals(unknown, journal.admit(CHAIN, SENDER, intent, { 900L }) { 4 }.decision)
        // "It was sent" is said meanwhile: what the outcome message clears is this message, marked or not.
        journal.accepted(record.boc)
        UserScreen.showsReceipt(record.hash)
        assertEquals(record.copy(seen = true), journal.read(CHAIN, SENDER))
        UserScreen.showsOutcome(record.hash)
        assertNull(journal.read(CHAIN, SENDER))
    }

    @Test fun admissionReadsTheSeqnoOnlyForARecordAndDropsWhatItResolves() = runBlocking {
        var reads = 0
        assertEquals(TonAdmission(SendGateDecision.SEND, null, null), journal.admit(CHAIN, SENDER, intent, { 900L }) { reads++; 4 })
        assertEquals(0, reads)

        journal.save(CHAIN, SENDER, null, record)
        assertEquals(TonAdmission(SendGateDecision(SendGateDecision.Action.RESEND_SAME), record, 4), journal.admit(CHAIN, SENDER, intent, { 900L }) { 4 })
        assertEquals(TonAdmission(SendGateDecision.REFUSE, record, null), journal.admit(CHAIN, SENDER, "d".repeat(64), { 900L }) { error("offline") })
        assertEquals(record, journal.read(CHAIN, SENDER))

        val reported = journal.admit(CHAIN, SENDER, "d".repeat(64), { 900L }) { 5 }
        assertEquals(TonAdmission(SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = record.hash), record, 5), reported)
        assertEquals(record, journal.read(CHAIN, SENDER))
        UserScreen.showsOutcome(record.hash)
        assertNull(journal.read(CHAIN, SENDER))
        assertNull(journal.recordedHash(record.boc))
    }

    @Test fun aMessageOfAnAccountThatWasDeletedIsReportedUntilAScreenShowsItAndTheReadingComesWithTheRelease() = runBlocking {
        val unknown = SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = record.hash)
        journal.save(CHAIN, SENDER, null, record)
        repeat(2) {
            assertEquals(TonAdmission(unknown, record, 0), restarted().admit(CHAIN, SENDER, intent, { 1_061L }) { 0 })
            UserScreen.restarts()
            assertEquals(record, journal.read(CHAIN, SENDER))
        }
        journal.admit(CHAIN, SENDER, intent, { 1_061L }) { 0 }
        UserScreen.showsOutcome(record.hash)
        assertNull(journal.read(CHAIN, SENDER))

        val seen = record.copy(seen = true)
        journal.save(CHAIN, SENDER, null, seen)
        val released = SendGateDecision(SendGateDecision.Action.SEND, clear = true)
        assertEquals(TonAdmission(released, seen, 0), journal.admit(CHAIN, SENDER, intent, { 1_061L }) { 0 })
        assertNull(journal.read(CHAIN, SENDER))
    }

    @Test fun aFailedWriteSendsNothingAndBlocksTheWalletUntilRestart() {
        failWrites = true
        assertThrows(IllegalStateException::class.java) { journal.save(CHAIN, SENDER, null, record) }
        failWrites = false
        assertThrows(IllegalStateException::class.java) { journal.read(CHAIN, SENDER) }
        assertNull(restarted().read(CHAIN, SENDER))
    }

    @Test fun aChangedRecordIsNeverOverwrittenAndABadOneIsNeverRead() {
        journal.save(CHAIN, SENDER, null, record)
        assertThrows(IllegalStateException::class.java) { journal.save(CHAIN, SENDER, null, record.copy(seqno = 5)) }
        assertThrows(IllegalArgumentException::class.java) { journal.save(CHAIN, SENDER, record, record.copy(hash = "C".repeat(64))) }
        val released = listOf("1", intent, record.hash, "4", "1000", "true", record.boc)
        val bad = listOf(
            listOf("1", "not a record"), listOf("2") + released.drop(1), released + "700", listOf("3") + released.drop(1) + "700",
            listOf("2") + released.drop(1) + "0", listOf("2") + released.drop(1) + "soon"
        )
        for (fields in bad) {
            values.replaceAll { _, _ -> fields.joinToString("\n") }
            assertTrue(fields.toString(), runCatching { journal.read(CHAIN, SENDER) }.isFailure)
        }
    }

    private companion object {
        const val CHAIN = "-239"
        val SENDER = "0:" + "1".repeat(64)
    }
}
