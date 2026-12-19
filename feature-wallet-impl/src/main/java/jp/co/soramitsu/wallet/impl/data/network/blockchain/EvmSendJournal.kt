package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import javax.inject.Inject
import javax.inject.Singleton
import jp.co.soramitsu.common.data.network.send.WalletSendJournal.Companion.scopeHash
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.coredb.model.OperationLocal
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.utils.Numeric

/**
 * Keeps public transaction hashes, nonces and digests of payment details, never signed bytes.
 * A new fee, nonce, draft ID or address casing must not bypass a previous uncertain submission.
 */
@Singleton
class EvmSendJournal @Inject constructor(
    private val preferences: Preferences,
    private val pool: EthereumConnectionPool,
    private val operations: OperationDao
) {
    enum class Status(val resolved: Boolean) {
        Unknown(false), Pending(false), Confirmed(true), Failed(true), Replaced(true)
    }

    private val failedWrites = mutableSetOf<String>()

    private fun key(chainId: String, sender: String, assetId: String): String =
        "evm.pending.v1." + scopeHash(listOf(chainId, sender.lowercase(), assetId.lowercase()).joinToString("\n"))

    private fun Transfer.scope() = key(chainAsset.chainId, sender, chainAsset.id)
    private fun Transfer.intent() = scopeHash(recipient.lowercase() + "\n" + amountInPlanks)

    private fun read(key: String): Map<String, String> {
        check(key !in failedWrites)
        val encoded = preferences.getString(key) ?: return emptyMap()
        val lines = encoded.lines()
        val records = lines.associate { line ->
            check(RECORD.matches(line))
            line.substringBefore(' ') to line.substringAfter(' ')
        }
        check(records.size == lines.size)
        return records
    }

    // Write the nonce alongside the original v1 record. Old hash-only payments remain readable.
    private fun persist(key: String, records: Map<String, String>, hash: String, nonce: BigInteger?) {
        val value = records.takeUnless { it.isEmpty() }?.entries?.joinToString("\n") { it.key + " " + it.value }
        val nonceKey = "$key.nonce.$hash"
        val fields = mapOf(key to value, nonceKey to nonce?.let { "$it " + scopeHash("$nonceKey $it") })
        val success = try {
            val updates = fields.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()
            preferences.replaceStringsDurably(updates, fields.keys - updates.keys) &&
                fields.all { (k, v) -> preferences.getString(k) == v }
        } catch (_: Exception) {
            false
        }
        if (!success) {
            failedWrites += key
            error("Could not save the transaction status")
        }
    }

    @Synchronized
    private fun retainedNonce(key: String, hash: String): BigInteger? {
        if (hash !in read(key).values) return null
        val nonceKey = "$key.nonce.$hash"
        val metadata = preferences.getString(nonceKey) ?: return null
        val nonce = metadata.substringBefore(' ').toBigIntegerOrNull() ?: return null
        return nonce.takeIf { it.signum() >= 0 && it < EXHAUSTED_NONCE && metadata == "$it " + scopeHash("$nonceKey $it") }
    }

    /** Another draft for the same transfer must check this hash before signing. */
    @Synchronized
    fun pending(transfer: Transfer): String? = read(transfer.scope())[transfer.intent()]

    /** Status checks stay accessible from the asset even if the original balance is now spent. */
    @Synchronized
    fun hashes(chainId: String, sender: String, assetId: String): List<String> =
        read(key(chainId, sender, assetId)).values.toList()

    /** Atomically test, sign and retain the hash before handing the transaction to the node. */
    internal fun submit(transfer: Transfer, node: Web3j, nonce: BigInteger, sign: () -> String): String {
        require(nonce.signum() >= 0 && nonce < EXHAUSTED_NONCE)
        val key = transfer.scope()
        val intent = transfer.intent()
        val (signed, hash) = synchronized(this) {
            val prior = read(key)
            prior[intent]?.let { throw EvmBroadcastUnknown(it) }
            val bytes = sign()
            val hash = Hash.sha3(bytes)
            persist(key, prior + (intent to hash), hash, nonce)
            bytes to hash
        }
        val result = try {
            node.broadcastEvmTransaction(transfer.chainAsset.chainId, signed)
        } catch (refusal: EthereumRequestError) {
            release(key, hash)
            throw refusal
        }
        // A cleanup failure cannot turn a known acceptance into an invitation to send again.
        runCatching { release(key, hash) }
        return result
    }

    @Synchronized
    private fun release(key: String, hash: String) {
        val records = read(key)
        if (hash in records.values) persist(key, records.filterValues { it != hash }, hash, null)
    }

    /** Read only. Never use a missing lookup, nonce advance or timeout as proof of non-execution. */
    suspend fun checkStatus(chainId: String, sender: String, assetId: String, hash: String): Status = withContext(Dispatchers.IO) {
        require(EVM_HASH.matches(hash))
        val key = key(chainId, sender, assetId)
        val status = try {
            val web3 = pool.awaitTransactionNode(chainId)?.first ?: return@withContext Status.Unknown
            val network = chainId.toBigInteger()
            if (Numeric.decodeQuantity(web3.ethChainId().send().resultOrThrow()) != network) return@withContext Status.Unknown
            val receipt = web3.ethGetTransactionReceipt(hash).send().resultOrThrow()
            val outcome = if (receipt != null) {
                if (!web3.isCanonicalReceipt(receipt, sender, hash)) return@withContext Status.Unknown
                when (receipt.status) {
                    "0x1" -> Status.Confirmed
                    "0x0" -> Status.Failed
                    else -> return@withContext Status.Unknown
                }
            } else {
                val tx = web3.ethGetTransactionByHash(hash).send().resultOrThrow()
                if (tx != null) return@withContext if (hash.equals(tx.hash, true)) Status.Pending else Status.Unknown
                val nonce = retainedNonce(key, hash) ?: return@withContext Status.Unknown
                if (withTimeoutOrNull(20_000L) { web3.hasFinalizedReplacement(sender, nonce, hash) } != true) {
                    return@withContext Status.Unknown
                }
                Status.Replaced
            }
            if (Numeric.decodeQuantity(web3.ethChainId().send().resultOrThrow()) != network) return@withContext Status.Unknown
            currentCoroutineContext().ensureActive()
            outcome
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withContext Status.Unknown
        }
        operations.getOperation(hash)?.takeIf {
            it.chainId == chainId && it.chainAssetId.equals(assetId, true) && it.address.equals(sender, true) &&
                it.source == OperationLocal.Source.APP && it.status == OperationLocal.Status.PENDING
        }?.let { row ->
            operations.insert(row.copy(status = if (status == Status.Confirmed) OperationLocal.Status.COMPLETED else OperationLocal.Status.FAILED))
        }
        release(key, hash)
        status
    }

    private companion object {
        // EIP-2681 allows this account nonce, but a transaction may not consume it.
        val EXHAUSTED_NONCE: BigInteger = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE
        val RECORD = Regex("[0-9a-f]{64} 0x[0-9a-f]{64}")
    }
}
