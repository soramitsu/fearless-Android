package jp.co.soramitsu.walletconnect.impl.presentation

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumChainConnection
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRequestError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.response.EthChainId
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt
import org.web3j.protocol.core.methods.response.EthSendTransaction
import org.web3j.protocol.core.methods.response.EthTransaction
import org.web3j.protocol.core.methods.response.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt
import java.io.IOException

class EvmTransactionSenderTest {
    private val web3 = mockk<Web3j>()
    private val connection = mockk<EthereumChainConnection> {
        coEvery { awaitWeb3j() } returns web3
        every { service } returns mockk()
    }
    private val pool = mockk<EthereumConnectionPool> { coEvery { await("1") } returns connection }
    private val sender = PoolEvmTransactionSender(pool)
    private val signed = SignedRequest.Transaction("1", BYTES)

    private fun lookup(
        chain: String = "0x1",
        hash: String? = null,
        receipt: String? = null
    ) {
        every { web3.ethChainId() } returns mockk { every { send() } returns EthChainId().apply { result = chain } }
        every { web3.ethGetTransactionByHash(HASH) } returns mockk {
            every { send() } returns EthTransaction().apply {
                result = hash?.let { Transaction().apply { this.hash = it } }
            }
        }
        every { web3.ethGetTransactionReceipt(HASH) } returns mockk {
            every { send() } returns EthGetTransactionReceipt().apply {
                result = receipt?.let { TransactionReceipt().apply { transactionHash = it } }
            }
        }
    }

    @Test
    fun `matching node response returns the local hash without an extra lookup`() = runBlocking {
        every { web3.ethSendRawTransaction(BYTES) } returns mockk {
            every { send() } returns EthSendTransaction().apply { result = HASH }
        }
        assertEquals(HASH, sender.send(signed))
        verify(exactly = 0) { web3.ethGetTransactionByHash(any()) }
    }

    @Test
    fun `lost response recovers pending transaction on the same network`() = runBlocking {
        every { web3.ethSendRawTransaction(BYTES) } returns mockk { every { send() } throws IOException("timeout") }
        lookup(hash = HASH)
        assertEquals(HASH, sender.send(signed))
        verify(exactly = 1) { web3.ethGetTransactionByHash(HASH) }
        verify(exactly = 0) { web3.ethGetTransactionReceipt(any()) }
    }

    @Test
    fun `already known needs an exact match and can recover from a mined receipt`() = runBlocking {
        every { web3.ethSendRawTransaction(BYTES) } returns mockk {
            every { send() } returns EthSendTransaction().apply { error = Response.Error(-32_000, "already known") }
        }
        lookup(receipt = HASH)
        assertEquals(HASH, sender.send(signed))
        verify(exactly = 1) { web3.ethGetTransactionReceipt(HASH) }
    }

    @Test
    fun `uncertain outcome can be checked without another submission`() = runBlocking {
        every { web3.ethSendRawTransaction(BYTES) } returns mockk { every { send() } throws IOException("timeout") }
        lookup()
        val error = runCatching { sender.send(signed) }.exceptionOrNull()
        assertEquals(HASH, (error as EvmBroadcastUnknown).transactionHash)
        assertTrue(signed.needsLookup)
        lookup(hash = HASH)
        assertEquals(HASH, sender.send(signed))
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
    }

    @Test
    fun `disconnected pool preserves the uncertain status and the locally computed hash`() = runBlocking {
        signed.needsLookup = true
        coEvery { pool.await("1") } throws IOException("not connected")
        val error = runCatching { sender.send(signed) }.exceptionOrNull()
        assertEquals(HASH, (error as EvmBroadcastUnknown).transactionHash)
        assertTrue(signed.needsLookup)
        verify(exactly = 0) { web3.ethSendRawTransaction(any()) }
    }

    @Test
    fun `cancellation during broadcast leaves the next attempt in lookup mode`() = runBlocking {
        every { web3.ethSendRawTransaction(BYTES) } returns mockk {
            every { send() } throws CancellationException("screen left")
        }
        assertTrue(runCatching { sender.send(signed) }.exceptionOrNull() is CancellationException)
        assertTrue(signed.needsLookup)
        lookup(hash = HASH)
        assertEquals(HASH, sender.send(signed))
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
    }

    @Test
    fun `duplicate claim on another network is inconclusive`() = runBlocking {
        every { web3.ethSendRawTransaction(BYTES) } returns mockk {
            every { send() } returns EthSendTransaction().apply { error = Response.Error(-32_000, "already known") }
        }
        lookup(chain = "0x38", hash = HASH)
        assertTrue(runCatching { sender.send(signed) }.exceptionOrNull() is EvmBroadcastUnknown)
        verify(exactly = 0) { web3.ethGetTransactionByHash(any()) }
    }

    @Test
    fun `a foreign response and lookup hash cannot be returned to the dApp`() = runBlocking {
        every { web3.ethSendRawTransaction(BYTES) } returns mockk {
            every { send() } returns EthSendTransaction().apply { result = OTHER }
        }
        lookup(hash = OTHER)
        assertTrue(runCatching { sender.send(signed) }.exceptionOrNull() is EvmBroadcastUnknown)
        lookup(receipt = OTHER)
        assertTrue(runCatching { sender.send(signed) }.exceptionOrNull() is EvmBroadcastUnknown)
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
    }

    @Test
    fun `a node rejection alone is never reported as success`() = runBlocking {
        every { web3.ethSendRawTransaction(BYTES) } returns mockk {
            every { send() } returns EthSendTransaction().apply { error = Response.Error(-32_000, "insufficient funds") }
        }
        val error = runCatching { sender.send(signed) }.exceptionOrNull()
        assertTrue(error is EthereumRequestError)
        assertEquals("insufficient funds", error?.message)
        assertFalse(signed.needsLookup)
        verify(exactly = 0) { web3.ethGetTransactionByHash(any()) }
    }

    @Test
    fun `a nonce conflict still needs proof and never enables resubmission`() = runBlocking {
        every { web3.ethSendRawTransaction(BYTES) } returns mockk {
            every { send() } returns EthSendTransaction().apply { error = Response.Error(-32_000, "nonce too low") }
        }
        lookup()
        repeat(2) {
            assertTrue(runCatching { sender.send(signed) }.exceptionOrNull() is EvmBroadcastUnknown)
        }
        verify(exactly = 1) { web3.ethSendRawTransaction(BYTES) }
    }

    @Test
    fun `a veto before submission never contacts the node with signed bytes`() = runBlocking {
        val error = runCatching { sender.send(signed) { throw DappSigningPausedException() } }.exceptionOrNull()
        assertTrue(error is DappSigningPausedException)
        assertFalse(signed.needsLookup)
        verify(exactly = 0) { web3.ethSendRawTransaction(any()) }
    }

    @Test
    fun `pause arriving during the durable commit releases the reservation without a broadcast`() = runBlocking {
        val saved = mutableMapOf<String, String>()
        val raw = org.web3j.crypto.RawTransaction.createEtherTransaction(
            java.math.BigInteger.ONE, java.math.BigInteger.ONE, java.math.BigInteger.TEN,
            "0x" + "11".repeat(20), java.math.BigInteger.ONE
        )
        val request = sessionRequest(8L, "eth_sendTransaction", "[]", "eip155:1")
        val entry = WalletConnectBroadcastJournal(broadcastStorage(saved), pool).entry(request, "1", ByteArray(20), raw)
        val error = runCatching {
            sender.send(SignedRequest.Transaction("1", BYTES, entry)) {
                if (saved.isNotEmpty()) throw DappSigningPausedException()
            }
        }.exceptionOrNull()
        assertTrue(error is DappSigningPausedException)
        assertTrue(saved.isEmpty())
        verify(exactly = 0) { web3.ethSendRawTransaction(any()) }
    }

    @Test fun cachedSignatureUsesTheSameFinalizedRecoveryAndNeverSendsTwice() = runBlocking {
        val storage = broadcastStorage()
        val raw = org.web3j.crypto.RawTransaction.createEtherTransaction(
            java.math.BigInteger.ONE, java.math.BigInteger.ONE, java.math.BigInteger.TEN,
            "0x" + "11".repeat(20), java.math.BigInteger.ONE
        )
        val request = sessionRequest(8L, "eth_sendTransaction", "[]", "eip155:1")
        val entry = WalletConnectBroadcastJournal(storage, pool).entry(request, "1", ByteArray(20), raw)
        val transaction = SignedRequest.Transaction("1", BYTES, entry, java.math.BigInteger.valueOf(4))
        every { web3.ethSendRawTransaction(BYTES) } returns mockk { every { send() } throws IOException("lost response") }
        lookup()
        assertTrue(runCatching { sender.send(transaction) }.exceptionOrNull() is EvmBroadcastUnknown)
        web3.cancellationFixture("0x" + "00".repeat(20), HASH)
        repeat(2) {
            assertTrue(runCatching { sender.send(transaction) }.exceptionOrNull() is ReplacedEvmSubmission)
        }
        verify(exactly = 1) { web3.ethSendRawTransaction(BYTES) }
    }

    private companion object {
        const val BYTES = "0xdeadbeef"

        // Independently computed Keccak-256 of four binary bytes, not the UTF-8 spelling.
        const val HASH = "0xd4fd4e189132273036449fc9e11198c739161b4c0116a9a2dccdfa1c492006f1"
        const val OTHER = "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }
}
