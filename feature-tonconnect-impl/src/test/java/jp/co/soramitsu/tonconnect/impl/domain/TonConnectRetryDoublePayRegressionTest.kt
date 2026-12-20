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
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.fearless_utils.encrypt.ton.TonEd25519
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonMainnetChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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

    private suspend fun signAndSend(request: jp.co.soramitsu.tonconnect.api.model.TonConnectSignRequest) {
        runCatching {
            val (boc, _) = interactor.signMessage(chain, "sendTransaction", request, 7)
            interactor.sendBlockchainMessage(chain, boc)
        }
    }

    private fun request(amount: String) =
        """{"valid_until":1200,"network":"-239","messages":[{"address":"0:0101010101010101010101010101010101010101010101010101010101010101","amount":"$amount"}]}"""
}
