package jp.co.soramitsu.wallet.impl.data.network.blockchain

import org.junit.Assert.assertEquals
import org.junit.Test
import jp.co.soramitsu.common.submission.SendGateDecision

class TonSendGateTest {
    private val intent = "a".repeat(64)
    private val other = "b".repeat(64)
    private val hash = "c".repeat(64)
    private val record = TonPendingSend(intent, boc = "te6c", hash = hash, seqno = 4, validUntil = 1_000, accepted = false)
    private val resend = SendGateDecision(SendGateDecision.Action.RESEND_SAME)
    private val clearAndSend = SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    private val wentThrough = SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = hash)

    @Test fun withoutARecordTheMessageIsSent() {
        assertEquals(SendGateDecision.SEND, decideTonSend(null, intent, 5_000, null))
        assertEquals(SendGateDecision.SEND, decideTonSend(null, intent, 5_000, TonSeqnoLookup.Failed))
    }

    @Test fun aMovedSeqnoMeansTheMessageWasProcessedOrReplacedAndNeverRunsAgain() {
        for (now in listOf(900L, 5_000L)) {
            assertEquals(wentThrough, decideTonSend(record, intent, now, TonSeqnoLookup.Read(5)))
            assertEquals(wentThrough, decideTonSend(record, other, now, TonSeqnoLookup.Read(9)))
            // A node took it and the sender was told it was sent: nothing more to report.
            assertEquals(clearAndSend, decideTonSend(record.copy(accepted = true), other, now, TonSeqnoLookup.Read(5)))
        }
    }

    @Test fun whileTheMessageCanStillBeProcessedOnlyItGoesOutAgain() {
        for (lookup in listOf(TonSeqnoLookup.Read(4), TonSeqnoLookup.Failed, null)) {
            assertEquals(resend, decideTonSend(record, intent, 900, lookup))
            assertEquals(resend, decideTonSend(record, intent, 1_000 + TON_EXPIRY_MARGIN_SECONDS, lookup))
            assertEquals(SendGateDecision.REFUSE, decideTonSend(record, other, 900, lookup))
            assertEquals(SendGateDecision.REFUSE, decideTonSend(record.copy(accepted = true), other, 900, lookup))
        }
    }

    @Test fun afterItsExpiryAnUnmovedSeqnoMeansItCanNeverBeProcessed() {
        val expired = 1_001 + TON_EXPIRY_MARGIN_SECONDS
        assertEquals(clearAndSend, decideTonSend(record, intent, expired, TonSeqnoLookup.Read(4)))
        assertEquals(clearAndSend, decideTonSend(record, other, expired, TonSeqnoLookup.Read(4)))
    }

    @Test fun afterItsExpiryALookupFailureOrAnOlderSeqnoRefusesAndKeepsTheRecord() {
        val expired = 1_001 + TON_EXPIRY_MARGIN_SECONDS
        assertEquals(SendGateDecision.REFUSE, decideTonSend(record, intent, expired, TonSeqnoLookup.Failed))
        assertEquals(SendGateDecision.REFUSE, decideTonSend(record, intent, expired, null))
        assertEquals(SendGateDecision.REFUSE, decideTonSend(record, intent, expired, TonSeqnoLookup.Read(3)))
    }
}
