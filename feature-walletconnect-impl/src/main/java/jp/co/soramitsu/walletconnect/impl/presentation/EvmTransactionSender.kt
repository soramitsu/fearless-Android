package jp.co.soramitsu.walletconnect.impl.presentation

import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRequestError
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmSendJournal
import jp.co.soramitsu.wallet.impl.data.network.blockchain.PriorSendUnresolved
import jp.co.soramitsu.wallet.impl.data.network.blockchain.awaitTransactionNode
import jp.co.soramitsu.wallet.impl.data.network.blockchain.broadcastEvmTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.web3j.crypto.Hash

/** The node may have accepted these exact signed bytes. Only check their hash on a retry. */
internal typealias EvmBroadcastUnknown = jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmBroadcastUnknown

internal interface EvmTransactionSender {
    /** [beforeSend] runs after connecting. A pause can still veto a submission. */
    suspend fun send(transaction: SignedRequest.Transaction, beforeSend: () -> Unit = {}): String
}

internal class PoolEvmTransactionSender(
    private val connectionPool: EthereumConnectionPool,
    /** The wallet's per-sender EVM send gate; it holds every copy until the node answers for it. */
    private val gate: EvmSendJournal? = null
) : EvmTransactionSender {
    override suspend fun send(transaction: SignedRequest.Transaction, beforeSend: () -> Unit): String =
        withContext(Dispatchers.IO) {
            val chainId = transaction.chainId
            if (transaction.needsLookup && transaction.journalEntry != null) {
                // Follow the same read-only path whether the signed request survived in memory or
                // the preview was restored after a restart. A stale preview can never sign again.
                beforeSend()
                val hash = Hash.sha3(transaction.signedTransaction)
                val found = transaction.journalEntry.recover(hash) ?: throw EvmBroadcastUnknown(hash)
                settleGate(transaction, hash, accepted = true)
                beforeSend()
                return@withContext found
            }
            val node = queryNode { connectionPool.awaitTransactionNode(chainId) }
            if (node == null && transaction.needsLookup) throw EvmBroadcastUnknown(Hash.sha3(transaction.signedTransaction))
            val (web3, _) = checkNotNull(node) { "There is no connection established for chain with id = $chainId" }
            beforeSend()
            val lookupOnly = transaction.needsLookup
            val hash = Hash.sha3(transaction.signedTransaction)
            if (!lookupOnly && transaction.journalEntry != null) {
                transaction.journalEntry.reserve(hash, transaction.signedNonce)
                try {
                    // The durable write may have blocked while the user paused the wallet.
                    ensureActive()
                    beforeSend()
                } catch (veto: Exception) {
                    transaction.journalEntry.complete(hash, accepted = false)
                    throw veto
                }
            }
            val recorded = !lookupOnly && recordGate(transaction, hash)
            // Even cancellation in flight leaves a retry in lookup mode.
            transaction.needsLookup = true
            val result = try {
                web3.broadcastEvmTransaction(chainId, transaction.signedTransaction, lookupOnly)
            } catch (refused: EthereumRequestError) {
                transaction.journalEntry?.complete(hash, accepted = false)
                // One node's refusal says nothing of bytes that went out before: they may be in another node's pool.
                if (recorded) settleGate(transaction, hash, accepted = false)
                transaction.needsLookup = false
                throw refused
            }
            // A failed cleanup leaves the durable pending marker and must never invite a fresh send.
            runCatching { transaction.journalEntry?.complete(hash, accepted = true) }
            settleGate(transaction, hash, accepted = true)
            result
        }

    // Another send of the sender recorded meanwhile refuses this one before any byte leaves. False when nothing new was
    // recorded: no gate, or the same bytes recorded by an earlier broadcast.
    private fun recordGate(transaction: SignedRequest.Transaction, hash: String): Boolean {
        val ticket = transaction.gate ?: return false
        val journal = gate ?: return false
        return try {
            journal.record(transaction.chainId, ticket.sender, ticket.intent, requireNotNull(transaction.signedNonce), hash)
        } catch (refused: PriorSendUnresolved) {
            transaction.journalEntry?.complete(hash, accepted = false)
            throw EvmSendRefused().apply { initCause(refused) }
        } catch (failure: Exception) {
            transaction.journalEntry?.complete(hash, accepted = false)
            throw failure
        }
    }

    private fun settleGate(
        transaction: SignedRequest.Transaction,
        hash: String,
        accepted: Boolean
    ) {
        val ticket = transaction.gate ?: return
        // A failed cleanup keeps the record: the next send of the sender asks the node first.
        runCatching { gate?.settle(transaction.chainId, ticket.sender, hash, accepted) }
    }

    private inline fun <T> queryNode(query: () -> T): T? = try {
        query()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
