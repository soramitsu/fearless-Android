package jp.co.soramitsu.wallet.impl.data.network.blockchain

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.math.BigInteger
import jp.co.soramitsu.common.submission.NoPriorSendToCancel
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.common.submission.SendGateDecision
import jp.co.soramitsu.core.extrinsic.keypair_provider.WalletBoundKeypairProvider
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumChainConnection
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.data.network.blockchain.balance.InMemoryPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.web3j.crypto.Credentials
import org.web3j.crypto.Hash
import org.web3j.crypto.SignedRawTransaction
import org.web3j.crypto.TransactionDecoder
import org.web3j.crypto.transaction.type.Transaction1559
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameter
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.response.EthBlock
import org.web3j.protocol.core.methods.response.EthChainId
import org.web3j.protocol.core.methods.response.EthEstimateGas
import org.web3j.protocol.core.methods.response.EthGasPrice
import org.web3j.protocol.core.methods.response.EthGetTransactionCount
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt
import org.web3j.protocol.core.methods.response.EthSendTransaction
import org.web3j.protocol.core.methods.response.EthTransaction
import org.web3j.protocol.core.methods.response.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import org.web3j.protocol.http.HttpService
import org.web3j.utils.Numeric
import org.web3j.protocol.core.methods.request.Transaction as TransactionRequest

/**
 * The held EVM send of a sender whose first broadcast never reached a pool can be cancelled: a 0-value self-send
 * with the recorded nonce that outbids every recorded transaction the node still has. Before the fix nothing could
 * release such a record, so every other send of that sender on that network stayed refused.
 *
 * Written against the API that 256a05fa7 also compiles with (there, a stub canceller that only refuses, as the app
 * did), so each test shows what the fix changes. Decisions are compared by name for the same reason.
 */
class EvmSendCancellerTest {
    private val credentials = Credentials.create(PRIVATE_KEY)
    private val sender = credentials.address
    private val store = InMemoryPreferences()
    private val web3 = mockk<Web3j>()
    private val service = mockk<HttpService>()
    private val pool = mockk<EthereumConnectionPool>()
    private val journal = EvmSendJournal(store, pool, mockk(relaxed = true)).also { it.receiptRetryMillis = 0 }
    private val keys = mockk<WalletBoundKeypairProvider>()
    private val canceller = EvmSendCanceller(journal, pool, keys)
    private val chain = WalletTestModels.chain(id = CHAIN_ID, name = "Ethereum", ecosystem = Ecosystem.Ethereum)
    private val nft = EvmSendJournal.intentOf("nft", CHAIN_ID, "contract", "7")
    private val other = EvmSendJournal.intentOf("nft", CHAIN_ID, "contract", "8")
    private val nonce = BigInteger.valueOf(9)
    private val copy = "0x" + "e".repeat(64)
    private val minedBlock = "0x" + "a".repeat(64)

    /** Every raw transaction handed to the node, in order. */
    private val broadcasts = mutableListOf<String>()
    private var broadcastAnswer: (String) -> EthSendTransaction = { EthSendTransaction().apply { result = Hash.sha3(it) } }
    private val mined = mutableMapOf<String, String>()

    init {
        val connection = mockk<EthereumChainConnection>()
        coEvery { pool.await(CHAIN_ID) } returns connection
        coEvery { connection.awaitWeb3j() } returns web3
        every { connection.service } returns service
        every { web3.ethChainId() } returns request(EthChainId().apply { result = "0x1" })
        latestNonce("0x9")
        every { web3.ethGetTransactionByHash(any()) } returns request(EthTransaction())
        every { web3.ethGetTransactionReceipt(any()) } answers {
            val hash = firstArg<String>()
            request(EthGetTransactionReceipt().apply { result = mined[hash]?.let { status -> receiptOf(hash, status) } })
        }
        // The current estimate: base fee 100 plus tip 2, so a cap of 102.
        every { web3.ethGetBlockByNumber(any(), false) } answers {
            val height = firstArg<DefaultBlockParameter>().value
            request(EthBlock().apply {
                result = EthBlock.Block().apply {
                    if (height == "latest") baseFeePerGas = "0x64"
                    setNumber("0x1a")
                    hash = minedBlock
                    transactions = mined.keys.map { EthBlock.TransactionHash(it) }
                }
            })
        }
        every { service.send(any(), MaxPriorityFeePerGas::class.java) } answers { MaxPriorityFeePerGas().apply { result = "0x2" } }
        every { web3.ethGasPrice() } returns request(EthGasPrice().apply { result = "0x50" })
        gasEstimate("0x5208")
        every { web3.ethSendRawTransaction(any()) } answers {
            val raw = firstArg<String>()
            broadcasts += raw
            request(broadcastAnswer(raw))
        }
        every { keys.forWallet(WALLET) } returns mockk {
            coEvery { getKeypairFor(any(), any()) } answers { BaseKeypair(Numeric.hexStringToByteArray(PRIVATE_KEY), ByteArray(64)) }
        }
    }

    @Test fun aCancelOutbidsTheCopyTheNodeStillHasByAtLeastTenPercentRoundedUp() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        known(copy, cap = "0x3e9", tip = "0x65")

        val quote = canceller.quote(chain, sender)
        val hash = canceller.cancel(chain, WALLET, sender, quote)

        // 1001 * 1.1 = 1101.1 and 101 * 1.1 = 111.1, both rounded up; each above the estimate (102, 2).
        assertEquals(BigInteger.valueOf(21_000L * 1102), quote)
        val cancel = sentCancel()
        assertEquals(Hash.sha3(broadcasts.single()), hash)
        assertEquals(BigInteger.valueOf(1102), cancel.maxFeePerGas)
        assertEquals(BigInteger.valueOf(112), cancel.maxPriorityFeePerGas)
        assertEquals(nonce, cancel.nonce)
        assertEquals(BigInteger.valueOf(21_000), cancel.gasLimit)
        assertEquals(BigInteger.ZERO, cancel.value)
        assertEquals(sender, cancel.to)
        assertTrue(cancel.data.removePrefix("0x").isEmpty())
        assertEquals(1L, cancel.chainId)
        assertEquals(sender, decoded().from)
    }

    @Test fun aCancelPaysTheCurrentEstimateWhenTheNodeKnowsNoRecordedTransaction() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)

        val quote = canceller.quote(chain, sender)
        canceller.cancel(chain, WALLET, sender, quote)

        assertEquals(BigInteger.valueOf(21_000L * 102), quote)
        assertEquals(BigInteger.valueOf(102), sentCancel().maxFeePerGas)
        assertEquals(BigInteger.valueOf(2), sentCancel().maxPriorityFeePerGas)
        assertEquals(nonce, sentCancel().nonce)
    }

    @Test fun aCancelAboveTheApprovedFeeSignsNothing() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        val quote = canceller.quote(chain, sender)

        assertThrows(EvmFeeChanged::class.java) { runBlocking { canceller.cancel(chain, WALLET, sender, quote - BigInteger.ONE) } }

        assertTrue(broadcasts.isEmpty())
        verify(exactly = 0) { keys.forWallet(any()) }
        assertEquals("REFUSE", journal.admit(CHAIN_ID, sender, other).action.name)
    }

    @Test fun thereIsNothingToCancelWithoutARecord() {
        assertThrows(NoPriorSendToCancel::class.java) { runBlocking { canceller.quote(chain, sender) } }
        assertThrows(NoPriorSendToCancel::class.java) { runBlocking { canceller.cancel(chain, WALLET, sender, BigInteger.TEN.pow(30)) } }
        assertTrue(broadcasts.isEmpty())
        verify(exactly = 0) { keys.forWallet(any()) }
    }

    @Test fun aCancelThatLandsIsReportedOnceThenOtherSendsGo() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        val hash = canceller.cancel(chain, WALLET, sender, canceller.quote(chain, sender))
        // A node took the cancel: the record waits for a receipt, and nothing else is sent meanwhile.
        assertEquals("REFUSE", journal.admit(CHAIN_ID, sender, other).action.name)
        assertEquals("REFUSE", journal.admit(CHAIN_ID, sender, nft).action.name)

        mined[hash] = "0x1"
        latestNonce("0xa")

        val reported = journal.admit(CHAIN_ID, sender, other)
        assertEquals("CANCELLED", reported.action.name)
        assertTrue(reported.clear)
        assertEquals("SEND", journal.admit(CHAIN_ID, sender, other).action.name)
    }

    @Test fun anOriginalCopyThatLandsInsteadIsReportedAsGoneThrough() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        canceller.cancel(chain, WALLET, sender, canceller.quote(chain, sender))

        mined[copy] = "0x1"
        latestNonce("0xa")

        assertEquals(SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = copy), journal.admit(CHAIN_ID, sender, other))
        UserScreen.showsOutcome(copy)
        assertEquals(SendGateDecision.SEND, journal.admit(CHAIN_ID, sender, other))
    }

    @Test fun aUsedNonceWithoutAReceiptIsReportedInsteadOfCancelledUntilAScreenShowsIt() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        val quote = canceller.quote(chain, sender)
        latestNonce("0xa")

        // The quote and the cancel say the same, and neither forgets the payment nobody was told about.
        val quoted = assertThrows(PriorSendUnverified::class.java) { runBlocking { canceller.quote(chain, sender) } }
        assertEquals(copy, quoted.transactionHash)
        UserScreen.restarts()
        assertThrows(PriorSendUnverified::class.java) { runBlocking { canceller.cancel(chain, WALLET, sender, quote) } }
        assertEquals(SendGateDecision.Action.OUTCOME_UNKNOWN, journal.admit(CHAIN_ID, sender, nft).action)
        assertTrue(broadcasts.isEmpty())
        verify(exactly = 0) { keys.forWallet(any()) }

        UserScreen.showsOutcome(copy)
        assertThrows(NoPriorSendToCancel::class.java) { runBlocking { canceller.quote(chain, sender) } }
        assertEquals(SendGateDecision.SEND, journal.admit(CHAIN_ID, sender, nft))
    }

    @Test fun anUnknownCancelBroadcastKeepsBothHashesAcrossARestart() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        every { web3.ethSendRawTransaction(any()) } answers {
            broadcasts += firstArg<String>()
            throw java.io.IOException("no reply")
        }

        val unknown = assertThrows(EvmBroadcastUnknown::class.java) {
            runBlocking { canceller.cancel(chain, WALLET, sender, BigInteger.TEN.pow(30)) }
        }
        assertEquals(Hash.sha3(broadcasts.single()), unknown.transactionHash)

        val restarted = EvmSendJournal(store, pool, mockk(relaxed = true))
        assertEquals("REFUSE", restarted.admit(CHAIN_ID, sender, other).action.name)
        // Either can land: the cancel is reported as cancelled, the copy as gone through.
        mined[unknown.transactionHash] = "0x1"
        latestNonce("0xa")
        assertEquals("CANCELLED", restarted.admit(CHAIN_ID, sender, other).action.name)

        restarted.record(CHAIN_ID, sender, nft, nonce, copy)
        latestNonce("0x9")
        mined.clear()
        assertThrows(EvmBroadcastUnknown::class.java) { runBlocking { canceller.cancel(chain, WALLET, sender, BigInteger.TEN.pow(30)) } }
        mined[copy] = "0x1"
        latestNonce("0xa")
        assertEquals(SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = copy), restarted.admit(CHAIN_ID, sender, other))
    }

    @Test fun aRecordIn256a05fa7FormatLoadsAndCanBeCancelled() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        // The time of the payment is beside the record, where 256a05fa7 does not look.
        val key = store.keysWithPrefixes(setOf("evm.gate.v1."), 8, 512, 4096, true).single { !it.endsWith(".time") }
        // A record without a cancel is stored exactly as 256a05fa7 stored it.
        assertEquals("$nft 9 - $copy", store.getString(key))
        // As 256a05fa7 wrote a wallet payment: its asset, ETH in hex, and two copies.
        val second = "0x" + "f".repeat(64)
        store.putString(key, "$nft 9 455448 $copy,$second")
        val restarted = EvmSendJournal(store, pool, mockk(relaxed = true))
        known(second, cap = "0x3e9", tip = "0x65")

        EvmSendCanceller(restarted, pool, keys).cancel(chain, WALLET, sender, BigInteger.TEN.pow(30))

        assertEquals(nonce, sentCancel().nonce)
        assertEquals(BigInteger.valueOf(1102), sentCancel().maxFeePerGas)
        assertEquals("REFUSE", restarted.admit(CHAIN_ID, sender, other).action.name)
    }

    @Test fun aSendSignedEightTimesCanStillBeCancelled() = runBlocking {
        val copies = (1..8).map { "0x" + it.toString().padStart(64, '0') }
        copies.forEach { journal.record(CHAIN_ID, sender, nft, nonce, it) }
        assertThrows(PriorSendUnresolved::class.java) { journal.record(CHAIN_ID, sender, nft, nonce, copy) }

        val hash = canceller.cancel(chain, WALLET, sender, canceller.quote(chain, sender))

        assertEquals(Hash.sha3(broadcasts.single()), hash)
        mined[hash] = "0x1"
        latestNonce("0xa")
        assertEquals("CANCELLED", journal.admit(CHAIN_ID, sender, other).action.name)
    }

    @Test fun aSecondCancelReplacesTheFirstWithTheSameNonceAndHigherFees() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        known(copy, cap = "0x3e9", tip = "0x65")
        val first = canceller.cancel(chain, WALLET, sender, canceller.quote(chain, sender))
        known(first, cap = "0x44e", tip = "0x70")

        val second = canceller.cancel(chain, WALLET, sender, canceller.quote(chain, sender))

        // 1102 * 1.1 = 1212.2 and 112 * 1.1 = 123.2, rounded up.
        assertEquals(nonce, sentCancel().nonce)
        assertEquals(BigInteger.valueOf(1213), sentCancel().maxFeePerGas)
        assertEquals(BigInteger.valueOf(124), sentCancel().maxPriorityFeePerGas)
        assertEquals(2, broadcasts.size)
        mined[second] = "0x1"
        latestNonce("0xa")
        assertEquals("CANCELLED", journal.admit(CHAIN_ID, sender, other).action.name)
    }

    @Test fun aRefusedCancelLeavesTheRecordAsItWas() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        broadcastAnswer = { EthSendTransaction().apply { error = Response.Error(-32_000, "insufficient funds for gas") } }

        assertThrows(EthereumRequestError::class.java) { runBlocking { canceller.cancel(chain, WALLET, sender, BigInteger.TEN.pow(30)) } }

        assertEquals("REFUSE", journal.admit(CHAIN_ID, sender, other).action.name)
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), journal.admit(CHAIN_ID, sender, nft))
    }

    @Test fun aRefusedCancelWithTheBytesOfTheRecordedOneKeepsIt() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        every { web3.ethSendRawTransaction(any()) } answers {
            broadcasts += firstArg<String>()
            throw java.io.IOException("no reply")
        }
        val unknown = assertThrows(EvmBroadcastUnknown::class.java) {
            runBlocking { canceller.cancel(chain, WALLET, sender, BigInteger.TEN.pow(30)) }
        }
        // The node knows no recorded transaction and the estimate is the same: the cancel is signed to the same bytes.
        every { web3.ethSendRawTransaction(any()) } answers {
            broadcasts += firstArg<String>()
            request(EthSendTransaction().apply { error = Response.Error(-32_000, "insufficient funds for gas") })
        }

        assertThrows(EthereumRequestError::class.java) { runBlocking { canceller.cancel(chain, WALLET, sender, BigInteger.TEN.pow(30)) } }

        assertEquals(1, broadcasts.toSet().size)
        // The first broadcast may still be in another pool: the payment is never signed again, and the cancel lands.
        assertEquals("REFUSE", journal.admit(CHAIN_ID, sender, nft).action.name)
        mined[unknown.transactionHash] = "0x1"
        latestNonce("0xa")
        assertEquals("CANCELLED", journal.admit(CHAIN_ID, sender, other).action.name)
    }

    @Test fun onARollupTheCancelGasFollowsTheNodeEstimateAndTheQuoteWithIt() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        // 400001 gas, as a rollup that counts its L1 data in gas estimates a self-send: 20% more, rounded up.
        val asked = slot<TransactionRequest>()
        every { web3.ethEstimateGas(capture(asked)) } returns request(EthEstimateGas().apply { result = "0x61a81" })

        val quote = canceller.quote(chain, sender)

        assertEquals(BigInteger.valueOf(480_002L * 102), quote)
        assertEquals(sender, asked.captured.from)
        assertEquals(sender, asked.captured.to)
        assertEquals("0x0", asked.captured.value)
        assertTrue(asked.captured.data.removePrefix("0x").isEmpty())
        assertThrows(EvmFeeChanged::class.java) { runBlocking { canceller.cancel(chain, WALLET, sender, quote - BigInteger.ONE) } }
        assertTrue(broadcasts.isEmpty())
        canceller.cancel(chain, WALLET, sender, quote)
        assertEquals(BigInteger.valueOf(480_002), sentCancel().gasLimit)
    }

    @Test fun aFailedGasEstimateSignsNothingAndKeepsTheRecord() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        gasEstimate(null)

        assertThrows(PriorSendUnresolved::class.java) { runBlocking { canceller.quote(chain, sender) } }
        assertThrows(PriorSendUnresolved::class.java) { runBlocking { canceller.cancel(chain, WALLET, sender, BigInteger.TEN.pow(30)) } }

        assertTrue(broadcasts.isEmpty())
        verify(exactly = 0) { keys.forWallet(any()) }
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), journal.admit(CHAIN_ID, sender, nft))
        // Once the node estimates again, the same record can be cancelled.
        gasEstimate("0x5208")
        canceller.cancel(chain, WALLET, sender, BigInteger.TEN.pow(30))
        assertEquals(1, broadcasts.size)
    }

    @Test fun onlyTheKeyOfTheSenderSignsACancel() = runBlocking {
        journal.record(CHAIN_ID, sender, nft, nonce, copy)
        every { keys.forWallet(OTHER_WALLET) } returns mockk {
            coEvery { getKeypairFor(any(), any()) } answers { BaseKeypair(ByteArray(32) { 7 }, ByteArray(64)) }
        }

        val refused = assertThrows(IllegalStateException::class.java) {
            runBlocking { canceller.cancel(chain, OTHER_WALLET, sender, BigInteger.TEN.pow(30)) }
        }
        assertFalse(refused is PriorSendUnresolved)

        assertTrue(broadcasts.isEmpty())
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), journal.admit(CHAIN_ID, sender, nft))
    }

    private fun decoded() = TransactionDecoder.decode(broadcasts.last()) as SignedRawTransaction

    private fun sentCancel() = decoded().transaction as Transaction1559

    /** The node still has the recorded transaction [hash], with these fees. */
    private fun known(hash: String, cap: String, tip: String) {
        every { web3.ethGetTransactionByHash(hash) } returns request(EthTransaction().apply {
            result = Transaction().also {
                it.setHash(hash)
                it.setFrom(sender)
                it.setNonce("0x9")
                it.setGasPrice(cap)
                it.setMaxFeePerGas(cap)
                it.setMaxPriorityFeePerGas(tip)
            }
        })
    }

    private fun gasEstimate(value: String?) {
        every { web3.ethEstimateGas(any()) } returns request(EthEstimateGas().apply {
            if (value != null) result = value else error = Response.Error(-32_000, "estimate unavailable")
        })
    }

    private fun latestNonce(value: String) {
        every { web3.ethGetTransactionCount(sender, any()) } returns request(EthGetTransactionCount().apply { result = value })
    }

    private fun receiptOf(hash: String, status: String) = TransactionReceipt().also {
        it.transactionHash = hash
        it.blockHash = minedBlock
        it.from = sender
        it.setBlockNumber("0x1a")
        it.setTransactionIndex(Numeric.toHexStringWithPrefix(BigInteger.valueOf(mined.keys.indexOf(hash).toLong())))
        it.status = status
    }

    private inline fun <reified T : Response<*>> request(response: T): Request<*, T> = mockk {
        every { send() } returns response
    }

    private companion object {
        const val CHAIN_ID = "1"
        const val WALLET = 3L
        const val OTHER_WALLET = 4L
        const val PRIVATE_KEY = "0x4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318"
    }
}
