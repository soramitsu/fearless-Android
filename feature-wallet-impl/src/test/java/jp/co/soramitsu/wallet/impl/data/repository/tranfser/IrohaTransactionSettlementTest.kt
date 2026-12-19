package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import com.google.gson.Gson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import jp.co.soramitsu.common.data.network.iroha.IrohaPipelineTransactionStatus
import jp.co.soramitsu.common.data.network.iroha.IrohaPipelineTransactionStatusResponse
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiRoutes.TransactionStatusScope.Global
import jp.co.soramitsu.common.data.network.iroha.IrohaTransactionSubmissionPayload
import jp.co.soramitsu.common.data.network.iroha.IrohaTransactionSubmissionReceipt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class IrohaTransactionSettlementTest {
    private val origin = "https://taira.sora.org"
    private val hash = "0d13b33099738791e497d16c64d90115d3ddab50abffff887821ffd3c6d4ccd5"
    private val signed = IrohaSignedTransfer(byteArrayOf(1), hash)
    private val client = mockk<IrohaToriiClient>()
    private val settlement = IrohaTransactionSettlement(client, timeoutMs = 3_000, pollMs = 1)

    private fun receipt(returned: String) = IrohaTransactionSubmissionReceipt(
        IrohaTransactionSubmissionPayload(hash, hash, returned, 1L, 2L)
    )

    private fun status(kind: String, source: String, id: String = hash) = IrohaPipelineTransactionStatusResponse(
        id, IrohaPipelineTransactionStatus(kind, blockHeight = 123L), "global", source
    )

    private fun decoded(fields: Map<String, String>) = Gson().run {
        fromJson(toJson(mapOf("payload" to fields)), IrohaTransactionSubmissionReceipt::class.java)
    }

    @Test
    fun incompleteStateResponseKeepsTheOriginalHashForRecovery() {
        for (rawStatus in listOf("null", "{}", """{"kind":" "}""")) {
            val response = Gson().fromJson(
                """{"hash":"$hash","scope":"global","resolved_from":"state","status":$rawStatus}""",
                IrohaPipelineTransactionStatusResponse::class.java
            )
            coEvery { client.transactionStatus(hash, origin, Global) } returns response
            val unknown = assertThrows(IrohaSettlementUnknown::class.java) { runBlocking { settlement.awaitState(origin, hash) } }
            assertEquals(hash, unknown.hash)
        }
        coVerify(exactly = 3) { client.transactionStatus(hash, origin, Global) }
        coVerify(exactly = 0) { client.submitTransaction(any(), any()) }
    }

    @Test
    fun onlyGlobalStateWithPositiveBlockHeightCanSettleAPayment() {
        val applied = status("Applied", "state")
        val invalid = listOf(
            applied.copy(scope = "auto"),
            applied.copy(scope = "local"),
            status("Rejected", "state").copy(scope = "local"),
            applied.copy(status = IrohaPipelineTransactionStatus("Applied")),
            applied.copy(status = IrohaPipelineTransactionStatus("Applied", blockHeight = 0)),
            applied.copy(status = IrohaPipelineTransactionStatus("Applied", blockHeight = -1))
        )
        coEvery { client.transactionStatus(hash, origin, Global) } returnsMany invalid
        repeat(invalid.size) {
            assertThrows(IrohaSettlementUnknown::class.java) { runBlocking { settlement.awaitState(origin, hash) } }
        }
        coVerify(exactly = invalid.size) { client.transactionStatus(hash, origin, Global) }
        coVerify(exactly = 0) { client.submitTransaction(any(), any()) }
    }

    @Test
    fun externalReceiptRequiresSignedAndEntrypointHashesAndChecksEverySuppliedAlias() {
        val valid = mapOf("entrypoint_hash" to hash, "signed_transaction_hash" to hash, "tx_hash" to hash)
        val invalid = listOf(
            valid - "entrypoint_hash",
            valid - "signed_transaction_hash",
            mapOf("tx_hash" to hash),
            emptyMap(),
            valid + ("tx_hash" to "")
        ) + valid.keys.map { valid + (it to "f".repeat(64)) }
        coEvery { client.submitTransaction(any(), origin) } returnsMany invalid.map(::decoded)
        repeat(invalid.size) {
            val error = assertThrows(IrohaSettlementUnknown::class.java) {
                runBlocking { settlement.submitAndWait(origin, signed) }
            }
            assertEquals(hash, error.hash)
        }
        coVerify(exactly = invalid.size) { client.submitTransaction(any(), origin) }
        coVerify(exactly = 0) { client.transactionStatus(any(), any(), any()) }
    }

    @Test
    fun tairaReceiptLiteralMustMatchLocalIntentAndItsChecksum() {
        // Public signed_transaction_hash and final state from Taira block 21710. Reconstruct the other fields.
        val intent = "f402b430286db9549d3e2a7954515ffd7e22a0dec33e4a194199266fd3ee24e9"
        val literal = "hash:F402B430286DB9549D3E2A7954515FFD7E22A0DEC33E4A194199266FD3EE24E9#0AB7"
        val payment = IrohaSignedTransfer(byteArrayOf(1), intent)
        val fields = mapOf("entrypoint_hash" to intent, "signed_transaction_hash" to literal)
        coEvery { client.submitTransaction(any(), origin) } returnsMany listOf(
            decoded(fields + ("entrypoint_hash" to (literal.dropLast(1) + "0"))),
            decoded(fields + ("signed_transaction_hash" to (literal.dropLast(1) + "0"))),
            decoded(fields + ("tx_hash" to (literal.dropLast(1) + "0"))),
            decoded(fields),
            decoded(fields + ("tx_hash" to literal))
        )
        coEvery { client.transactionStatus(intent, origin, Global) } returns IrohaPipelineTransactionStatusResponse(
            intent, IrohaPipelineTransactionStatus("Applied", blockHeight = 21710), "global", "state"
        )
        repeat(3) {
            assertThrows(IrohaSettlementUnknown::class.java) { runBlocking { settlement.submitAndWait(origin, payment) } }
        }
        repeat(2) { assertEquals(intent, runBlocking { settlement.submitAndWait(origin, payment) }) }
        coVerify(exactly = 2) { client.transactionStatus(intent, origin, Global) }
    }

    @Test
    fun ambiguousPostNeverRepeatsAndOnlyStateCountsAsApplied() {
        coEvery { client.submitTransaction(any(), origin) } throws IOException("dropped response")
        coEvery { client.transactionStatus(hash, origin, Global) } throws IOException("retry read") andThen
            status("Queued", "cache") andThen status("Applied", "cache") andThen status("Applied", "state")
        assertEquals(hash, runBlocking { settlement.submitAndWait(origin, signed) })
        coVerify(exactly = 1) { client.submitTransaction(any(), origin) }
        coVerify(exactly = 4) { client.transactionStatus(hash, origin, Global) }
    }

    @Test
    fun cachedAndQueuedFailuresCanStillResolveToAppliedWithoutAnotherSubmission() {
        coEvery { client.submitTransaction(any(), origin) } returns receipt(hash)
        coEvery { client.transactionStatus(hash, origin, Global) } returns
            status("Rejected", "cache") andThen status("Expired", "queue") andThen status("Applied", "state")
        assertEquals(hash, runBlocking { settlement.submitAndWait(origin, signed) })
        coVerify(exactly = 1) { client.submitTransaction(any(), origin) }
        coVerify(exactly = 3) { client.transactionStatus(hash, origin, Global) }
    }

    @Test
    fun onlyStateCanConfirmRejection() {
        coEvery { client.submitTransaction(any(), origin) } returns receipt(hash)
        coEvery { client.transactionStatus(hash, origin, Global) } returns
            status("Expired", "cache") andThen status("Rejected", "queue") andThen status("Rejected", "state")
        val error = assertThrows(IrohaSettlementRejected::class.java) {
            runBlocking { settlement.submitAndWait(origin, signed) }
        }
        assertEquals(hash, error.hash)
        assertEquals("Rejected", error.kind)
        coVerify(exactly = 1) { client.submitTransaction(any(), origin) }
        coVerify(exactly = 3) { client.transactionStatus(hash, origin, Global) }
    }

    @Test
    fun provisionalFailureWithoutStateTimesOutAsUnknown() {
        coEvery { client.submitTransaction(any(), origin) } returns receipt(hash)
        coEvery { client.transactionStatus(hash, origin, Global) } returns status("Rejected", "cache")
        val short = IrohaTransactionSettlement(client, timeoutMs = 100, pollMs = 200)
        val error = assertThrows(IrohaSettlementUnknown::class.java) {
            runBlocking { short.submitAndWait(origin, signed) }
        }
        assertEquals(hash, error.hash)
        coVerify(exactly = 1) { client.submitTransaction(any(), origin) }
    }

    @Test
    fun mismatchInReceiptOrStatusCannotConfirmPayment() {
        coEvery { client.submitTransaction(any(), origin) } returns receipt("f".repeat(64)) andThen receipt(hash)
        coEvery { client.transactionStatus(hash, origin, Global) } returns status("Applied", "state", "f".repeat(64))
        repeat(2) {
            val error = assertThrows(IrohaSettlementUnknown::class.java) {
                runBlocking { settlement.submitAndWait(origin, signed) }
            }
            assertEquals(hash, error.hash)
        }
        coVerify(exactly = 1) { client.transactionStatus(hash, origin, Global) }
    }

    @Test
    fun expirationAndTimeoutAreDistinct() {
        coEvery { client.submitTransaction(any(), origin) } returns receipt(hash)
        coEvery { client.transactionStatus(hash, origin, Global) } returns status("Expired", "state") andThen status("Committed", "state")
        assertThrows(IrohaSettlementRejected::class.java) { runBlocking { settlement.submitAndWait(origin, signed) } }
        val short = IrohaTransactionSettlement(client, timeoutMs = 100, pollMs = 200)
        assertThrows(IrohaSettlementUnknown::class.java) { runBlocking { short.submitAndWait(origin, signed) } }
    }

    @Test
    fun missingLocalHashBlocksSubmission() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { settlement.submitAndWait(origin, IrohaSignedTransfer(byteArrayOf(1))) }
        }
        coVerify(exactly = 0) { client.submitTransaction(any(), any()) }
    }
}
