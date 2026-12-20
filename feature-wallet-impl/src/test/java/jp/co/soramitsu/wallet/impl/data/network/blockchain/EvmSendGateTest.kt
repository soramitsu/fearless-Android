package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SendGateDecision.Action
import org.junit.Assert.assertEquals
import org.junit.Test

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
    fun shouldClearAndSend_whenTheNoncePassedWithoutAReceipt() {
        assertEquals(SendGateDecision(Action.SEND, clear = true), decideEvmSend(record, OTHER, read(10, EvmReceipt.NONE, EvmReceipt.NONE)))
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

    private companion object {
        val INTENT = "1".repeat(64)
        val OTHER = "2".repeat(64)
    }
}
