package jp.co.soramitsu.common.submission

import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Test

class SubstrateSendGateTest {
    private val hash = "0x" + "ab".repeat(32)
    private val record = SubstratePendingSend(hash, nonce = 5.big, lastValidBlock = 163.big, acknowledged = false)
    private val send = SendGateDecision.SEND
    private val clearAndSend = SendGateDecision(SendGateDecision.Action.SEND, clear = true)
    private val unknown = SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = hash)
    private val wentThrough = SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = hash)

    @Test fun withoutARecordTheTransferIsSent() {
        assertEquals(send, decideSubstrateSend(null, null))
        assertEquals(send, decideSubstrateSend(null, SubstrateGateLookup.Failed))
    }

    @Test fun anAcknowledgedRecordWasReportedSentAndIsDropped() {
        assertEquals(clearAndSend, decideSubstrateSend(record.copy(acknowledged = true), null))
        assertEquals(clearAndSend, decideSubstrateSend(record.copy(acknowledged = true), SubstrateGateLookup.Failed))
    }

    @Test fun aLookupFailureOrARecordWithoutAnEndRefusesAndKeepsIt() {
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record, null))
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record, SubstrateGateLookup.Failed))
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record.copy(lastValidBlock = null), read(head = 500, nonce = 5)))
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record.copy(toldSent = true), SubstrateGateLookup.Failed))
    }

    @Test fun withoutANonceOrAnEraTheOutcomeIsUnknownOnceItsLastBlockIsFinal() {
        for (one in listOf(record.copy(nonce = null), record.copy(withoutEra = true), record.copy(nonce = null, withoutEra = true))) {
            assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(one, read(head = 162, nonce = 5)))
            assertEquals(unknown, decideSubstrateSend(one, read(head = 163, nonce = 5)))
        }
        // A nonce answers whenever it is used; without one the finalized nonce says nothing about it.
        assertEquals(wentThrough, decideSubstrateSend(record.copy(withoutEra = true), read(head = 900, nonce = 6)))
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record.copy(nonce = null), read(head = 162, nonce = 9)))
    }

    @Test fun bytesFoundInAFinalizedBlockWentThrough() {
        assertEquals(wentThrough, decideSubstrateSend(record.copy(nonce = null, included = true), read(head = 100, nonce = 0)))
    }

    @Test fun oneTheUserWasToldWasSentHoldsUntilItIsSettledAndThenStopsNothing() {
        val told = record.copy(toldSent = true)
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(told, read(head = 162, nonce = 5)))
        assertEquals(clearAndSend, decideSubstrateSend(told, read(head = 120, nonce = 6)))
        assertEquals(clearAndSend, decideSubstrateSend(told, read(head = 163, nonce = 5)))
        assertEquals(clearAndSend, decideSubstrateSend(told.copy(nonce = null), read(head = 163, nonce = 5)))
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
        assertEquals(clearAndSend, decideSubstrateSend(record, read(head = 900, nonce = 5)))
    }

    @Test fun aNonceOfZeroOrBelowTheRecordedOneProvesNothingBecauseARemovedAccountAnswersZero() {
        assertEquals(SendGateDecision.REFUSE, decideSubstrateSend(record, read(head = 162, nonce = 0)))
        assertEquals(unknown, decideSubstrateSend(record, read(head = 163, nonce = 0)))
        assertEquals(unknown, decideSubstrateSend(record, read(head = 900, nonce = 4)))
        val first = record.copy(nonce = 0.big)
        assertEquals(unknown, decideSubstrateSend(first, read(head = 163, nonce = 0)))
        assertEquals(wentThrough, decideSubstrateSend(first, read(head = 163, nonce = 1)))
        assertEquals(clearAndSend, decideSubstrateSend(record.copy(toldSent = true), read(head = 163, nonce = 0)))
    }

    @Test fun anyUnresolvedRecordOfTheAccountRefusesAndNothingIsDropped() {
        val used = record.copy(transactionHash = "0x" + "cd".repeat(32), nonce = 4.big)
        val refuse = AccountSubmissionDecision(SendGateDecision.Action.REFUSE)
        assertEquals(refuse, decideAccountSubmission(listOf(record), read(head = 120, nonce = 5)))
        assertEquals(refuse, decideAccountSubmission(listOf(used, record), read(head = 120, nonce = 5)))
        assertEquals(refuse, decideAccountSubmission(listOf(record.copy(acknowledged = true), record), null))
    }

    @Test fun eachUsedNonceIsReportedInItsTurnAndDeadRecordsGoWithTheFirst() {
        val dead = record.copy(nonce = 6.big)
        val other = record.copy(transactionHash = "0x" + "cd".repeat(32), nonce = 4.big)
        assertEquals(
            AccountSubmissionDecision(SendGateDecision.Action.ALREADY_SENT, settled = setOf(0), reported = 1, hash = hash),
            decideAccountSubmission(listOf(dead, record, other), read(head = 163, nonce = 6))
        )
        assertEquals(
            AccountSubmissionDecision(SendGateDecision.Action.ALREADY_SENT, reported = 0, hash = other.transactionHash),
            decideAccountSubmission(listOf(other), read(head = 163, nonce = 6))
        )
        assertEquals(
            AccountSubmissionDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, settled = setOf(1), reported = 0, hash = hash),
            decideAccountSubmission(listOf(record.copy(nonce = null), dead, other), read(head = 163, nonce = 6))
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
