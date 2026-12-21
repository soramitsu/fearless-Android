package jp.co.soramitsu.common.submission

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

    @Test fun anyUnresolvedRecordOfTheAccountRefusesAndNothingIsDropped() {
        val used = record.copy(transactionHash = "0x" + "cd".repeat(32), nonce = 4.big)
        val refuse = AccountSubmissionDecision(SendGateDecision.Action.REFUSE)
        assertEquals(refuse, decideAccountSubmission(listOf(record), read(head = 120, nonce = 5)))
        assertEquals(refuse, decideAccountSubmission(listOf(used, record), read(head = 120, nonce = 5)))
        assertEquals(refuse, decideAccountSubmission(listOf(record.copy(acknowledged = true), record), null))
    }

    @Test fun eachUsedNonceIsReportedOnceAndDeadRecordsGoWithTheFirst() {
        val dead = record.copy(nonce = 9.big)
        val other = record.copy(transactionHash = "0x" + "cd".repeat(32), nonce = 4.big)
        assertEquals(
            AccountSubmissionDecision(SendGateDecision.Action.ALREADY_SENT, settled = setOf(0, 1), hash = hash),
            decideAccountSubmission(listOf(dead, record, other), read(head = 163, nonce = 6))
        )
        assertEquals(
            AccountSubmissionDecision(SendGateDecision.Action.ALREADY_SENT, settled = setOf(0), hash = other.transactionHash),
            decideAccountSubmission(listOf(other), read(head = 163, nonce = 6))
        )
    }

    @Test fun withNothingUnresolvedEveryRecordIsDroppedAndTheOperationGoes() {
        assertEquals(AccountSubmissionDecision(SendGateDecision.Action.SEND), decideAccountSubmission(emptyList(), null))
        assertEquals(
            AccountSubmissionDecision(SendGateDecision.Action.SEND, settled = setOf(0, 1)),
            decideAccountSubmission(listOf(record, record.copy(acknowledged = true, nonce = null)), read(head = 163, nonce = 5))
        )
    }

    private fun read(head: Int, nonce: Int) = SubstrateGateLookup.Read(head.big, nonce.big)

    private val Int.big: BigInteger get() = toBigInteger()
}
