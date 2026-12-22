package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinPaymentState
import jp.co.soramitsu.common.data.network.bitcoin.paymentState
import jp.co.soramitsu.common.data.network.bitcoin.signedInputs
import jp.co.soramitsu.common.data.network.send.PendingWalletSend
import jp.co.soramitsu.common.data.network.send.WalletSendAccount
import jp.co.soramitsu.common.data.network.send.WalletSendJournal
import jp.co.soramitsu.common.data.network.solana.SolanaBroadcastOptions
import jp.co.soramitsu.common.data.network.solana.SolanaRpcClient
import jp.co.soramitsu.common.data.network.solana.SolanaSignatureOutcome
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.data.storage.WalletSelectionEpoch
import jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess
import jp.co.soramitsu.common.submission.ShownSubmissions
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.coredb.model.OperationLocal
import jp.co.soramitsu.runtime.ext.isUniversalWalletBitcoin
import jp.co.soramitsu.runtime.ext.universalWalletSolanaIndexerNetwork
import jp.co.soramitsu.runtime.ext.isUniversalWalletSolana
import jp.co.soramitsu.runtime.ext.universalWalletBitcoinIndexerNetwork
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.domain.SendPausePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import javax.inject.Inject
import javax.inject.Singleton

/** Read-only status checks and explicit same-byte retry for a payment retained before process loss. */
@Singleton
class NativeSendRecovery @Inject constructor(
    private val accounts: AccountRepository,
    private val registry: ChainRegistry,
    private val bitcoin: BitcoinIndexerClient,
    private val solana: SolanaRpcClient,
    preferences: Preferences,
    private val operations: OperationDao,
    private val pausePolicy: SendPausePolicy
) {
    private val journal = WalletSendJournal(preferences)

    /**
     * Reads only local public metadata. The UI must retain this wallet/version-bound handle. A pending payment that
     * another wallet sent from the same account holds this wallet's payments too, so it is shown here as well.
     */
    suspend fun peek(chainId: String, expectedWallet: Long): NativeSendRecoverySnapshot? {
        val epoch = WalletSelectionEpoch.snapshot()
        val chain = registry.getChain(chainId)
        if (!chain.isUniversalWalletBitcoin() && !chain.isUniversalWalletSolana()) return null
        val wallet = accounts.getSelectedMetaAccount()
        if (wallet.id != expectedWallet) fail()
        val sender = wallet.address(chain) ?: fail()
        val scope = scope(wallet.id, chainId)
        val own = journal.read(scope)
        val payment = own?.takeIf { it.state == PendingWalletSend.State.Pending }
            ?: journal.elsewhere(scope, WalletSendAccount(chainId, sender)).firstOrNull { it.state == PendingWalletSend.State.Pending }
            ?: own ?: return null
        requireKind(chain, payment.kind)
        return NativeSendRecoverySnapshot(wallet.id, chainId, sender, epoch, payment.transactionId, payment.state, reviewed = payment.reviewed, feeUnits = payment.feeUnits,
            accountRentUnits = payment.accountRentUnits, kind = payment.kind, solanaNetwork = payment.solanaNetwork,
            currentSolanaGenesisHash = chain.universalWalletSolanaIndexerNetwork()?.genesisHash).also { requireCurrent(it, chain, false) }
    }

    /** Queries chain history first; retry may resubmit only the exact retained, still-valid bytes. */
    suspend fun refresh(expected: NativeSendRecoverySnapshot, retry: Boolean): NativeSendRecoverySnapshot {
        val chain = registry.getChain(expected.chainId)
        return journal.withAccountLock(scope(expected.walletId, expected.chainId), WalletSendAccount(expected.chainId, expected.sender)) {
            requireCurrent(expected, chain)
            ShownSubmissions.settleShown()
            var payment = retained(expected)
            requireKind(chain, payment.kind)
            requirePayment(expected, payment)
            val rpc = if (payment.kind == PendingWalletSend.Kind.Solana) {
                solana.withGenesisHash(requireNotNull(payment.solanaNetwork).executionGenesisHash)
                    .withEndpoints(NativeSendRpcEndpoints.resolve(chain))
            } else null
            // Whether the payment ended without landing in view, and if so whether its expiry still showed nothing was sent.
            var released: Boolean? = null
            // A host proved that the payment can never land, which alone does not release it yet.
            var provenExpired = false
            suspend fun settleObserved() {
                if (payment.state != PendingWalletSend.State.Pending) return
                requireCurrent(expected, chain)
                var expiredUnseen = false
                var replaced = false
                var corroborated = false
                // What the services said when no service that answered had the Bitcoin payment: whether every one did.
                var unlisted: Boolean? = null
                val observed = safely {
                    when (payment.kind) {
                        PendingWalletSend.Kind.Bitcoin -> when (bitcoin.paymentState(payment.transactionId, signedInputs(payment.signedPayload),
                            requireNotNull(chain.universalWalletBitcoinIndexerNetwork()), bitcoinUrl(chain))) {
                            BitcoinPaymentState.CONFIRMED -> PendingWalletSend.State.Confirmed
                            BitcoinPaymentState.UNDECIDED -> null
                            BitcoinPaymentState.REPLACED -> null.also { replaced = true }
                            BitcoinPaymentState.UNLISTED -> null.also { unlisted = true }
                            BitcoinPaymentState.UNLISTED_IN_PART -> null.also { unlisted = false }
                        }
                        PendingWalletSend.Kind.Solana -> when (val outcome = requireNotNull(rpc).signatureOutcome(payment.transactionId,
                            requireNotNull(payment.lastValidBlockHeight))) {
                            is SolanaSignatureOutcome.Seen -> outcome.status.takeIf { it.isConfirmed }
                                ?.let { if (it.errorJson == null) PendingWalletSend.State.Confirmed else PendingWalletSend.State.Failed }
                            is SolanaSignatureOutcome.Expired -> null.also { expiredUnseen = true; corroborated = outcome.corroborated }
                            SolanaSignatureOutcome.Unknown -> null
                        }
                    }
                }
                requireCurrent(expected, chain)
                if (observed != null) payment = journal.settle(payment, observed)
                else if (expiredUnseen || replaced) {
                    // Final past its blockhash height with no trace: it can't land any more. Until a second host proves
                    // it, or none can any longer, the payment stays pending. One whose coins a confirmed transaction
                    // spent never can. A release closes the row first.
                    val decision = if (replaced) ExpiryDecision.RELEASE_EXPIRED
                        else decideExpiry(payment.expiryVerifiable(System.currentTimeMillis()), corroborated)
                    provenExpired = true
                    if (decision == ExpiryDecision.KEEP_PENDING) return
                    val verified = decision == ExpiryDecision.RELEASE_EXPIRED
                    closeHistoryRow(chain, expected, payment.transactionId,
                        if (verified) OperationLocal.Status.FAILED else OperationLocal.Status.UNKNOWN)
                    val ended = payment
                    // One that could not be verified may have landed, so its record goes only once the user saw that.
                    if (verified) journal.discard(ended) else ShownSubmissions.whenOutcomeShown(ended.transactionId) { journal.discard(ended) }
                    released = verified
                } else unlisted?.let { everyService ->
                    val ended = payment
                    val offeredAt = journal.lastOffered(ended)
                    if (!maySendBesideUnlisted(System.currentTimeMillis(), offeredAt, everyService)) return
                    // It can still land. Once the user saw that nobody has it, it holds nothing and the next payment excludes it.
                    closeHistoryRow(chain, expected, ended.transactionId, OperationLocal.Status.UNKNOWN)
                    ShownSubmissions.whenOutcomeShown(ended.transactionId) {
                        journal.drop(ended, WalletSendAccount(expected.chainId, expected.sender), offeredAt)
                    }
                    released = false
                }
            }
            fun releasedSnapshot(verified: Boolean) = expected.copy(expired = true, notSent = verified, unverified = !verified)
            settleObserved()
            released?.let { return@withAccountLock releasedSnapshot(it) }
            val expired = provenExpired || rpc != null && payment.state == PendingWalletSend.State.Pending &&
                safely { rpc.blockHeight() > requireNotNull(payment.lastValidBlockHeight) } == true
            requireCurrent(expected, chain)
            if (retry && payment.state == PendingWalletSend.State.Pending) {
                WalletViewOnlyAccess.requireSigningAccess()
                if (pausePolicy.isPaused(chain)) throw pausePolicy.pausedError(chain)
                requireCurrent(expected, chain)
                currentCoroutineContext().ensureActive()
                if (!expired) safely {
                    when (payment.kind) {
                        // The time of the last offer is written down first: how long nobody has had the payment counts from it.
                        PendingWalletSend.Kind.Bitcoin -> require(journal.markOffered(payment, System.currentTimeMillis()) && bitcoin.broadcastTransaction(payment.signedPayload,
                            requireNotNull(chain.universalWalletBitcoinIndexerNetwork()), bitcoinUrl(chain)).trim().lowercase() == payment.transactionId)
                        PendingWalletSend.Kind.Solana -> {
                            // Height/provider failure cannot authorize retry, nor a fresh blockhash/signature.
                            if (requireNotNull(rpc).blockHeight() <= requireNotNull(payment.lastValidBlockHeight)) {
                                requireCurrent(expected, chain)
                                WalletViewOnlyAccess.requireSigningAccess()
                                if (pausePolicy.isPaused(chain)) throw pausePolicy.pausedError(chain)
                                require(rpc.sendRawTransaction(payment.signedPayload, SolanaBroadcastOptions(maxRetries = 3)) == payment.transactionId)
                            }
                        }
                    }
                }
                settleObserved()
            }
            requireCurrent(expected, chain)
            released?.let { return@withAccountLock releasedSnapshot(it) }
            if (payment.state != PendingWalletSend.State.Pending) {
                val status = if (payment.state == PendingWalletSend.State.Confirmed) OperationLocal.Status.COMPLETED else OperationLocal.Status.FAILED
                closeHistoryRow(chain, expected, payment.transactionId, status)
            }
            if (payment.state == PendingWalletSend.State.Confirmed) {
                // Until the user saw it here, the account's next payment reports it.
                val confirmed = payment
                ShownSubmissions.whenOutcomeShown(confirmed.transactionId) { journal.markTold(confirmed) }
            }
            expected.copy(state = payment.state, expired = expired || provenExpired)
        }
    }

    /** The payment the handle was opened for: this wallet's own, or another wallet's from the same account. */
    private fun retained(expected: NativeSendRecoverySnapshot): PendingWalletSend {
        val scope = scope(expected.walletId, expected.chainId)
        return journal.read(scope)?.takeIf { it.transactionId == expected.transactionId }
            ?: journal.elsewhere(scope, WalletSendAccount(expected.chainId, expected.sender))
                .firstOrNull { it.transactionId == expected.transactionId } ?: fail()
    }

    private suspend fun closeHistoryRow(chain: Chain, expected: NativeSendRecoverySnapshot, transactionId: String, status: OperationLocal.Status) {
        operations.getOperation(transactionId)?.takeIf {
            it.chainId == chain.id && it.address == expected.sender && it.source == OperationLocal.Source.APP
        }?.let { requireCurrent(expected, chain); operations.insert(it.copy(status = status)) }
    }

    /**
     * Validates local ownership again before a UI action opens an explorer for the retained network. A payment shown
     * as unverified has no record left; its snapshot still names the network the user is asked to check.
     */
    suspend fun explorerChain(expected: NativeSendRecoverySnapshot): Chain {
        val chain = registry.getChain(expected.chainId)
        val latest = requireCurrent(expected, chain)
        val network = if (expected.unverified) {
            requireKind(chain, expected.kind)
            expected.solanaNetwork
        } else {
            val payment = retained(expected)
            requirePayment(expected, payment)
            requireKind(chain, payment.kind)
            payment.solanaNetwork
        }
        if (network?.let { it.registryGenesisHash != it.executionGenesisHash } == true) fail()
        return latest
    }

    private suspend fun requireCurrent(expected: NativeSendRecoverySnapshot, chain: Chain, requireNetwork: Boolean = true): Chain {
        val current = accounts.getSelectedMetaAccount()
        val latest = if (expected.kind == PendingWalletSend.Kind.Solana) registry.getChain(expected.chainId) else chain
        if (!WalletSelectionEpoch.isCurrent(expected.selectionEpoch) || current.id != expected.walletId || current.address(latest) != expected.sender) fail()
        if (expected.kind == PendingWalletSend.Kind.Solana && requireNetwork &&
            (expected.solanaNetwork == null || latest.id != expected.chainId ||
                latest.universalWalletSolanaIndexerNetwork()?.genesisHash != expected.solanaNetwork.registryGenesisHash)) fail()
        return latest
    }

    private fun requirePayment(expected: NativeSendRecoverySnapshot, payment: PendingWalletSend) {
        if (payment.transactionId != expected.transactionId || payment.kind != expected.kind || payment.solanaNetwork != expected.solanaNetwork) fail()
    }

    private fun requireKind(chain: Chain, kind: PendingWalletSend.Kind) {
        val matches = when (kind) {
            PendingWalletSend.Kind.Bitcoin -> chain.isUniversalWalletBitcoin()
            PendingWalletSend.Kind.Solana -> chain.isUniversalWalletSolana()
        }
        if (!matches) fail()
    }

    private fun bitcoinUrl(chain: Chain): String? = chain.externalApi?.history?.takeIf { it.type == Chain.ExternalApi.Section.Type.BITCOIN }?.url
    private fun scope(walletId: Long, chainId: String) = "$walletId:${chainId.length}:$chainId"
    private fun fail(): Nothing = throw NativeSendException(NativeSendException.Code.WALLET_CHANGED)
    private suspend fun <T> safely(block: suspend () -> T): T? = try { block() } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
}
