package jp.co.soramitsu.wallet.impl.presentation.send

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.math.BigInteger
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.NoPriorSendToCancel
import jp.co.soramitsu.common.submission.PriorSendCancelled
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRequestError
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmBroadcastUnknown
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmFeeChanged
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmSendCanceller
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EvmCancelPromptTest {
    private val canceller = mockk<EvmSendCanceller>()
    private val resources = mockk<ResourceManager>().also {
        every { it.getString(any()) } answers { "text-${firstArg<Int>()}" }
        every { it.getString(any(), *anyVararg()) } answers { "text-${firstArg<Int>()}:${(args[1] as Array<*>).joinToString()}" }
    }
    private val prompt = EvmCancelPrompt(canceller, resources)
    private val chain = WalletTestModels.chain(
        id = "1",
        ecosystem = Ecosystem.Ethereum,
        assets = listOf(WalletTestModels.asset(id = "eth", chainId = "1", precision = 18))
    )
    private val account = EvmCancelPrompt.Account(chain, WALLET, SENDER)
    private val shown = mutableListOf<EvmCancelPrompt.Dialog>()

    @Test
    fun theRefusalOffersTheCancelThenItsFeeThenSignsOnlyAfterTheUserConfirms() = runTest(UnconfinedTestDispatcher()) {
        coEvery { canceller.quote(chain, SENDER) } returns BigInteger("21000000000000")
        coEvery { canceller.cancel(chain, WALLET, SENDER, any()) } returns "0x" + "c".repeat(64)

        val refusal = prompt.refusal(this, account, shown::add)
        assertEquals(text(R.string.send_prior_unresolved), refusal.message)
        assertEquals(text(R.string.send_prior_cancel_action), refusal.positive)
        assertEquals(text(R.string.common_close), refusal.negative)
        coVerify(exactly = 0) { canceller.quote(any(), any()) }

        refusal.onPositive()
        val confirm = shown.single()
        // The most the cancel pays, exactly, in the network currency.
        assertEquals(text(R.string.send_prior_cancel_confirm) + ":0.000021 ETH", confirm.message)
        assertEquals(text(R.string.send_prior_cancel_button), confirm.positive)
        coVerify(exactly = 0) { canceller.cancel(any(), any(), any(), any()) }

        confirm.onPositive()
        coVerify(exactly = 1) { canceller.cancel(chain, WALLET, SENDER, BigInteger("21000000000000")) }
        assertEquals(text(R.string.send_prior_cancel_sent), shown.last().message)
        assertEquals(2, shown.size)
    }

    @Test
    fun aQuoteThatCannotBeMadeEndsTheFlowWithoutSigning() = runTest(UnconfinedTestDispatcher()) {
        coEvery { canceller.quote(chain, SENDER) } throws NoPriorSendToCancel()

        prompt.refusal(this, account, shown::add).onPositive()

        assertEquals(text(R.string.send_prior_cancel_nothing), shown.single().message)
        assertEquals(null, shown.single().negative)
        coVerify(exactly = 0) { canceller.cancel(any(), any(), any(), any()) }
    }

    @Test
    fun everyOutcomeIsAFixedTextThatNamesNothingRaw() {
        val hash = "0x" + "d".repeat(64)
        assertEquals(text(R.string.send_prior_cancel_sent), prompt.outcome(null).message)
        assertEquals(text(R.string.send_prior_went_through) + ":$hash", prompt.outcome(PriorSendWentThrough(hash)).message)
        assertTrue(runBlocking { UserScreen.tellsOutcome(prompt.outcome(PriorSendWentThrough(hash)).message, hash) })
        assertEquals(text(R.string.send_solana_prior_unverified) + "\n\n$hash", prompt.outcome(PriorSendUnverified(hash)).message)
        assertTrue(runBlocking { UserScreen.tellsOutcome(prompt.outcome(PriorSendUnverified(hash)).message, hash) })
        assertEquals(text(R.string.send_prior_cancelled), prompt.outcome(PriorSendCancelled()).message)
        assertEquals(text(R.string.send_prior_cancel_nothing), prompt.outcome(NoPriorSendToCancel()).message)
        assertEquals(text(R.string.signing_estimate_expired), prompt.outcome(EvmFeeChanged()).message)
        assertEquals(text(R.string.send_prior_cancel_unknown), prompt.outcome(EvmBroadcastUnknown(hash)).message)
        assertEquals(text(R.string.send_prior_cancel_refused), prompt.outcome(EthereumRequestError("raw node text")).message)
        assertEquals(text(R.string.send_recovery_unavailable), prompt.outcome(PriorSendUnresolved()).message)
        val other = prompt.outcome(IllegalStateException("raw failure"))
        assertEquals(text(R.string.send_recovery_unavailable), other.message)
        assertFalse(other.message.contains("raw"))
        assertTrue(listOf(null, PriorSendCancelled()).all { prompt.outcome(it).positive == text(R.string.common_ok) })
    }

    private fun text(id: Int) = "text-$id"

    private companion object {
        const val WALLET = 5L
        const val SENDER = "0x2c7536e3605d9c16a7a3d7b1898e529396a65c23"
    }
}
