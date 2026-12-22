package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Test
import jp.co.soramitsu.common.submission.SendGateDecision
import jp.co.soramitsu.common.submission.SendGateDecision.Action

class EvmSendGateTest {
    private val nonce = BigInteger.valueOf(9)
    private val first = "0x" + "a".repeat(64)
    private val second = "0x" + "b".repeat(64)
    private val record = EvmPendingSend(INTENT, nonce, listOf(first, second))

    private fun read(latest: Long, vararg receipts: EvmReceipt) = EvmGateLookup.Read(BigInteger.valueOf(latest), receipts.toList())

    @Test
    fun shouldSend_whenNothingIsRecorded() {
        assertEquals(SendGateDecision.SEND, decideEvmSend(null, OTHER, null))
    }

    @Test
    fun shouldRefuseAndKeep_whenTheLookupFails() {
        assertEquals(SendGateDecision.REFUSE, decideEvmSend(record, INTENT, EvmGateLookup.Failed))
        assertEquals(SendGateDecision.REFUSE, decideEvmSend(record, OTHER, null))
    }

    @Test
    fun shouldRefuse_whenTheReceiptsDoNotMatchTheCopies() {
        assertEquals(SendGateDecision.REFUSE, decideEvmSend(record, INTENT, read(9, EvmReceipt.NONE)))
    }

    @Test
    fun shouldReportTheCopyThatWentThroughOnce_whenAReceiptSucceeded() {
        val decision = decideEvmSend(record, OTHER, read(10, EvmReceipt.NONE, EvmReceipt.SUCCEEDED))
        assertEquals(SendGateDecision(Action.ALREADY_SENT, clear = true, hash = second), decision)
        // The receipt is read after the nonce, so it wins even when the nonce read was older.
        assertEquals(Action.ALREADY_SENT, decideEvmSend(record, INTENT, read(9, EvmReceipt.SUCCEEDED, EvmReceipt.NONE)).action)
    }

    @Test
    fun shouldClearAndSend_whenACopyReverted() {
        assertEquals(SendGateDecision(Action.SEND, clear = true), decideEvmSend(record, OTHER, read(10, EvmReceipt.REVERTED, EvmReceipt.NONE)))
    }

    @Test
    fun shouldReportAnUnknownOutcomeOnce_whenTheNoncePassedWithoutAReceipt() {
        val none = read(10, EvmReceipt.NONE, EvmReceipt.NONE)
        val unknown = SendGateDecision(Action.OUTCOME_UNKNOWN, clear = true, hash = second)
        // The same payment too: the first one may have landed.
        assertEquals(unknown, decideEvmSend(record, INTENT, none))
        assertEquals(unknown, decideEvmSend(record, OTHER, none))
        // With a cancel recorded, the payment is what the user has to look for.
        assertEquals(unknown, decideEvmSend(cancelled, OTHER, read(10, EvmReceipt.NONE, EvmReceipt.NONE, EvmReceipt.NONE)))
        // A reverted transaction used the nonce: nothing was paid.
        assertEquals(SendGateDecision(Action.SEND, clear = true), decideEvmSend(record, INTENT, read(10, EvmReceipt.NONE, EvmReceipt.REVERTED)))
    }

    @Test
    fun shouldSignTheSamePaymentWithTheRecordedNonce_whenItIsUnresolved() {
        val decision = decideEvmSend(record, INTENT, read(9, EvmReceipt.NONE, EvmReceipt.NONE))
        assertEquals(SendGateDecision(Action.RESEND_SAME, nonce = nonce), decision)
        assertEquals(Action.RESEND_SAME, decideEvmSend(record, INTENT, read(8, EvmReceipt.NONE, EvmReceipt.NONE)).action)
    }

    @Test
    fun shouldRefuseAnyOtherSend_whenOneIsUnresolved() {
        assertEquals(SendGateDecision.REFUSE, decideEvmSend(record, OTHER, read(9, EvmReceipt.NONE, EvmReceipt.NONE)))
    }

    @Test
    fun shouldRefuseTheSamePayment_whenItWasSignedTooOften() {
        val full = record.copy(hashes = (1..EVM_MAX_COPIES).map { "0x" + it.toString().padStart(64, '0') })
        val none = Array(EVM_MAX_COPIES) { EvmReceipt.NONE }
        assertEquals(SendGateDecision.REFUSE, decideEvmSend(full, INTENT, read(9, *none)))
    }

    private val cancel = "0x" + "c".repeat(64)
    private val cancelled = record.copy(hashes = listOf(first, second, cancel), cancel = cancel)

    @Test
    fun shouldReportTheCancelOnce_whenItLanded() {
        val decision = decideEvmSend(cancelled, OTHER, read(10, EvmReceipt.NONE, EvmReceipt.NONE, EvmReceipt.SUCCEEDED))
        assertEquals(SendGateDecision(Action.CANCELLED, clear = true, hash = cancel), decision)
    }

    @Test
    fun shouldReportThePayment_whenACopyLandedInsteadOfTheCancel() {
        val decision = decideEvmSend(cancelled, OTHER, read(10, EvmReceipt.SUCCEEDED, EvmReceipt.NONE, EvmReceipt.NONE))
        assertEquals(SendGateDecision(Action.ALREADY_SENT, clear = true, hash = first), decision)
    }

    @Test
    fun shouldNeverSignACancelledPaymentAgain() {
        val none = read(9, EvmReceipt.NONE, EvmReceipt.NONE, EvmReceipt.NONE)
        assertEquals(SendGateDecision.REFUSE, decideEvmSend(cancelled, INTENT, none))
        assertEquals(SendGateDecision.REFUSE, decideEvmSend(cancelled, OTHER, none))
        // The cancel counts as a recorded transaction: its receipt must be read too.
        assertEquals(SendGateDecision.REFUSE, decideEvmSend(cancelled, OTHER, read(10, EvmReceipt.NONE, EvmReceipt.NONE)))
        assertEquals(listOf(first, second), cancelled.copies)
    }

    @Test
    fun shouldCancelWithTheRecordedNonce_whileACopyCanStillLand() {
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.CANCEL, nonce = nonce), decideEvmCancel(record, read(9, EvmReceipt.NONE, EvmReceipt.NONE)))
        // A second cancel replaces the first: it is not refused.
        val again = decideEvmCancel(cancelled, read(9, EvmReceipt.NONE, EvmReceipt.NONE, EvmReceipt.NONE))
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.CANCEL, nonce = nonce), again)
    }

    @Test
    fun shouldCancel_whenThePaymentWasSignedTheMostTimes() {
        val full = record.copy(hashes = (1..EVM_MAX_COPIES).map { "0x" + it.toString().padStart(64, '0') })
        val none = Array(EVM_MAX_COPIES) { EvmReceipt.NONE }
        assertEquals(EvmCancelDecision.Action.CANCEL, decideEvmCancel(full, read(9, *none)).action)
    }

    @Test
    fun shouldCancelNothing_withoutARecordOrOnceNothingCanLand() {
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.NOTHING_TO_CANCEL), decideEvmCancel(null, null))
        val passed = decideEvmCancel(record, read(10, EvmReceipt.NONE, EvmReceipt.NONE))
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = second), passed)
        val reverted = decideEvmCancel(record, read(9, EvmReceipt.REVERTED, EvmReceipt.NONE))
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.NOTHING_TO_CANCEL, clear = true), reverted)
    }

    @Test
    fun shouldReportInsteadOfCancelling_whenAPaymentOrCancelLanded() {
        val went = decideEvmCancel(cancelled, read(10, EvmReceipt.NONE, EvmReceipt.SUCCEEDED, EvmReceipt.NONE))
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.ALREADY_SENT, clear = true, hash = second), went)
        val landed = decideEvmCancel(cancelled, read(10, EvmReceipt.NONE, EvmReceipt.NONE, EvmReceipt.SUCCEEDED))
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.CANCELLED, clear = true, hash = cancel), landed)
    }

    @Test
    fun shouldRefuseToCancel_whenTheNetworkCannotBeRead() {
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.REFUSE), decideEvmCancel(record, EvmGateLookup.Failed))
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.REFUSE), decideEvmCancel(record, read(9, EvmReceipt.NONE)))
    }

    @Test
    fun shouldBumpEveryKnownFeeByAtLeastTenPercentRoundedUp() {
        assertEquals(BigInteger.valueOf(11), bumpedEvmFee(BigInteger.TEN))
        // 12.1 and 1.1, rounded up.
        assertEquals(BigInteger.valueOf(13), bumpedEvmFee(BigInteger.valueOf(11)))
        assertEquals(BigInteger.valueOf(2), bumpedEvmFee(BigInteger.ONE))
        assertEquals(BigInteger.ZERO, bumpedEvmFee(BigInteger.ZERO))
        val estimate = EvmFees(BigInteger.valueOf(102), BigInteger.valueOf(2))
        val known = listOf(EvmFees(BigInteger.valueOf(1001), BigInteger.valueOf(101)), EvmFees(BigInteger.valueOf(500), BigInteger.valueOf(300)))
        // The highest cap and the highest tip, each bumped: 1001 -> 1102, 300 -> 330.
        assertEquals(EvmFees(BigInteger.valueOf(1102), BigInteger.valueOf(330)), evmCancelFees(known, estimate))
        // A legacy recorded price is both cap and tip; the cap never falls below the tip.
        val legacy = listOf(EvmFees(BigInteger.valueOf(2000), null))
        assertEquals(EvmFees(BigInteger.valueOf(2200), BigInteger.valueOf(2200)), evmCancelFees(legacy, estimate))
        // A legacy estimate gives a legacy cancel above every known cap and tip.
        assertEquals(EvmFees(BigInteger.valueOf(1102), null), evmCancelFees(known, EvmFees(BigInteger.valueOf(80), null)))
    }

    @Test
    fun shouldPayTheEstimate_whenTheNodeKnowsNoRecordedTransactionOrAsksMore() {
        val estimate = EvmFees(BigInteger.valueOf(102), BigInteger.valueOf(2))
        assertEquals(estimate, evmCancelFees(emptyList(), estimate))
        assertEquals(estimate, evmCancelFees(listOf(EvmFees(BigInteger.valueOf(50), BigInteger.ONE)), estimate))
    }

    @Test
    fun shouldGiveTheCancelAtLeastATransfersGasAndTwentyPercentAboveALargerEstimate() {
        assertEquals(BigInteger.valueOf(21_000), evmCancelGasLimit(BigInteger.valueOf(21_000)))
        assertEquals(BigInteger.valueOf(21_000), evmCancelGasLimit(BigInteger.valueOf(20_000)))
        assertEquals(BigInteger.valueOf(25_202), evmCancelGasLimit(BigInteger.valueOf(21_001)))
        assertEquals(BigInteger.valueOf(480_002), evmCancelGasLimit(BigInteger.valueOf(400_001)))
    }

    private companion object {
        val INTENT = "1".repeat(64)
        val OTHER = "2".repeat(64)
    }
}
