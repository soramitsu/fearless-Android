package jp.co.soramitsu.polkaswap.impl.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.mockk
import java.math.BigInteger
import jp.co.soramitsu.common.data.storage.PreferencesImpl
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.core.rpc.RpcCalls
import jp.co.soramitsu.polkaswap.api.domain.SwapScope
import jp.co.soramitsu.runtime.multiNetwork.chain.model.soraMainChainId
import jp.co.soramitsu.testshared.submission.PassThroughSubmissionGate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SwapStorageTest {
    @Test fun freshPreferencesAndJournalSeeAnInterruptedSwapBeforeAnotherAttemptCanStart() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "synthetic_swap_recovery"
        val store = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val sender = SwapScope(7, soraMainChainId, "77".repeat(32))
        val finality = mockk<FinalizedExtrinsicReader> {
            coEvery { anchor(soraMainChainId) } returns FinalizedExtrinsicReader.Anchor(
                "0x" + soraMainChainId, BigInteger.ONE, "0x" + "aa".repeat(32)
            )
        }
        val journal = SwapSubmissions(mockk(), mockk(), PreferencesImpl(store), finality, PassThroughSubmissionGate)
        val guard = object : MutationExecutionGuard {
            override fun <T> runIfAuthorized(intentSha256: String, operation: () -> T) = operation()
        }
        val previous = runCatching {
            journal.submit(sender) {
                it.validity(ExtrinsicValidity(BigInteger.TWO, 64))
                it.guard("0x020304", "test", guard).runSubmissionIfAuthorized("test") {
                    assertEquals(1, store.all.size)
                }
                it.finished()
                error("socket response lost")
            }
        }.exceptionOrNull() as PreviousSwap

        val restored = SwapSubmissions(
            mockk(), mockk(), PreferencesImpl(context.getSharedPreferences(name, Context.MODE_PRIVATE)), mockk<RpcCalls>(), PassThroughSubmissionGate
        )
        assertEquals(previous.receipt, restored.pending(sender))
        assertTrue(runCatching { restored.submit(sender) { error("unexpected retry") } }.exceptionOrNull() is PreviousSwap)
    }
}
