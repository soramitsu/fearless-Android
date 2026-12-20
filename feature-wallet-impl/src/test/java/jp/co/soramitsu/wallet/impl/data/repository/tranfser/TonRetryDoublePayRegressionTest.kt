package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.math.BigDecimal
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.data.network.ton.AccountStatus
import jp.co.soramitsu.common.data.network.ton.SendBlockchainMessageRequest
import jp.co.soramitsu.common.data.network.ton.TonAccountData
import jp.co.soramitsu.common.utils.tonAccountId
import jp.co.soramitsu.common.utils.v4r2tonAddress
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Defect 2: a TON send whose broadcast failed showed a generic error; Confirm worked again and the retry read a fresh
 * seqno. TON processes a message in about five seconds, so the retry got the next seqno and paid again. Written against
 * the API of 05b432b9d; only [retryTestTonService] differs between the two versions.
 */
class TonRetryDoublePayRegressionTest {
    private val publicKey = ByteArray(32) { 1 }
    private val senderAccountId = publicKey.tonAccountId(false)
    private val ton = mockk<Asset>(relaxed = true) {
        every { id } returns "ton"
        every { chainId } returns CHAIN_ID
        every { isUtility } returns true
        every { type } returns ChainAssetType.Normal
        every { precision } returns 9
    }
    private val chain = mockk<Chain> {
        every { id } returns CHAIN_ID
        every { name } returns "TON fixture"
        every { isTestNet } returns false
        every { assets } returns listOf(ton)
    }
    private val accounts = mockk<AccountRepository> {
        coEvery { getSelectedMetaAccount() } returns mockk<MetaAccount> {
            every { id } returns 7L
            every { tonPublicKey } returns publicKey
        }
    }
    private val keys = mockk<KeypairProvider> {
        coEvery { getKeypairFor(any(), publicKey) } answers { BaseKeypair(ByteArray(32) { 7 }, publicKey) }
    }
    private val node = FakeTonNode()
    private val remote = mockk<TonRemoteSource> {
        coEvery { getRawTime(any(), any()) } answers { node.now }
        coEvery { loadAccountData(any(), any()) } returns
            TonAccountData(ByteArray(32) { 2 }.tonAccountId(false), 10, 0, AccountStatus.active, emptyList(), true)
        coEvery { getSeqno(any(), senderAccountId) } answers { node.seqno }
        coEvery { sendBlockchainMessage(any(), any()) } answers { node.receive(secondArg()) }
    }
    private val service = retryTestTonService(chain, keys, accounts, remote, mockk())

    @Test
    fun shouldNotSignASecondMessage_whenTheSamePaymentIsRetried(): Unit = runBlocking {
        node.loseNextReply = true
        assertTrue(runCatching { service.transfer(transfer("1")) }.isFailure)

        runCatching { service.transfer(transfer("1")) }

        assertEquals(1, node.messages.distinct().size)
    }

    @Test
    fun shouldNotSendAnEditedAmount_whenTheFirstOutcomeIsUnknown(): Unit = runBlocking {
        node.loseNextReply = true
        assertTrue(runCatching { service.transfer(transfer("1")) }.isFailure)

        runCatching { service.transfer(transfer("2")) }

        assertEquals(1, node.messages.distinct().size)
    }

    private fun transfer(amount: String) = Transfer(
        sender = publicKey.v4r2tonAddress(false),
        recipient = ByteArray(32) { 2 }.v4r2tonAddress(false),
        amount = BigDecimal(amount),
        chainAsset = ton
    )

    private companion object {
        const val CHAIN_ID = "ton-fixture"
    }
}

/** Processes every message it is given at once; [loseNextReply] answers the next one with an error all the same. */
internal class FakeTonNode {
    val messages = mutableListOf<String>()
    var seqno = 4
    var now = 1_700_000_000
    var loseNextReply = false
    /** False: messages are pooled but not processed yet. */
    var processes = true

    fun receive(request: SendBlockchainMessageRequest): String {
        messages += request.boc.orEmpty()
        if (processes) seqno++
        if (loseNextReply) {
            loseNextReply = false
            error("502 Bad Gateway")
        }
        return "accepted"
    }
}
