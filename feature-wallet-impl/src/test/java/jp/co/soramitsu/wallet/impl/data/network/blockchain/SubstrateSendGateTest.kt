package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Test

class SubstrateSendGateTest {
    private val hash = "0x" + "ab".repeat(32)
    private val record = SubstratePendingSend(hash, nonce = 5.big, lastValidBlock = 163.big, acknowledged = false)
    private val send = SendGateDecision.SEND
    private val clearAndSend = SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    private val wentThrough = SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = hash)

    @Test fun withoutARecordTheTransferIsSent() {
        assertEquals(send, decideSubstrateSend(null, null))
        assertEquals(send, decideSubstrateSend(null, SubstrateGateLookup.Failed))
    }

    @Test fun anAcknowledgedRecordWasReportedSentAndIsDropped() {
        assertEquals(clearAndSend, decideSubstrateSend(record.copy(acknowledged = true), null))
        assertEquals(clearAndSend, decideSubstrateSend(record.copy(acknowledged = true), SubstrateGateLookup.Failed))
    }

    @Test fun aLookupFailureOrARecordWithoutItsNonceOrWindowRefusesAndKeepsIt() {
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record, null))
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record, SubstrateGateLookup.Failed))
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record.copy(nonce = null), read(head = 500, nonce = 9)))
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record.copy(lastValidBlock = null), read(head = 500, nonce = 5)))
    }

    @Test fun aUsedNonceMeansTheTransferWentThroughOrWasReplaced() {
        assertEquals(wentThrough, decideSubstrateSend(record, read(head = 120, nonce = 6)))
        assertEquals(wentThrough, decideSubstrateSend(record, read(head = 500, nonce = 9)))
        assertEquals(wentThrough, decideSubstrateSend(record.copy(lastValidBlock = null), read(head = 120, nonce = 6)))
    }

    @Test fun anUnusedNonceRefusesUntilTheWindowIsFinalized() {
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record, read(head = 100, nonce = 5)))
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record, read(head = 162, nonce = 5)))
        assertEquals(clearAndSend, decideSubstrateSend(record, read(head = 163, nonce = 5)))
        assertEquals(clearAndSend, decideSubstrateSend(record, read(head = 900, nonce = 4)))
    }

    private fun read(head: Int, nonce: Int) = SubstrateGateLookup.Read(head.big, nonce.big)

    private val Int.big: BigInteger get() = toBigInteger()
}
