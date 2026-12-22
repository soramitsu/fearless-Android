package jp.co.soramitsu.wallet.impl.data.network.blockchain

import org.junit.Assert.assertEquals
import org.junit.Test
import jp.co.soramitsu.common.submission.SendGateDecision

class TonSendGateTest {
    private val intent = "a".repeat(64)
    private val other = "b".repeat(64)
    private val hash = "c".repeat(64)
    private val record = TonPendingSend(intent, boc = "te6c", hash = hash, seqno = 4, validUntil = 1_000, recordedAt = 700)
    private val resend = SendGateDecision(SendGateDecision.Action.RESEND_SAME)
    private val clearAndSend = SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    private val wentThrough = SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = hash)
    private val unknown = SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = hash)
    private val expired = 1_001 + TON_EXPIRY_MARGIN_SECONDS

    /** The phone's clock agrees with the one the expiry is compared with, unless a case says otherwise. */
    private fun decide(record: TonPendingSend?, intent: String, now: Long, lookup: TonSeqnoLookup?, phone: Long = now) =
        decideTonSend(record, intent, now, phone, lookup)

    @Test fun withoutARecordTheMessageIsSent() {
        assertEquals(SendGateDecision.SEND, decide(null, intent, 5_000, null))
        assertEquals(SendGateDecision.SEND, decide(null, intent, 5_000, TonSeqnoLookup.Failed))
    }

    @Test fun aMovedSeqnoMeansTheMessageWasProcessedOrReplacedAndNeverRunsAgain() {
        for (now in listOf(900L, 5_000L)) {
            assertEquals(wentThrough, decide(record, intent, now, TonSeqnoLookup.Read(5)))
            assertEquals(wentThrough, decide(record, other, now, TonSeqnoLookup.Read(9)))
            // The user saw that it was sent: nothing more to report.
            assertEquals(clearAndSend, decide(record.copy(seen = true), other, now, TonSeqnoLookup.Read(5)))
        }
    }

    @Test fun whileTheMessageHoldsOnlyItGoesOutAgain() {
        for (lookup in listOf(TonSeqnoLookup.Read(4), TonSeqnoLookup.Read(3), TonSeqnoLookup.Failed, null)) {
            assertEquals(resend, decide(record, intent, 900, lookup))
            assertEquals(resend, decide(record, intent, 1_000 + TON_EXPIRY_MARGIN_SECONDS, lookup))
            assertEquals(SendGateDecision.REFUSE, decide(record, other, 900, lookup))
            assertEquals(SendGateDecision.REFUSE, decide(record.copy(seen = true), other, 900, lookup))
        }
    }

    @Test fun afterTheHoldASeqnoThatIsNotHigherProvesNothingAndIsReportedOnceUnlessTheUserSawTheMessageSent() {
        // A node that lags behind says the same of a message that was processed. A deleted account starts at 0 again.
        for (seqno in 0..4) {
            assertEquals(unknown, decide(record, intent, expired, TonSeqnoLookup.Read(seqno)))
            assertEquals(unknown, decide(record, other, expired, TonSeqnoLookup.Read(seqno)))
            assertEquals(clearAndSend, decide(record.copy(seen = true), intent, expired, TonSeqnoLookup.Read(seqno)))
            assertEquals(clearAndSend, decide(record.copy(seen = true), other, expired, TonSeqnoLookup.Read(seqno)))
        }
    }

    @Test fun afterTheHoldOnlyALookupFailureRefusesAndKeepsTheRecord() {
        for (kept in listOf(record, record.copy(seen = true))) {
            assertEquals(SendGateDecision.REFUSE, decide(kept, intent, expired, TonSeqnoLookup.Failed))
            assertEquals(SendGateDecision.REFUSE, decide(kept, intent, expired, null))
        }
    }

    @Test fun theHoldEndsSixMinutesAfterTheRecordingWhateverTheExpirySays() {
        val years = record.copy(validUntil = 100_000_000)
        val unmoved = TonSeqnoLookup.Read(4)
        assertEquals(SendGateDecision.REFUSE, decide(years, other, 900, unmoved, phone = 700))
        assertEquals(SendGateDecision.REFUSE, decide(years, other, 900, unmoved, phone = 700 + TON_LONGEST_HOLD_SECONDS))
        assertEquals(unknown, decide(years, other, 900, unmoved, phone = 701 + TON_LONGEST_HOLD_SECONDS))
        // The phone's clock was set back: how long the message was kept cannot be told any more.
        assertEquals(unknown, decide(years, other, 900, unmoved, phone = 699))
        assertEquals(SendGateDecision.REFUSE, decide(years, other, 900, TonSeqnoLookup.Failed, phone = 699))
        // The expiry is compared with its own clock, whatever the phone's says.
        assertEquals(unknown, decide(record, other, expired, unmoved, phone = 700))
    }

    @Test fun aRecordOfAReleasedVersionHoldsUntilItsExpiryUnlessThatIsFurtherAheadThanAHoldCanLast() {
        val released = record.copy(recordedAt = null)
        val unmoved = TonSeqnoLookup.Read(4)
        assertEquals(SendGateDecision.REFUSE, decide(released, other, 1_000 - TON_LONGEST_HOLD_SECONDS, unmoved))
        assertEquals(unknown, decide(released, other, 999 - TON_LONGEST_HOLD_SECONDS, unmoved))
        assertEquals(SendGateDecision.REFUSE, decide(released, other, 1_000 + TON_EXPIRY_MARGIN_SECONDS, unmoved))
        assertEquals(unknown, decide(released, other, expired, unmoved))
        assertEquals(unknown, decide(released.copy(validUntil = 100_000_000), intent, 900, unmoved))
    }
}
