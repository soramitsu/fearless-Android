package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.data.network.ton.AccountStatus
import jp.co.soramitsu.common.data.network.ton.TonAccountData
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.SendOutcomeUnknown
import jp.co.soramitsu.common.utils.parseCell
import jp.co.soramitsu.common.utils.tonAccountId
import jp.co.soramitsu.common.utils.v4r2tonAddress
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.impl.data.network.blockchain.TON_EXPIRY_MARGIN_SECONDS
import jp.co.soramitsu.wallet.impl.data.network.blockchain.TonSendJournal
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The TON wallet send gate inside [TonTransferService]: one unresolved message per wallet and network. */
class TonTransferServiceSendGateTest {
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
    private val records = ConcurrentHashMap<String, String>()
    private var phone = 1_700_000_000L
    private val journal = TonSendJournal(tonRecordStore(records)) { phone }
    private val service = TonTransferService(chain, keys, accounts, remote, mockk(), journal)

    @Test fun aFailedBroadcastIsInDoubtWithTheHashOfTheKeptMessage() = runBlocking<Unit> {
        node.loseNextReply = true
        val unknown = assertThrows(SendOutcomeUnknown::class.java) { runBlocking { service.transfer(transfer("1")) } }

        val kept = checkNotNull(journal.read(CHAIN_ID, senderAccountId))
        assertEquals(kept.hash, unknown.transactionHash)
        assertEquals(node.messages.single(), kept.boc)
        assertEquals(4, kept.seqno)
    }

    @Test fun whileTheMessageCanStillBeProcessedOnlyThatMessageGoesOutAgain() = runBlocking<Unit> {
        node.processes = false
        node.loseNextReply = true
        assertThrows(SendOutcomeUnknown::class.java) { runBlocking { service.transfer(transfer("1")) } }

        assertThrows(PriorSendUnresolved::class.java) { runBlocking { service.transfer(transfer("2")) } }
        val hash = service.transfer(transfer("1"))
        UserScreen.showsReceipt(hash)

        assertEquals(2, node.messages.size)
        assertEquals(1, node.messages.distinct().size)
        assertEquals(checkNotNull(journal.read(CHAIN_ID, senderAccountId)).hash, hash)
        assertTrue(checkNotNull(journal.read(CHAIN_ID, senderAccountId)).seen)
    }

    @Test fun aProcessedMessageIsReportedUntilAScreenShowsItThenTheNextPaymentGoesOut() = runBlocking<Unit> {
        node.loseNextReply = true
        val unknown = assertThrows(SendOutcomeUnknown::class.java) { runBlocking { service.transfer(transfer("1")) } }

        // The screen that got the message, or the process, was gone before it was shown.
        repeat(2) {
            assertThrows(PriorSendWentThrough::class.java) { runBlocking { service.transfer(transfer("2")) } }
            UserScreen.restarts()
        }
        val reported = assertThrows(PriorSendWentThrough::class.java) { runBlocking { service.transfer(transfer("2")) } }
        assertEquals(unknown.transactionHash, reported.transactionHash)
        assertEquals(1, node.messages.size)
        UserScreen.showsOutcome(reported.transactionHash)
        assertNull(journal.read(CHAIN_ID, senderAccountId))
        service.transfer(transfer("2"))

        assertEquals(2, node.messages.distinct().size)
    }

    @Test fun anAcceptedProcessedMessageNeedsNoReport() = runBlocking<Unit> {
        UserScreen.showsReceipt(service.transfer(transfer("1")))
        service.transfer(transfer("2"))

        assertEquals(2, node.messages.distinct().size)
    }

    @Test fun anAcceptedMessageThatNoScreenCalledSentIsReported() = runBlocking<Unit> {
        val hash = service.transfer(transfer("1"))
        UserScreen.restarts()

        val reported = assertThrows(PriorSendWentThrough::class.java) { runBlocking { service.transfer(transfer("1")) } }

        assertEquals(hash, reported.transactionHash)
        assertEquals(1, node.messages.size)
    }

    // The node processed the message, and the one that is asked for the seqno afterwards lags behind.
    @Test fun anExpiredMessageWithAnUnmovedSeqnoIsReportedOnceAndTheSamePaymentIsNotSentAgainInSilence() = runBlocking<Unit> {
        node.loseNextReply = true
        val unknown = assertThrows(SendOutcomeUnknown::class.java) { runBlocking { service.transfer(transfer("1")) } }
        node.seqno = 4
        node.now += 1_000

        repeat(2) {
            assertTrue(runCatching { service.transfer(transfer("1")) }.isFailure)
            UserScreen.restarts()
        }
        assertEquals(1, node.messages.size)
        val reported = assertThrows(PriorSendUnverified::class.java) { runBlocking { service.transfer(transfer("1")) } }
        assertEquals(unknown.transactionHash, reported.transactionHash)
        UserScreen.showsOutcome(reported.transactionHash)
        service.transfer(transfer("1"))
        assertEquals(2, node.messages.distinct().size)
    }

    @Test fun theNextMessageIsSignedWithTheSeqnoReadingThatClearedTheEarlierOne() = runBlocking<Unit> {
        UserScreen.showsReceipt(service.transfer(transfer("1")))
        node.seqno = 4
        node.now += 1_000
        // Two servers: the first lags behind, the second would name the next seqno, and then both messages could run.
        val readings = ArrayDeque(listOf(4, 5))
        coEvery { remote.getSeqno(any(), senderAccountId) } answers { readings.removeFirst() }

        service.transfer(transfer("2"))

        assertEquals(listOf(5), readings.toList())
        assertEquals(4, checkNotNull(journal.read(CHAIN_ID, senderAccountId)).seqno)
    }

    // Anyone can hand a signed message to the network again, and an account that was deleted starts at 0 again.
    @Test fun theFirstMessageOfAWalletExpiresWhenItsRecordSaysSo() = runBlocking<Unit> {
        for (seqno in listOf(0, 1)) {
            node.seqno = seqno
            UserScreen.showsReceipt(service.transfer(transfer("1")))
            val kept = checkNotNull(journal.read(CHAIN_ID, senderAccountId))
            val body = kept.boc.parseCell().refs.last().beginParse().apply { skipBits(SIGNATURE_BITS + WALLET_ID_BITS) }

            assertEquals(node.messages.last(), kept.boc)
            assertEquals(node.now + 150L, kept.validUntil)
            assertEquals(kept.validUntil, body.loadUInt(32).toLong())
            assertEquals(seqno, body.loadUInt(32).toInt())
        }
    }

    // Another app with the same words sent all and deleted the account, whose seqno then starts at 0.
    @Test fun aWalletWhoseAccountWasDeletedSendsAgainAfterOneReportAtMost() = runBlocking<Unit> {
        val hash = service.transfer(transfer("1"))
        node.seqno = 0
        assertThrows(PriorSendUnresolved::class.java) { runBlocking { service.transfer(transfer("2")) } }
        node.now += 1_000
        val reported = assertThrows(PriorSendUnverified::class.java) { runBlocking { service.transfer(transfer("2")) } }
        assertEquals(hash, reported.transactionHash)
        UserScreen.showsOutcome(hash)
        val next = service.transfer(transfer("2"))
        assertEquals(0, checkNotNull(journal.read(CHAIN_ID, senderAccountId)).seqno)

        // The one that was seen as sent stops nothing.
        UserScreen.showsReceipt(next)
        node.seqno = 0
        node.now += 1_000
        service.transfer(transfer("3"))
        assertEquals(3, node.messages.distinct().size)
    }

    @Test fun aMessageThatAReleasedVersionCalledAcceptedIsReportedOnceAfterTheUpdate() = runBlocking<Unit> {
        val hash = service.transfer(transfer("1"))
        UserScreen.restarts()
        // It wrote seven fields, and "true" once a node took the message, whatever the user saw.
        records.replaceAll { _, record ->
            record.split('\n').take(7).toMutableList().also {
                it[0] = "1"
                it[5] = "true"
            }.joinToString("\n")
        }
        node.seqno = 4
        node.now += 1_000

        val reported = assertThrows(PriorSendUnverified::class.java) { runBlocking { service.transfer(transfer("1")) } }
        assertEquals(hash, reported.transactionHash)
        assertEquals(1, node.messages.size)
        UserScreen.showsOutcome(hash)
        service.transfer(transfer("1"))
        assertEquals(2, node.messages.distinct().size)
    }

    @Test fun aClockThatWasSetBackEndsTheHoldWithOneReport() = runBlocking<Unit> {
        node.processes = false
        node.loseNextReply = true
        assertThrows(SendOutcomeUnknown::class.java) { runBlocking { service.transfer(transfer("1")) } }
        assertThrows(PriorSendUnresolved::class.java) { runBlocking { service.transfer(transfer("2")) } }

        phone -= 1
        val reported = assertThrows(PriorSendUnverified::class.java) { runBlocking { service.transfer(transfer("2")) } }
        UserScreen.showsOutcome(reported.transactionHash)
        service.transfer(transfer("2"))
        assertEquals(2, node.messages.distinct().size)
    }

    @Test fun anExpiredMessageRefusesWhileTheSeqnoCannotBeReadAndIsThenReportedOnce() = runBlocking<Unit> {
        node.processes = false
        node.loseNextReply = true
        assertThrows(SendOutcomeUnknown::class.java) { runBlocking { service.transfer(transfer("1")) } }
        val kept = checkNotNull(journal.read(CHAIN_ID, senderAccountId))

        node.now = (kept.validUntil + TON_EXPIRY_MARGIN_SECONDS).toInt()
        assertThrows(PriorSendUnresolved::class.java) { runBlocking { service.transfer(transfer("2")) } }
        coEvery { remote.getSeqno(any(), senderAccountId) } throws IllegalStateException("indexer down")
        node.now += 1
        assertThrows(PriorSendUnresolved::class.java) { runBlocking { service.transfer(transfer("2")) } }
        coEvery { remote.getSeqno(any(), senderAccountId) } answers { node.seqno }
        assertThrows(PriorSendUnverified::class.java) { runBlocking { service.transfer(transfer("2")) } }
        UserScreen.showsOutcome(kept.hash)
        service.transfer(transfer("2"))

        assertEquals(2, node.messages.distinct().size)
        assertEquals(4, checkNotNull(journal.read(CHAIN_ID, senderAccountId)).seqno)
    }

    private fun transfer(amount: String) = Transfer(
        sender = publicKey.v4r2tonAddress(false),
        recipient = ByteArray(32) { 2 }.v4r2tonAddress(false),
        amount = BigDecimal(amount),
        chainAsset = ton
    )

    private companion object {
        const val CHAIN_ID = "ton-fixture"
        const val SIGNATURE_BITS = 512
        const val WALLET_ID_BITS = 32
    }
}
