package jp.co.soramitsu.walletconnect.impl.presentation

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumChainConnection
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EVM_NONCE_GAP_MILLIS
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.web3j.crypto.RawTransaction
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameter
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.response.EthBlock
import org.web3j.protocol.core.methods.response.EthChainId
import org.web3j.protocol.core.methods.response.EthGetTransactionCount
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt
import org.web3j.protocol.core.methods.response.EthTransaction
import org.web3j.protocol.core.methods.response.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import java.math.BigInteger

/** A finalized block contains a different transaction by the same sender at nonce four. */
internal fun Web3j.cancellationFixture(
    sender: String,
    original: String,
    status: String = "0x1",
    onAnchorCheck: () -> Unit = {}
): EthBlock.TransactionObject {
    val replacement = "0x" + "dc".repeat(32)
    val blockId = "0x" + "1e".repeat(32)
    val candidate = EthBlock.TransactionObject().apply {
        hash = replacement
        from = sender
        to = sender
        type = "0x2"
        setValue("0x0")
        setNonce("0x4")
        setGas("0x5208")
        input = "0x"
        blockHash = blockId
        setBlockNumber("0x1a")
        setTransactionIndex("0x0")
    }
    every { ethChainId() } returns reply(EthChainId().apply { result = "0x1" })
    every { ethGetTransactionByHash(original) } returns reply(EthTransaction())
    every { ethGetTransactionReceipt(original) } returns reply(EthGetTransactionReceipt())
    every { ethGetTransactionCount(sender, any()) } answers {
        val height = Integer.decode(secondArg<DefaultBlockParameter>().value)
        reply(EthGetTransactionCount().apply { result = if (height >= 26) "0x5" else "0x4" })
    }
    every { ethGetBlockByNumber(any(), any()) } answers {
        val height = firstArg<DefaultBlockParameter>().value
        val full = secondArg<Boolean>()
        if (height == "0x20") onAnchorCheck()
        reply(
            EthBlock().apply {
                result = EthBlock.Block().apply {
                    when (height) {
                        "finalized", "0x20" -> {
                            setNumber("0x20")
                            hash = "0x" + "fa".repeat(32)
                            transactions = emptyList()
                        }
                        "0x1a" -> {
                            setNumber(height)
                            hash = blockId
                            transactions = if (full) listOf(candidate) else listOf(EthBlock.TransactionHash(replacement))
                        }
                        else -> error("Unexpected height")
                    }
                }
            }
        )
    }
    val receipt = EthGetTransactionReceipt().apply {
        result = TransactionReceipt().also {
            it.transactionHash = replacement
            it.blockHash = blockId
            it.status = status
            it.from = sender
            it.to = sender
            it.setBlockNumber("0x1a")
            it.setTransactionIndex("0x0")
            it.setGasUsed("0x5208")
            it.logs = emptyList()
        }
    }
    every { ethGetTransactionReceipt(replacement) } returns reply(receipt)
    return candidate
}

private inline fun <reified T : Response<*>> reply(response: T): Request<*, T> = mockk {
    every { send() } returns response
}

internal fun broadcastStorage(values: MutableMap<String, String> = mutableMapOf()): Preferences {
    val store = mockk<Preferences>()
    every { store.getString(any()) } answers { values[firstArg<String>()] }
    every { store.replaceStringsDurably(any(), any()) } answers {
        values.putAll(firstArg<Map<String, String>>())
        secondArg<Set<String>>().forEach(values::remove)
        true
    }
    return store
}

class WalletConnectBroadcastJournalTest {
    private val values = mutableMapOf<String, String>()
    private val store = broadcastStorage(values)
    private val pool = mockk<EthereumConnectionPool>()
    private val hash = "0x" + "ab".repeat(32)
    private val to = "0x" + "cd".repeat(20)
    private val sender = "0x" + "01".repeat(20)
    private val nonce = BigInteger.valueOf(4)
    private var now = 1_800_000_000_000L

    private fun entry(
        id: Long = 7,
        chain: String = "1",
        sender: Byte = 1,
        data: String = "00ff",
        toAddress: String = to,
        amount: Long = 8,
        topic: String = "synthetic-session",
        params: String = "fixture-data"
    ): WalletConnectBroadcastJournal.Entry {
        val request = sessionRequest(id, "eth_sendTransaction", params, "eip155:$chain", topic)
        val raw = RawTransaction.createTransaction(
            BigInteger.ONE, BigInteger.ONE, BigInteger.TEN, toAddress, BigInteger.valueOf(amount), data
        )
        val journal = WalletConnectBroadcastJournal(store, pool).also {
            it.receiptRetryMillis = 0
            it.phoneMillis = { now }
        }
        return journal.entry(request, chain, ByteArray(20) { sender }, raw)
    }

    @Test fun unresolvedPaymentMatchesAcrossSessionsButNotChainsSendersValuesOrCallData() = runBlocking {
        entry().reserve(hash)
        val duplicate = entry(id = 8, toAddress = to.uppercase(), topic = "second-session", data = "00FF")
        val error = runCatching { duplicate.recover() }.exceptionOrNull()
        assertEquals(hash, (error as EvmBroadcastUnknown).transactionHash)
        assertNull(entry(id = 8, chain = "2").recover())
        assertNull(entry(id = 8, sender = 2).recover())
        assertNull(entry(id = 8, amount = 9).recover())
        assertNull(entry(id = 8, data = "ff").recover())
        assertNull(entry(id = 8, toAddress = "0x" + "98".repeat(20)).recover())
        val stored = values.toString()
        for (privateInput in listOf("synthetic-session", "fixture-data", to)) assertFalse(stored.contains(privateInput))
    }

    @Test fun refusalReleasesBothKeysAndRelayDeliveryPreservesOnlyTheOriginalReply() = runBlocking {
        entry().reserve(hash)
        entry().complete(hash, accepted = false)
        assertTrue(values.isEmpty())
        entry().reserve(hash)
        entry().complete(hash, accepted = true)
        assertEquals(hash, entry().recover())
        entry().delivered(hash)
        assertNull(entry(id = 8).recover())
        val reused = runCatching { entry(params = "other").recover() }.exceptionOrNull()
        assertTrue(reused is WalletConnectRequestRejectedException)
    }

    @Test fun newRequestCannotClaimAnEarlierHashOrRepeatThePaymentDuringRecovery() = runBlocking {
        val web3 = mockk<Web3j>()
        val connection = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns web3
            every { service } returns mockk()
        }
        coEvery { pool.await("1") } returns connection
        every { web3.ethChainId() } returns mockk { every { send() } returns EthChainId().apply { result = "0x2" } }
        every { web3.ethGetTransactionByHash(hash) } returns mockk {
            every { send() } returns EthTransaction().apply {
                result = Transaction().also { it.hash = this@WalletConnectBroadcastJournalTest.hash }
            }
        }
        entry().reserve(hash)
        assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)
        every { web3.ethChainId() } returns mockk { every { send() } returns EthChainId().apply { result = "0x1" } }
        val duplicate = runCatching { entry(id = 8).recover() }.exceptionOrNull()
        assertTrue(duplicate is PreviousEvmSubmission)
        assertTrue(runCatching { entry(id = 8).recover() }.exceptionOrNull() is PreviousEvmSubmission)
        assertEquals(hash, entry().recover())
        entry(id = 8).delivered(hash)
        assertNull(entry(id = 9).recover())
        assertTrue(runCatching { entry(id = 8).recover() }.exceptionOrNull() is PreviousEvmSubmission)
    }

    @Test fun failedWriteOrCorruptionCannotAuthorizeSubmission() {
        val unavailable = entry()
        every { store.replaceStringsDurably(any(), any()) } returns false
        assertThrows(IllegalStateException::class.java) { unavailable.reserve(hash) }
        assertThrows(IllegalStateException::class.java) { runBlocking { unavailable.recover() } }
        every { store.getString(any()) } returns "damaged"
        assertThrows(IllegalStateException::class.java) { runBlocking { entry().recover() } }
    }

    @Test fun networkAcceptanceAloneCannotAllowAnotherSessionToResendAfterRelayLoss() = runBlocking {
        entry().reserve(hash)
        entry().complete(hash, accepted = true)
        val next = entry(id = 8, topic = "reconnected")
        assertTrue(runCatching { next.recover() }.exceptionOrNull() is PreviousEvmSubmission)
        assertTrue(runCatching { next.recover() }.exceptionOrNull() is PreviousEvmSubmission)
        assertEquals(hash, entry().recover())
    }

    @Test fun lateDeliveryCannotUnlockAnotherHashOrTurnAnOldLookupIntoApproval() = runBlocking {
        entry().reserve(hash)
        assertEquals(WalletConnectBroadcastJournal.Recovery(hash, false), entry().retained())
        entry().complete(hash, accepted = true)
        assertEquals(WalletConnectBroadcastJournal.Recovery(hash, true), entry().retained())
        val duplicate = entry(id = 8)
        assertEquals(WalletConnectBroadcastJournal.Recovery(hash, false), duplicate.retained())
        val next = "0x" + "ef".repeat(32)
        entry().delivered(next)
        assertEquals(hash, duplicate.retained()?.hash)
        entry().delivered(hash)
        assertNull(duplicate.retained())
        assertTrue(runCatching { duplicate.recover(hash) }.exceptionOrNull() is EvmBroadcastUnknown)
        entry(id = 9).reserve(next)
        entry(id = 9).complete(next, accepted = true)
        entry().delivered(hash)
        assertEquals(next, duplicate.retained()?.hash)
        assertTrue(runCatching { duplicate.recover(hash) }.exceptionOrNull() is EvmBroadcastUnknown)
        assertEquals(hash, entry().recover())
    }

    private fun node(): Web3j {
        val web3 = mockk<Web3j>()
        val connection = mockk<EthereumChainConnection> {
            coEvery { awaitWeb3j() } returns web3
            every { service } returns mockk()
        }
        coEvery { pool.await("1") } returns connection
        return web3
    }

    @Test fun finalizedCancellationOrRevertRetiresTheAttemptAndTheLookupRequestWithoutSigning() = runBlocking {
        val web3 = node()
        for (status in listOf("0x0", "0x1")) {
            values.clear()
            web3.cancellationFixture(sender, hash, status)
            entry().reserve(hash, nonce)
            val err = runCatching { entry(id = 8).recover(hash) }.exceptionOrNull()
            assertEquals(hash, (err as ReplacedEvmSubmission).hash)
            assertTrue(values.keys.none { it.startsWith("wc.evm.pending.") })
            for (id in listOf(7L, 8L)) {
                assertTrue(runCatching { entry(id).recover() }.exceptionOrNull() is ReplacedEvmSubmission)
                assertFalse(WalletConnectBroadcastJournal(store, pool).ownsSubmission("synthetic-session", id))
                assertThrows(EvmBroadcastUnknown::class.java) { entry(id).reserve(hash, nonce) }
            }
            assertNull(entry(id = 9).retained())
            assertNull(entry(id = 9).recover())
            val changedAmount = runCatching { entry(id = 7, amount = 10).recover() }.exceptionOrNull()
            assertTrue(changedAmount is WalletConnectRequestRejectedException)
        }
        verify(exactly = 0) { web3.ethSendRawTransaction(any()) }
    }

    @Test fun aLegacyRecordOrUntrustedNonceCannotAuthorizeAReplacement() = runBlocking {
        val web3 = node()
        web3.cancellationFixture(sender, hash)
        entry().reserve(hash)
        assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)
        entry().complete(hash, accepted = false)
        entry().reserve(hash, nonce)
        val key = values.keys.single { ".nonce." in it }
        val metadata = values.getValue(key)
        for (invalid in listOf("4", "3 " + metadata.substringAfter(' '), "", "2".repeat(500))) {
            values[key] = invalid
            assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)
            assertEquals(hash, entry(id = 8).retained()?.hash)
        }
        verify(exactly = 0) { web3.ethGetBlockByNumber(any(), any()) }
        entry().complete(hash, accepted = false)
        assertTrue(values.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { entry().reserve(hash, BigInteger.ONE.shiftLeft(64)) }
        assertTrue(values.isEmpty())
    }

    @Test fun aSuccessfulSpeedUpOrInconsistentReceiptNeverReleasesThePayment() = runBlocking {
        val web3 = node()
        val candidate = web3.cancellationFixture(sender, hash)
        entry().reserve(hash, nonce)
        candidate.to = to
        candidate.input = "0x00ff"
        candidate.setValue("0x8")
        assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)
        web3.cancellationFixture(sender, hash).blockHash = "0x" + "aa".repeat(32)
        assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)
        web3.cancellationFixture(sender, hash)
        every { web3.ethChainId() } returns reply(EthChainId().apply { result = "0x2" })
        assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)
        assertEquals(hash, entry(id = 8).retained()?.hash)
    }

    @Test fun aUsedNonceWithoutAReceiptClosesTheRequestOnlyOnceAScreenShowedThat() = runBlocking {
        val web3 = node()
        web3.cancellationFixture(sender, hash).setValue("0x8")
        every { web3.ethGetTransactionCount(sender, DefaultBlockParameterName.LATEST) } returns
            reply(EthGetTransactionCount().apply { result = "0x5" })
        entry().reserve(hash, nonce)

        for (id in listOf(7L, 8L)) {
            val told = runCatching { entry(id).recover() }.exceptionOrNull() as EvmSendUnverified
            assertEquals(hash, told.hash)
            assertEquals(id == 7L, told.ofThisRequest)
            UserScreen.restarts()
            assertEquals(hash, entry(id = 9).retained()?.hash)
        }
        // A receipt that shows up later still counts.
        every { web3.ethGetTransactionReceipt(hash) } returnsMany listOf(
            reply(EthGetTransactionReceipt()), reply(EthGetTransactionReceipt()), reply(EthGetTransactionReceipt()),
            reply(EthGetTransactionReceipt().apply { result = TransactionReceipt().also { it.transactionHash = hash } })
        )
        assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)

        every { web3.ethGetTransactionReceipt(hash) } returns reply(EthGetTransactionReceipt())
        assertTrue(runCatching { entry(id = 8).recover() }.exceptionOrNull() is EvmSendUnverified)
        UserScreen.showsOutcome(hash)
        assertTrue(values.keys.none { it.startsWith("wc.evm.pending.") })
        for (id in listOf(7L, 8L)) {
            assertTrue(runCatching { entry(id).recover() }.exceptionOrNull() is EvmSendUnverified)
            assertThrows(EvmBroadcastUnknown::class.java) { entry(id).reserve(hash, nonce) }
        }
        assertNull(entry(id = 9).recover())
        verify(exactly = 0) { web3.ethSendRawTransaction(any()) }
    }

    // The transaction waits behind another app's nonce, and that one was dropped: no node includes it any more.
    @Test fun aNonceThatIsNotReachedForADayClosesTheRequestOnlyOnceAScreenShowedThat() = runBlocking {
        val web3 = node()
        web3.cancellationFixture(sender, hash)
        val latest = EthGetTransactionCount()
        every { web3.ethGetTransactionCount(sender, DefaultBlockParameterName.LATEST) } returns reply(latest)
        every { web3.ethGetBlockByNumber(any(), any()) } throws java.io.IOException("no finalized block")
        for (signedNonce in listOf(nonce, null)) {
            values.clear()
            entry().reserve(hash, signedNonce)
            latest.result = "0x3"
            now += EVM_NONCE_GAP_MILLIS - 1
            assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)
            now += 1
            if (signedNonce != null) {
                // The nonce is the next one: the transaction can still be included.
                latest.result = "0x4"
                assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)
                latest.result = "0x3"
            }
            assertTrue(runCatching { entry(id = 8).recover() }.exceptionOrNull() is EvmSendUnverified)
            UserScreen.restarts()
            assertEquals(hash, entry(id = 9).retained()?.hash)

            val told = runCatching { entry().recover() }.exceptionOrNull() as EvmSendUnverified
            assertTrue(told.ofThisRequest)
            UserScreen.showsOutcome(hash)
            assertTrue(values.keys.none { it.startsWith("wc.evm.pending.") })
            assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmSendUnverified)
            assertNull(entry(id = 9).recover())
        }
        verify(exactly = 0) { web3.ethSendRawTransaction(any()) }
    }

    @Test fun aRequestOfAnEarlierVersionHasNoTimeAndWaitsForNoNonce() = runBlocking {
        val web3 = node()
        web3.cancellationFixture(sender, hash)
        every { web3.ethGetTransactionCount(sender, DefaultBlockParameterName.LATEST) } returns
            reply(EthGetTransactionCount().apply { result = "0x3" })
        every { web3.ethGetBlockByNumber(any(), any()) } throws java.io.IOException("no finalized block")
        entry().reserve(hash, nonce)
        val key = values.keys.single { ".time." in it }
        val time = values.getValue(key)
        for (lost in listOf(null, "", "damaged", time.replaceFirst("18", "19"), "9".repeat(20) + time.drop(13))) {
            values[key] = time
            assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmBroadcastUnknown)
            if (lost == null) values.remove(key) else values[key] = lost
            assertTrue(runCatching { entry().recover() }.exceptionOrNull() is EvmSendUnverified)
            UserScreen.restarts()
        }
        assertEquals(hash, entry(id = 8).retained()?.hash)
        // A refusal and an answer of the node leave no time behind.
        values[key] = time
        entry().complete(hash, accepted = false)
        assertTrue(values.isEmpty())
        entry().reserve(hash, nonce)
        entry().complete(hash, accepted = true)
        assertTrue(values.keys.none { ".time." in it || ".nonce." in it })
    }

    @Test fun aLateReplacementProofCannotClearANewerAttemptOrPublishTheEarlierHash() = runBlocking {
        val web3 = node()
        val other = "0x" + "9a".repeat(32)
        entry().reserve(hash, nonce)
        web3.cancellationFixture(sender, hash) {
            entry().complete(hash, accepted = true)
            entry().delivered(hash)
            entry(id = 9).reserve(other, nonce + BigInteger.ONE)
        }
        assertTrue(runCatching { entry(id = 8).recover(hash) }.isFailure)
        assertEquals(other, entry(id = 9).retained()?.hash)
        assertEquals(hash, entry().recover())
        assertTrue(runCatching { entry(id = 8).recover(hash) }.exceptionOrNull() is EvmBroadcastUnknown)
    }

    @Test fun failedReplacementPersistenceKeepsTheOriginalGuard() = runBlocking {
        val web3 = node()
        web3.cancellationFixture(sender, hash)
        entry().reserve(hash, nonce)
        every { store.replaceStringsDurably(any(), any()) } returns false
        val lookup = entry()
        assertTrue(runCatching { lookup.recover() }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { lookup.retained() }.isFailure)
        assertEquals(hash, entry(id = 8).retained()?.hash)
    }

    @Test fun staleAcknowledgementCannotRemoveAnotherAttempt() = runBlocking {
        val original = entry()
        original.reserve(hash)
        assertThrows(EvmBroadcastUnknown::class.java) { entry(id = 8).reserve(hash) }
        original.complete(hash, accepted = false)
        val next = "0x" + "cc".repeat(32)
        entry(id = 8).reserve(next)
        assertThrows(IllegalStateException::class.java) { original.complete(hash, accepted = true) }
        val error = runCatching { entry(id = 9).recover() }.exceptionOrNull()
        assertEquals(next, (error as EvmBroadcastUnknown).transactionHash)
    }
}
