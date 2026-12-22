package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import javax.inject.Inject
import jp.co.soramitsu.common.submission.NoPriorSendToCancel
import jp.co.soramitsu.common.submission.PriorSendCancelled
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.extrinsic.keypair_provider.WalletBoundKeypairProvider
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.web3j.crypto.Credentials
import org.web3j.crypto.ECKeyPair
import org.web3j.crypto.Hash
import org.web3j.crypto.Keys
import org.web3j.crypto.RawTransaction
import org.web3j.protocol.Web3j
import org.web3j.protocol.Web3jService
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.utils.Numeric

/**
 * Cancels a sender's unresolved EVM send on a network ([EvmPendingSend]). A first broadcast that never reached a pool
 * leaves the nonce where it was and no receipt ever appears, so without a cancel the record would hold every other
 * send of that sender on that network for good. The cancel is a 0-value transaction from the sender to itself with
 * empty data, signed with the recorded nonce, so at most one of the payment's copies and the cancel is included; the
 * next send learns from the receipts which ([decideEvmSend]).
 *
 * It takes no hash or call from outside: only the record of that sender and network is cancelled, and only while one
 * of its transactions can still land ([decideEvmCancel]). It never logs.
 */
class EvmSendCanceller @Inject constructor(
    private val journal: EvmSendJournal,
    private val pool: EthereumConnectionPool,
    private val keypairProvider: KeypairProvider
) {
    /** The cancel as it would be signed now, and the most it can pay, in the network currency's smallest unit. */
    private class Plan(val record: EvmPendingSend, val node: Web3j, val transaction: RawTransaction, val maxFee: BigInteger)

    /**
     * The most the cancel of [sender]'s unresolved send on [chain] would pay now (its gas limit times its fee cap), for
     * the user to approve. Nothing is signed. Fails as [cancel] does before it signs.
     */
    suspend fun quote(chain: Chain, sender: String): BigInteger = withContext(Dispatchers.IO) { prepare(chain, sender).maxFee }

    /**
     * Signs the cancel with the key that [walletId] holds for [sender] and broadcasts it; returns its hash.
     *
     * Nothing is signed when it would pay more than [approvedMaxFee] ([EvmFeeChanged]), when nothing can be cancelled
     * ([NoPriorSendToCancel]), when the payment went through ([PriorSendWentThrough]), nothing tells whether it did
     * ([PriorSendUnverified]) or an earlier cancel was included ([PriorSendCancelled]), or when the network cannot be
     * asked, cannot estimate the cancel, or the record changed meanwhile ([PriorSendUnresolved]). The cancel joins the
     * record before any node sees it, in place of an earlier cancel, and stays there whatever the node answers
     * ([EvmBroadcastUnknown] when the answer is unknown), because the payment can still be included instead, except
     * after a definite refusal ([EthereumRequestError]) of a new cancel, which restores the earlier cancel. A refusal of
     * the recorded cancel's own bytes, signed again unchanged, keeps it.
     */
    suspend fun cancel(chain: Chain, walletId: Long, sender: String, approvedMaxFee: BigInteger): String = withContext(Dispatchers.IO) {
        val plan = prepare(chain, sender)
        if (plan.maxFee > approvedMaxFee) throw EvmFeeChanged()
        val signed = sign(chain, walletId, sender, plan.transaction)
        val hash = Hash.sha3(signed)
        journal.recordCancel(chain.id, sender, plan.record, hash)
        try {
            plan.node.broadcastEvmTransaction(chain.id, signed)
        } catch (refusal: EthereumRequestError) {
            // The recorded cancel signed again gives the same bytes, which may still be in another node's pool: it stays.
            // A failed cleanup keeps this cancel recorded too: the next send still asks the network first.
            if (hash.lowercase() != plan.record.cancel) runCatching { journal.dropCancel(chain.id, sender, hash, plan.record.cancel) }
            throw refusal
        }
    }

    private suspend fun prepare(chain: Chain, sender: String): Plan {
        require(chain.ecosystem == Ecosystem.Ethereum && ADDRESS.matches(sender)) { "Only an EVM account's send can be cancelled" }
        val (decision, record) = journal.openCancel(chain.id, sender)
        when (decision.action) {
            EvmCancelDecision.Action.CANCEL -> Unit
            EvmCancelDecision.Action.NOTHING_TO_CANCEL -> throw NoPriorSendToCancel()
            EvmCancelDecision.Action.ALREADY_SENT -> throw PriorSendWentThrough(requireNotNull(decision.hash))
            EvmCancelDecision.Action.CANCELLED -> throw PriorSendCancelled()
            EvmCancelDecision.Action.OUTCOME_UNKNOWN -> throw PriorSendUnverified(requireNotNull(decision.hash))
            EvmCancelDecision.Action.REFUSE -> throw PriorSendUnresolved()
        }
        val pending = requireNotNull(record)
        return try {
            val (node, service) = checkNotNull(pool.awaitTransactionNode(chain.id))
            check(Numeric.decodeQuantity(node.ethChainId().send().resultOrThrow()) == chain.id.toBigInteger())
            // A recorded transaction a node still has must be outbid, or the node keeps it and refuses the cancel.
            val known = pending.hashes.mapNotNull { node.feesOf(sender, pending.nonce, it) }
            val fees = evmCancelFees(known, node.currentFees(service))
            val gasLimit = evmCancelGasLimit(node.cancelGasEstimate(sender))
            val transaction = if (fees.tip != null) {
                RawTransaction.createTransaction(chain.id.toLong(), pending.nonce, gasLimit, sender, BigInteger.ZERO, "", fees.tip, fees.maxFee)
            } else {
                RawTransaction.createTransaction(pending.nonce, fees.maxFee, gasLimit, sender, BigInteger.ZERO, "")
            }
            Plan(pending, node, transaction, gasLimit * fees.maxFee)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Nothing is signed while the network cannot price or estimate the cancel; the record stays.
            throw PriorSendUnresolved()
        }
    }

    /** The key of the reviewed wallet signs, and only for [sender]. [Plan.transaction] is the only thing it signs. */
    private suspend fun sign(chain: Chain, walletId: Long, sender: String, transaction: RawTransaction): String {
        val provider = keypairProvider as? WalletBoundKeypairProvider ?: error("This signing provider is not bound to a wallet")
        val privateKey = provider.forWallet(walletId).getKeypairFor(chain, Numeric.hexStringToByteArray(sender)).privateKey
        try {
            check(Numeric.prependHexPrefix(Keys.getAddress(ECKeyPair.create(privateKey))).equals(sender, true)) {
                "The reviewed wallet does not sign for this account"
            }
            return signEvmTransfer(transaction, chain.id.toLong(), Credentials.create(ECKeyPair.create(privateKey))).toHexString(true)
        } finally {
            privateKey.fill(0)
        }
    }

    /**
     * The fees of the recorded transaction [hash] while the node still has it, null once it does not. An answer about
     * another transaction, or one without its fees, throws.
     */
    private fun Web3j.feesOf(sender: String, nonce: BigInteger, hash: String): EvmFees? {
        val known = ethGetTransactionByHash(hash).send().resultOrThrow() ?: return null
        check(hash.equals(known.hash, true) && sender.equals(known.from, true) && quantity(known.nonceRaw) == nonce)
        val price = known.gasPriceRaw?.let(::quantity)
        val cap = known.maxFeePerGas?.let(::quantity) ?: price
        val tip = known.maxPriorityFeePerGas?.let(::quantity) ?: price
        return EvmFees(checkNotNull(cap), checkNotNull(tip))
    }

    /** The node's current estimate, as a wallet send prices itself: base fee plus priority fee, or the gas price. */
    private fun Web3j.currentFees(service: Web3jService): EvmFees {
        val base = runCatching { quantity(ethGetBlockByNumber(DefaultBlockParameterName.LATEST, false).send().resultOrThrow().baseFeePerGas) }
            .getOrNull()
        val priority = runCatching { quantity(service.ethMaxPriorityFeePerGas().send().resultOrThrow()) }.getOrNull()
        if (base != null && priority != null) return EvmFees(base + priority, priority)
        return EvmFees(quantity(ethGasPrice().send().resultOrThrow()), null)
    }

    /** The node's gas estimate for the cancel itself: from and to the sender, 0 value, empty data. A refusal throws. */
    private fun Web3j.cancelGasEstimate(sender: String): BigInteger =
        quantity(ethEstimateGas(Transaction(sender, null, null, null, sender, BigInteger.ZERO, "0x")).send().resultOrThrow())

    private fun quantity(value: String?): BigInteger {
        check(value != null && QUANTITY.matches(value))
        return Numeric.decodeQuantity(value)
    }

    private companion object {
        val ADDRESS = Regex("0x[0-9a-fA-F]{40}")
        val QUANTITY = Regex("0x[0-9a-fA-F]{1,64}")
    }
}
