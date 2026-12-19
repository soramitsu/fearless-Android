package jp.co.soramitsu.polkaswap.impl.presentation

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import jp.co.soramitsu.polkaswap.api.domain.SwapScope
import jp.co.soramitsu.polkaswap.impl.data.SwapOutcome
import jp.co.soramitsu.polkaswap.impl.data.SwapReceipt
import jp.co.soramitsu.polkaswap.impl.data.SwapSubmissions
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraMainChainId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SwapRecoveryTest {
    private val journal = mockk<SwapSubmissions>()
    private val sender = SwapScope(42, soraMainChainId, "45".repeat(32))
    private val receipt = SwapReceipt(sender, "id", "0x" + "ab".repeat(32), SwapOutcome.UNKNOWN)

    @Test fun anUnavailableStatusNeverEnablesAReplacementOrDismissal() = runTest {
        val controller = SwapRecovery(journal, this, { sender }) { error("not settled") }
        coEvery { journal.pending(sender) } throws IOException("offline")
        controller.refresh()
        runCurrent()
        assertTrue(controller.state.value.unavailable)
        assertTrue(controller.state.value.blocksSwap)
        coEvery { journal.pending(sender) } returns receipt
        controller.onAction()
        runCurrent()
        assertEquals(receipt, controller.state.value.receipt)
        coEvery { journal.checkStatus(receipt) } throws IOException("unavailable")
        controller.onAction()
        runCurrent()
        assertTrue(controller.state.value.unavailable)
        assertEquals(receipt, controller.state.value.receipt)
        coVerify(exactly = 0) { journal.dismiss(any()) }
    }

    @Test fun stalledOrCancelledLookupsKeepTheHashAndPermitAnotherReadOnlyCheck() = runTest {
        val controller = SwapRecovery(journal, this, { sender }) { error("not settled") }
        controller.show(receipt)
        coEvery { journal.checkStatus(receipt) } coAnswers { awaitCancellation() }
        controller.onAction()
        advanceUntilIdle()
        assertEquals(SwapRecovery.State(receipt, unavailable = true), controller.state.value)
        coEvery { journal.checkStatus(receipt) } throws CancellationException("node disconnected")
        controller.onAction()
        advanceUntilIdle()
        assertEquals(SwapRecovery.State(receipt, unavailable = true), controller.state.value)
        coEvery { journal.checkStatus(receipt) } returns receipt
        controller.onAction()
        advanceUntilIdle()
        assertEquals(SwapRecovery.State(receipt, checked = true), controller.state.value)
        coVerify(exactly = 3) { journal.checkStatus(receipt) }
        coVerify(exactly = 0) { journal.dismiss(any()) }
    }

    @Test fun retryingAnInclusionReadsDispatchAndNeverDismissesItAutomatically() = runTest {
        val controller = SwapRecovery(journal, this, { sender }) { error("unexpected dismissal") }
        val included = receipt.copy(outcome = SwapOutcome.INCLUDED)
        val failed = receipt.copy(outcome = SwapOutcome.DISPATCH_FAILED)
        controller.show(included)
        coEvery { journal.checkStatus(included) } returns failed
        controller.checkStatus()
        runCurrent()
        assertEquals(failed, controller.state.value.receipt)
        assertTrue(controller.state.value.blocksSwap)
        coVerify(exactly = 0) { journal.dismiss(any()) }
    }

    @Test fun simultaneousChecksAreCoalescedAndOnlyExplicitDoneClearsTheResult() = runTest {
        var closed = 0
        val controller = SwapRecovery(journal, this, { sender }) { closed++ }
        val answer = CompletableDeferred<SwapReceipt>()
        coEvery { journal.checkStatus(receipt) } coAnswers { answer.await() }
        controller.show(receipt)
        controller.onAction()
        controller.onAction()
        runCurrent()
        coVerify(exactly = 1) { journal.checkStatus(receipt) }
        assertTrue(controller.state.value.busy)
        val result = receipt.copy(outcome = SwapOutcome.EXPIRED)
        answer.complete(result)
        runCurrent()
        assertTrue(controller.state.value.blocksSwap)
        assertEquals(0, closed)
        coEvery { journal.dismiss(result) } returns Unit
        controller.onAction()
        runCurrent()
        assertEquals(1, closed)
        assertFalse(controller.state.value.blocksSwap)
    }
}
