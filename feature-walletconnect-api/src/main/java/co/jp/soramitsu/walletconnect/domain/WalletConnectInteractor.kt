package co.jp.soramitsu.walletconnect.domain

import co.jp.soramitsu.walletconnect.model.WalletConnectProposal
import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import co.jp.soramitsu.walletconnect.model.WalletConnectSession
import co.jp.soramitsu.walletconnect.model.WalletConnectVerifyContext
import jp.co.soramitsu.core.models.ChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import java.math.BigInteger

/** Fees on the exact transaction that was prepared for the approval screen. */
interface WalletConnectEvmReview {
    /** A restored status check can have no fee quote. It must never authorize a new signature. */
    val gasLimit: BigInteger?
    val gasPrice: BigInteger?
    val maxFeePerGas: BigInteger?
    val maxPriorityFeePerGas: BigInteger?

    /** Null for a fixed dApp fee or a transaction already signed. */
    val remainingFeeMillis: Long?

    /** A previous submission has an uncertain outcome. No further submission is allowed. */
    val needsTransactionLookup: Boolean
}

@Suppress("ComplexInterface")
interface WalletConnectInteractor {

    suspend fun getChains(): List<Chain>

    suspend fun checkChainsSupported(proposal: WalletConnectProposal): Result<Boolean>

    suspend fun approveSession(
        proposal: WalletConnectProposal,
        selectedWalletIds: Set<Long>,
        selectedOptionalChainIds: Set<String>,
        onSuccess: () -> Unit = {},
        onError: (Throwable) -> Unit
    )

    fun rejectSession(
        proposal: WalletConnectProposal,
        onSuccess: () -> Unit = {},
        onError: (Throwable) -> Unit
    )

    fun silentRejectSession(
        proposal: WalletConnectProposal,
        onSuccess: () -> Unit = {},
        onError: (Throwable) -> Unit
    )

    /** Resolve a pending transaction with the approved public address only, before the user signs. */
    suspend fun prepareEvmTransaction(chain: Chain, request: WalletConnectRequest): WalletConnectEvmReview

    suspend fun handleSignAction(
        chain: Chain,
        topic: String,
        recentSession: WalletConnectRequest,
        onSignError: (Exception) -> Unit,
        onRequestSuccess: (operationHash: String?, chainId: ChainId?) -> Unit,
        onRequestError: (Throwable) -> Unit,
        evmReview: WalletConnectEvmReview? = null
    )

    fun rejectSessionRequest(
        sessionTopic: String,
        requestId: Long,
        onSuccess: () -> Unit = {},
        onError: (Throwable) -> Unit
    )

    fun getActiveSessionByTopic(topic: String): WalletConnectSession?

    fun getPendingListOfSessionRequests(topic: String): List<WalletConnectRequest>

    /** Where the dApp that sent request [requestId] runs, as WalletConnect Verify attested it. */
    fun getVerifyContext(topic: String, requestId: Long): WalletConnectVerifyContext?

    fun disconnectSession(
        topic: String,
        onSuccess: () -> Unit = {},
        onError: (Throwable) -> Unit
    )

    fun pair(
        pairingUri: String,
        onSuccess: () -> Unit = {},
        onError: (Throwable) -> Unit = {}
    )
}
