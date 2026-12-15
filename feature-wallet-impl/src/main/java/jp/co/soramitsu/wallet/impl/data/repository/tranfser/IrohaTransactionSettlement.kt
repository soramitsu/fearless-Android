package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import java.io.IOException
import jp.co.soramitsu.common.data.network.iroha.IrohaPipelineTransactionStatus
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiRoutes
import jp.co.soramitsu.common.data.network.iroha.IrohaTransactionSubmissionPayload
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException

/** A missing status is not proof of failure. Callers can reconcile this hash without signing again. */
internal class IrohaSettlementUnknown(val hash: String) : IllegalStateException("Iroha transaction status unknown for $hash")
internal class IrohaSettlementRejected(val hash: String, val kind: String) : IllegalStateException("Iroha transaction $kind")

/** One POST at most. Only ledger state for the locally derived hash can settle the outcome. */
internal class IrohaTransactionSettlement(
    private val torii: IrohaToriiClient,
    private val timeoutMs: Long = 60_000L,
    private val pollMs: Long = 1_000L
) {
    suspend fun submitAndWait(origin: String, signed: IrohaSignedTransfer): String {
        val hash = requireNotNull(signed.transactionHashHex)
        require(LOCAL_HASH.matches(hash) && signed.signedTransaction.isNotEmpty())
        try {
            val receipt: IrohaTransactionSubmissionPayload? = torii.submitTransaction(signed.signedTransaction.copyOf(), origin).payload
            // For an external payment, both identifiers name the intent. Never prefer one conflicting identifier.
            if (receipt == null || !matchesHash(receipt.entrypointHash, hash) ||
                !matchesHash(receipt.signedTransactionHash, hash) ||
                (receipt.txHash != null && !matchesHash(receipt.txHash, hash))
            ) throw IrohaSettlementUnknown(hash)
        } catch (_: IOException) {
            // The request may already have reached Torii. Reconcile by hash only.
        } catch (error: HttpException) {
            if (error.code() !in setOf(408, 409, 429) && error.code() < 500) throw error
        }
        return awaitState(origin, hash)
    }

    suspend fun awaitState(origin: String, hash: String): String {
        require(LOCAL_HASH.matches(hash))
        return withTimeoutOrNull(timeoutMs) {
            var applied = false
            while (!applied) {
                val response = try {
                    torii.transactionStatus(hash, origin, IrohaToriiRoutes.TransactionStatusScope.Global)
                } catch (_: IOException) {
                    null
                } catch (_: HttpException) {
                    null
                }
                if (response != null) {
                    if (!matchesHash(response.hash, hash) || response.scope != "global") throw IrohaSettlementUnknown(hash)
                    // Torii treats cached and queued rejections as provisional. A retry could pay twice.
                    if (response.resolvedFrom == "state") {
                        // Gson can leave a missing wire field null even on a non-null Kotlin property.
                        val status: IrohaPipelineTransactionStatus? = response.status
                        if (status == null || status.kind.isNullOrBlank()) throw IrohaSettlementUnknown(hash)
                        when (val kind = status.kind) {
                            "Applied" -> {
                                if ((status.blockHeight ?: 0L) < 1L) throw IrohaSettlementUnknown(hash)
                                applied = true
                            }
                            "Rejected", "Expired" -> throw IrohaSettlementRejected(hash, kind)
                        }
                    }
                }
                if (!applied) delay(pollMs)
            }
            hash
        } ?: throw IrohaSettlementUnknown(hash)
    }

    private fun matchesHash(value: String?, expected: String): Boolean {
        if (value == null) return false
        if (value.equals(expected, ignoreCase = true)) return true
        // Torii also serializes marked hashes as checksummed literals.
        val body = "hash:" + expected.uppercase()
        var crc = 0xffff
        for (char in body) {
            crc = crc xor (char.code shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xffff else (crc shl 1) and 0xffff
            }
        }
        return value == body + "#" + crc.toString(16).uppercase().padStart(4, '0')
    }

    private companion object {
        val LOCAL_HASH = Regex("[0-9a-f]{63}[13579bdf]")
    }
}
