package jp.co.soramitsu.walletconnect.impl.presentation.summary

import co.jp.soramitsu.feature_walletconnect_impl.R
import co.jp.soramitsu.walletconnect.domain.WalletConnectEvmReview
import co.jp.soramitsu.walletconnect.domain.WalletConnectInteractor
import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import jp.co.soramitsu.common.compose.component.SigningSummaryViewState
import jp.co.soramitsu.common.data.network.config.ProductFeatureToggleStore
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.ShownSubmissions
import jp.co.soramitsu.core.extrinsic.SigningRuntimeSource
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.walletconnect.impl.presentation.PreparedEvmTransaction
import jp.co.soramitsu.walletconnect.impl.presentation.WalletConnectRequestRejectedException
import jp.co.soramitsu.walletconnect.impl.presentation.chainRegistryRuntimeSource
import jp.co.soramitsu.walletconnect.impl.presentation.pausesDappSigning
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

/** The view and the transaction it describes are published together. */
internal class WalletConnectApproval(
    val summary: SigningSummaryViewState,
    val evmReview: WalletConnectEvmReview? = null,
    val canRefreshFee: Boolean = false
)

/** What a WalletConnect request asks the user to sign, for the approval screens. */
class WalletConnectRequestSummaries internal constructor(
    private val decoder: WalletConnectRequestDecoder,
    private val presenter: WalletConnectSummaryPresenter,
    private val featureToggles: ProductFeatureToggleStore
) {

    @Inject
    constructor(
        chainRegistry: ChainRegistry,
        resourceManager: ResourceManager,
        featureToggles: ProductFeatureToggleStore,
        signingRuntimeSource: SigningRuntimeSource
    ) : this(
        // The signer reads the same runtime. A chain that is not connected has none yet: its calls are then
        // shown as raw data and signing waits until the runtime is loaded.
        WalletConnectRequestDecoder(
            chainsOf = { chainRegistry.getChains() },
            runtimeOf = chainRegistryRuntimeSource(chainRegistry),
            signingRuntimeOf = { chain, version -> signingRuntimeSource.signingRuntime(chain, version) }
        ),
        WalletConnectSummaryPresenter(resourceManager),
        featureToggles
    )

    /** Only the actual approval screen prepares fees. A request list never sends dApp calldata to a node. */
    // Each early return is one refusal shown to the user before any fee is prepared.
    @Suppress("ReturnCount")
    internal suspend fun evmApproval(
        chain: Chain,
        request: WalletConnectRequest,
        interactor: WalletConnectInteractor,
        resources: ResourceManager
    ): WalletConnectApproval {
        val decoded = decoder.summary(chain, request)
        val paused = featureToggles.pausesDappSigning(request.request.method)
        if (paused || decoded is WalletConnectRequestSummary.UnsupportedEvmFormat) {
            return WalletConnectApproval(presenter.present(chain, decoded, paused))
        }
        if (decoded !is WalletConnectRequestSummary.EvmTransaction) {
            return refused(resources.getString(R.string.signing_refused_format))
        }
        val reviewed = try {
            interactor.prepareEvmTransaction(chain, request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: WalletConnectRequestRejectedException) {
            return refused(resources.getString(R.string.signing_refused_format))
        } catch (_: Exception) {
            return refused(resources.getString(R.string.fee_calculation_error), canRefreshFee = true)
        }
        if (reviewed is PreparedEvmTransaction) {
            retainedApproval(reviewed, resources)?.let { return it }
        }
        val complete = decoded.copy(
            gasLimit = reviewed.gasLimit,
            gasPrice = reviewed.gasPrice,
            maxFeePerGas = reviewed.maxFeePerGas,
            maxPriorityFeePerGas = reviewed.maxPriorityFeePerGas
        )
        return WalletConnectApproval(presenter.present(chain, complete), reviewed)
    }

    internal fun retainedApproval(review: PreparedEvmTransaction, resources: ResourceManager): WalletConnectApproval? {
        val reply = review.replyHash
        val hash = reply ?: review.recovery?.hash ?: return null
        val title = if (reply != null) R.string.common_transaction_submitted else R.string.signing_check_transaction
        val message = if (reply != null) {
            ShownSubmissions.message(hash, resources.getString(R.string.signing_response_pending, hash))
        } else {
            resources.getString(R.string.signing_transaction_unconfirmed, hash)
        }
        val summary = SigningSummaryViewState(
            headline = resources.getString(title),
            sections = emptyList(),
            warnings = listOf(message),
            showsRawData = true
        )
        return WalletConnectApproval(summary, review)
    }

    internal fun expiredFee(resources: ResourceManager): WalletConnectApproval =
        refused(resources.getString(R.string.signing_estimate_expired), canRefreshFee = true)

    private fun refused(reason: String, canRefreshFee: Boolean = false) = WalletConnectApproval(
        SigningSummaryViewState(reason, emptyList(), listOf(reason), showsRawData = true, blocksSigning = true),
        canRefreshFee = canRefreshFee
    )

    suspend fun summary(chain: Chain, request: WalletConnectRequest): SigningSummaryViewState = presenter.present(
            chain = chain,
            summary = decoder.summary(chain, request),
            paused = featureToggles.pausesDappSigning(request.request.method)
        )
}
