package jp.co.soramitsu.polkaswap.impl.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import jp.co.soramitsu.common.compose.component.AccentButton
import jp.co.soramitsu.common.compose.component.FullScreenLoading
import jp.co.soramitsu.common.compose.component.NavigationIconButton
import jp.co.soramitsu.common.compose.theme.customTypography
import jp.co.soramitsu.common.submission.OutcomeOnScreen
import jp.co.soramitsu.feature_polkaswap_impl.R
import jp.co.soramitsu.polkaswap.api.domain.SwapScope
import jp.co.soramitsu.polkaswap.impl.data.SwapOutcome
import jp.co.soramitsu.polkaswap.impl.data.SwapReceipt
import jp.co.soramitsu.polkaswap.impl.data.SwapSubmissions
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraTestChainId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Both swap screens can recover before a new quote or fee simulation is available. */
internal class SwapRecovery(
    private val submissions: SwapSubmissions,
    private val scope: CoroutineScope,
    private val selection: suspend () -> SwapScope,
    private val onDismissed: () -> Unit
) {
    data class State(
        val receipt: SwapReceipt? = null,
        val busy: Boolean = false,
        val unavailable: Boolean = false,
        val checked: Boolean = false
    ) {
        val blocksSwap: Boolean get() = receipt != null || busy || unavailable
    }

    val state = MutableStateFlow(State())

    fun refresh() = run { State(submissions.pending(selection())) }

    fun show(receipt: SwapReceipt) {
        state.value = State(receipt)
    }

    fun onAction() {
        val receipt = state.value.receipt
        when {
            receipt == null -> refresh()
            receipt.settled -> run {
                submissions.dismiss(receipt)
                onDismissed()
                State()
            }
            else -> checkStatus()
        }
    }

    fun checkStatus() {
        val receipt = state.value.receipt ?: return
        run {
            // A stalled node must leave Check status available. A local timeout settles nothing.
            val checked = withTimeout(90_000L) { submissions.checkStatus(receipt) }
            State(checked, checked = true)
        }
    }

    private fun run(action: suspend () -> State) {
        val current = state.value
        if (current.busy) return
        val loading = current.copy(busy = true)
        state.value = loading
        scope.launch {
            val result = try {
                action()
            } catch (_: CancellationException) {
                // Propagate a stopped screen, but allow another check after a cancelled request.
                currentCoroutineContext().ensureActive()
                current.copy(unavailable = true)
            } catch (_: Exception) {
                current.copy(unavailable = true)
            }
            state.compareAndSet(loading, result)
        }
    }
}

@Composable
internal fun SwapRecoveryContent(
    recovery: SwapRecovery,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    val state by recovery.state.collectAsState()
    if (!state.blocksSwap) {
        content()
        return
    }
    OutcomeOnScreen(state.receipt?.takeIf { it.settled && !state.busy }?.hash)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        NavigationIconButton(onNavigationClick = onBack)
        FullScreenLoading(isLoading = state.busy) {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                val receipt = state.receipt
                if (receipt != null) {
                    val network = if (receipt.scope.chainId == soraTestChainId) "SORA Testnet" else "SORA"
                    Text("Polkaswap · $network", style = MaterialTheme.customTypography.header4)
                    Text(stringResource(when (receipt.outcome) {
                        SwapOutcome.UNKNOWN -> R.string.swap_status_unknown
                        SwapOutcome.SUBMITTED -> R.string.swap_status_submitted
                        SwapOutcome.INCLUDED -> R.string.swap_status_included
                        SwapOutcome.DISPATCH_SUCCEEDED -> R.string.swap_status_succeeded
                        SwapOutcome.DISPATCH_FAILED -> R.string.swap_status_failed
                        SwapOutcome.EXPIRED -> R.string.swap_status_expired
                    }))
                    SelectionContainer { Text(receipt.hash) }
                }
                when {
                    state.unavailable -> Text(stringResource(R.string.swap_status_unavailable))
                    state.checked && receipt?.settled == false -> Text(stringResource(R.string.swap_status_pending))
                }
                if (receipt?.outcome == SwapOutcome.INCLUDED) {
                    AccentButton(
                        modifier = Modifier.fillMaxWidth(),
                        text = stringResource(R.string.signing_check_transaction),
                        onClick = recovery::checkStatus
                    )
                }
                val button = when {
                    receipt == null -> R.string.common_retry
                    receipt.settled -> R.string.common_done
                    else -> R.string.signing_check_transaction
                }
                AccentButton(modifier = Modifier.fillMaxWidth(), text = stringResource(button), onClick = recovery::onAction)
            }
        }
    }
}
