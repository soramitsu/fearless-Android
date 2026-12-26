package jp.co.soramitsu.wallet.impl.presentation.send

import java.math.BigInteger
import javax.inject.Inject
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.NoPriorSendToCancel
import jp.co.soramitsu.common.submission.PriorSendCancelled
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.priorUnverifiedMessage
import jp.co.soramitsu.common.submission.priorWentThroughMessage
import jp.co.soramitsu.core.utils.amountFromPlanks
import jp.co.soramitsu.core.utils.utilityAsset
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRequestError
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmBroadcastUnknown
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmFeeChanged
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmSendCanceller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The "Cancel earlier payment" action of a send screen that refused a send because an earlier EVM payment of the same
 * sender on that network is unresolved ([PriorSendUnresolved]). The user first confirms a dialog saying the cancel
 * costs a network fee, with the most it can pay, and works only if the earlier payment has not gone through; then the
 * cancel is signed with the key of the reviewed wallet ([EvmSendCanceller]). Only that sender and network are
 * cancelled: no hash or call comes from outside. Every outcome is a fixed text; nothing raw is shown or logged.
 */
class EvmCancelPrompt @Inject constructor(
    private val canceller: EvmSendCanceller,
    private val resources: ResourceManager
) {
    /** One dialog of the flow. [onPositive] runs on the positive button; the negative button only closes it. */
    data class Dialog(
        val title: String?,
        val message: String,
        val positive: String,
        val negative: String? = null,
        val onPositive: () -> Unit = {}
    )

    /** The account whose earlier send is cancelled: its network, the wallet the screen reviewed and its address there. */
    data class Account(val chain: Chain, val walletId: Long, val sender: String)

    /** The refusal a send screen shows for [PriorSendUnresolved] on an EVM network, with the cancel action. */
    fun refusal(scope: CoroutineScope, account: Account, show: (Dialog) -> Unit) = Dialog(
        title = resources.getString(R.string.common_error_general_title),
        message = resources.getString(R.string.send_prior_unresolved),
        positive = resources.getString(R.string.send_prior_cancel_action),
        negative = resources.getString(R.string.common_close),
        onPositive = { confirm(scope, account, show) }
    )

    /** Asks the network what the cancel would pay at most, then for the user's confirmation of that. */
    private fun confirm(scope: CoroutineScope, account: Account, show: (Dialog) -> Unit) {
        scope.launch {
            val (fee, text) = try {
                val fee = canceller.quote(account.chain, account.sender)
                fee to feeText(account.chain, fee)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                show(outcome(failure))
                return@launch
            }
            show(
                Dialog(
                    title = resources.getString(R.string.send_prior_cancel_title),
                    message = resources.getString(R.string.send_prior_cancel_confirm, text),
                    positive = resources.getString(R.string.send_prior_cancel_button),
                    negative = resources.getString(R.string.common_close),
                    onPositive = { cancel(scope, account, fee, show) }
                )
            )
        }
    }

    /** Signs and sends the cancel, paying at most the [approved] fee the user confirmed. */
    private fun cancel(scope: CoroutineScope, account: Account, approved: BigInteger, show: (Dialog) -> Unit) {
        scope.launch {
            val failure = try {
                canceller.cancel(account.chain, account.walletId, account.sender, approved)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure
            }
            show(outcome(failure))
        }
    }

    /** The exact most the cancel pays, never rounded down to a smaller amount than the user approves. */
    private fun feeText(chain: Chain, fee: BigInteger): String {
        val utility = checkNotNull(chain.utilityAsset)
        return utility.amountFromPlanks(fee).stripTrailingZeros().toPlainString() + " " + utility.symbol.uppercase()
    }

    /** The fixed text of each outcome: sent, or why nothing was (or may have been) sent. */
    fun outcome(failure: Throwable?): Dialog {
        val message = when (failure) {
            null -> resources.getString(R.string.send_prior_cancel_sent)
            is PriorSendWentThrough -> resources.priorWentThroughMessage(failure.transactionHash)
            is PriorSendUnverified -> resources.priorUnverifiedMessage(failure.transactionHash)
            is PriorSendCancelled -> resources.getString(R.string.send_prior_cancelled)
            is NoPriorSendToCancel -> resources.getString(R.string.send_prior_cancel_nothing)
            is EvmFeeChanged -> resources.getString(R.string.signing_estimate_expired)
            is EvmBroadcastUnknown -> resources.getString(R.string.send_prior_cancel_unknown)
            is EthereumRequestError -> resources.getString(R.string.send_prior_cancel_refused)
            else -> resources.getString(R.string.send_recovery_unavailable)
        }
        return Dialog(title = null, message = message, positive = resources.getString(R.string.common_ok))
    }
}
