package jp.co.soramitsu.wallet.impl.data.network.blockchain

import io.mockk.every
import io.mockk.mockk
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.SendOutcomeUnknown
import jp.co.soramitsu.common.submission.sendGateMessage
import jp.co.soramitsu.feature_wallet_impl.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SendGateMessageTest {
    private val resources = mockk<ResourceManager> {
        every { getString(any()) } answers { "text-${firstArg<Int>()}" }
        every { getString(any(), *anyVararg()) } answers { "text-${firstArg<Int>()}-${secondArg<Array<Any>>().joinToString()}" }
    }
    private val hash = "d".repeat(64)

    @Test fun eachGateOutcomeHasItsOwnMessageNamingOnlyTheEarlierHash() {
        assertEquals("text-${R.string.send_prior_went_through}-$hash", resources.sendGateMessage(PriorSendWentThrough(hash)))
        assertEquals("text-${R.string.send_solana_prior_unverified}\n\n$hash", resources.sendGateMessage(PriorSendUnverified(hash)))
        assertEquals("text-${R.string.send_prior_unresolved}", resources.sendGateMessage(PriorSendUnresolved()))
        assertEquals("text-${R.string.signing_transaction_unconfirmed}-$hash", resources.sendGateMessage(SendOutcomeUnknown(hash)))
        assertEquals("text-${R.string.signing_transaction_unconfirmed}-$hash", resources.sendGateMessage(EvmBroadcastUnknown(hash)))
    }

    @Test fun anyOtherFailureHasNoGateMessage() {
        assertNull(resources.sendGateMessage(IllegalStateException("node said no")))
    }
}
