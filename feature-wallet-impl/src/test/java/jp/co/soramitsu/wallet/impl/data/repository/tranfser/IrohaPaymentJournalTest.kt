package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import jp.co.soramitsu.common.data.storage.Preferences
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class IrohaPaymentJournalTest {
    private val hash = "a".repeat(63) + "1"
    private val fingerprint = "b".repeat(64)
    private val scope = "iroha:test"
    private val id = UUID.randomUUID().toString()
    private var storage: String? = null
    private var durable = true
    private var submissions = 0
    private var signatures = 0
    private var reads = 0
    private val preferences = mockk<Preferences> {
        every { getString(any()) } answers { storage }
        every { replaceStringsDurably(any(), any()) } answers {
            if (durable) storage = firstArg<Map<String, String>>().values.single()
            durable
        }
    }

    private suspend fun pay(review: String = id, fail: Boolean = false): String =
        IrohaPaymentJournal(preferences).execute(
            scope, review, fingerprint, current = {},
            prepare = { signatures++; IrohaSignedTransfer(byteArrayOf(1), hash) },
            submit = {
                submissions++
                check(storage?.endsWith("Pending") == true)
                delay(1)
                if (fail) throw IrohaSettlementUnknown(hash)
                hash
            },
            reconcile = { reads++; it }
        )

    @Test
    fun restartReconcilesOnlyTheRetainedHash() {
        val error = assertThrows(NativeSendException::class.java) { runBlocking { pay(fail = true) } }
        assertEquals(NativeSendException.Code.PAYMENT_PENDING, error.code)
        assertEquals(hash, error.transactionId)
        assertEquals(hash, runBlocking { pay() })
        assertEquals(hash, runBlocking { pay() })
        assertEquals(1, signatures)
        assertEquals(1, submissions)
        assertEquals(1, reads)
    }

    @Test
    fun concurrentReviewSubmitsOnce() {
        val results = runBlocking { List(3) { async { pay() } }.awaitAll() }
        assertEquals(List(3) { hash }, results)
        assertEquals(1, signatures)
        assertEquals(1, submissions)
    }

    @Test
    fun reconciliationOfAnOlderReviewDoesNotSendTheNewOne() {
        assertThrows(NativeSendException::class.java) { runBlocking { pay(fail = true) } }
        val error = assertThrows(NativeSendException::class.java) { runBlocking { pay(UUID.randomUUID().toString()) } }
        assertEquals(NativeSendException.Code.REVIEW_REQUIRED, error.code)
        assertEquals(1, signatures)
        assertEquals(1, submissions)
    }

    @Test
    fun corruptOrNonDurableStorageBlocksSubmission() {
        storage = "broken"
        assertThrows(NativeSendException::class.java) { runBlocking { pay() } }
        assertEquals(0, signatures)
        storage = null
        durable = false
        assertThrows(NativeSendException::class.java) { runBlocking { pay() } }
        assertEquals(0, submissions)
    }
}
