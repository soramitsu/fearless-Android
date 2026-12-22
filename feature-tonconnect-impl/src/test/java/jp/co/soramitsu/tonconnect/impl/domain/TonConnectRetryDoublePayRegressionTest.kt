package jp.co.soramitsu.tonconnect.impl.domain

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.data.Keypair
import jp.co.soramitsu.common.data.network.ton.AccountStatus
import jp.co.soramitsu.common.data.network.ton.SendBlockchainMessageRequest
import jp.co.soramitsu.common.data.network.ton.TonAccountData
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.common.submission.SendOutcomeUnknown
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.fearless_utils.encrypt.ton.TonEd25519
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonMainnetChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.impl.data.network.blockchain.TonSendJournal
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.ConcurrentHashMap

/**
 * Defect 2 for dApps: a TON Connect message whose broadcast failed was answered with a generic error; the dApp's retry
 * was signed with a fresh seqno, and TON had processed the first one within seconds, so both paid. Written against the
 * API of 05b432b9d; only [retryTestTonConnectInteractor] differs between the two versions.
 */
@RunWith(RobolectricTestRunner::class)
class TonConnectRetryDoublePayRegressionTest {
    private val seed = ByteArray(32) { it.toByte() }
    private val publicKey = TonEd25519.publicKey(seed)
    private val wallet = mockk<MetaAccount> {
        every { id } returns 7L
        every { tonPublicKey } returns publicKey
    }
    private val accounts = mockk<AccountRepository> {
        coEvery { getSelectedMetaAccount() } returns wallet
        coEvery { getMetaAccount(7) } returns wallet
    }
    private val chain = mockk<Chain> {
        every { id } returns tonMainnetChainId
        every { name } returns "TON"
        every { isTestNet } returns false
    }
    private val chains = mockk<ChainsRepository> {
        coEvery { getChain(tonMainnetChainId) } returns chain
    }
    private val keypairs = mockk<KeypairProvider> {
        coEvery { getKeypairFor(chain, publicKey) } returns Keypair(publicKey, seed)
    }
    private val sent = mutableListOf<String>()
    private var seqno = 4
    private var loseNextReply = false
    private val remote = mockk<TonRemoteSource>(relaxed = true) {
        coEvery { loadAccountData(chain, any()) } returns
            TonAccountData("recipient", 0, 0, AccountStatus.active, emptyList(), true)
        coEvery { getSeqno(chain, any()) } answers { seqno }
        coEvery { sendBlockchainMessage(chain, any()) } answers {
            sent += secondArg<SendBlockchainMessageRequest>().boc.orEmpty()
            seqno++
            if (loseNextReply) {
                loseNextReply = false
                error("502 Bad Gateway")
            }
            "accepted"
        }
    }
    private val interactor = retryTestTonConnectInteractor(chains, accounts, keypairs, remote) { 1_000_000L }

    @Test
    fun shouldNotSignASecondMessage_whenTheDappRetriesTheSameRequest(): Unit = runBlocking {
        val request = interactor.prepareSignRequest(listOf(request("1")), 7)
        loseNextReply = true
        signAndSend(request)

        signAndSend(request)

        assertEquals(1, sent.distinct().size)
    }

    @Test
    fun shouldNotSignAnotherRequest_whenTheFirstOutcomeIsUnknown(): Unit = runBlocking {
        loseNextReply = true
        signAndSend(interactor.prepareSignRequest(listOf(request("1")), 7))

        signAndSend(interactor.prepareSignRequest(listOf(request("2")), 7))

        assertEquals(1, sent.distinct().size)
    }

    // A "send all" of another app deleted the account, and its seqno starts at 0 again.
    @Test
    fun shouldSendAgainAfterOneReport_whenTheAccountWasDeleted(): Unit = runBlocking {
        var now = 1_000L
        val wallet = retryTestTonConnectInteractor(
            chains, accounts, keypairs, remote, TonSendJournal(tonConnectRecordStore()) { now }
        ) { now * 1_000 }
        val first = wallet.prepareSignRequest(listOf(request("1")), 7)
        val (boc, hash) = wallet.signMessage(chain, "sendTransaction", first, 7)
        wallet.sendBlockchainMessage(chain, boc)
        seqno = 0
        now = 1_400L

        val next = wallet.prepareSignRequest(listOf(request("2", validUntil = 1_600)), 7)
        suspend fun signed() = runCatching { wallet.signMessage(chain, "sendTransaction", next, 7) }
        assertEquals(hash, (signed().exceptionOrNull() as PriorSendUnverified).transactionHash)
        UserScreen.showsOutcome(hash)
        assertNotEquals(boc, signed().getOrThrow().first)
    }

    // A website may ask for any expiry. The record holds the wallet for six minutes at most, and then says once that
    // nobody can tell: a node that lags behind names the same seqno for a message that was processed.
    @Test
    fun shouldReportTheEarlierMessageOnce_whenTheSeqnoIsUnmovedAfterTheHold(): Unit = runBlocking {
        var phone = 1_000L
        val kept = ConcurrentHashMap<String, String>()
        val wallet = retryTestTonConnectInteractor(
            chains, accounts, keypairs, remote, TonSendJournal(tonConnectRecordStore(kept)) { phone }
        ) { 1_000_000L }
        val first = wallet.prepareSignRequest(listOf(request("1", validUntil = 4_000_000_000)), 7)
        val (boc, hash) = wallet.signMessage(chain, "sendTransaction", first, 7)
        loseNextReply = true
        assertTrue(runCatching { wallet.sendBlockchainMessage(chain, boc) }.exceptionOrNull() is SendOutcomeUnknown)
        seqno = 4
        // What a wallet whose clock was wrong could sign: an expiry years ahead.
        val expiry = 4
        kept.replaceAll { _, record ->
            record.split('\n').mapIndexed { index, field -> if (index == expiry) "4000000000" else field }.joinToString("\n")
        }

        val next = wallet.prepareSignRequest(listOf(request("2")), 7)
        suspend fun refusal() = runCatching { wallet.signMessage(chain, "sendTransaction", next, 7) }.exceptionOrNull()
        phone = 1_360
        assertTrue(refusal() is PriorSendUnresolved)
        phone = 1_361
        assertEquals(hash, (refusal() as PriorSendUnverified).transactionHash)
        // Nobody saw it, so the next request finds the record again.
        UserScreen.restarts()
        assertTrue(refusal() is PriorSendUnverified)
        UserScreen.showsOutcome(hash)
        assertNotEquals(boc, wallet.signMessage(chain, "sendTransaction", next, 7).first)
    }

    private suspend fun signAndSend(request: jp.co.soramitsu.tonconnect.api.model.TonConnectSignRequest) {
        runCatching {
            val (boc, _) = interactor.signMessage(chain, "sendTransaction", request, 7)
            interactor.sendBlockchainMessage(chain, boc)
        }
    }

    private fun request(amount: String, validUntil: Long = 1200) =
        """{"valid_until":$validUntil,"network":"-239","messages":[{"address":"0:0101010101010101010101010101010101010101010101010101010101010101","amount":"$amount"}]}"""
}
