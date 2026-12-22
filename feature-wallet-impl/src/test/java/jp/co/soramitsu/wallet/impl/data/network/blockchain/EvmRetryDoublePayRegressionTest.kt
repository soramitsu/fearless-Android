package jp.co.soramitsu.wallet.impl.data.network.blockchain

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.math.BigDecimal
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumChainConnection
import jp.co.soramitsu.runtime.multiNetwork.connection.EVMConnection
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.testshared.network.DroppingServer
import jp.co.soramitsu.testshared.network.DroppingServer.Reply
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.data.network.blockchain.balance.InMemoryPreferences
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.web3j.crypto.Credentials
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.response.EthBlock
import org.web3j.protocol.core.methods.response.EthChainId
import org.web3j.protocol.core.methods.response.EthEstimateGas
import org.web3j.protocol.core.methods.response.EthGetTransactionCount
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt
import org.web3j.protocol.core.methods.response.EthTransaction
import org.web3j.protocol.http.HttpService
import org.web3j.utils.Numeric

/**
 * Defect 4: after a send whose outcome is unknown, a retry with an edited amount (or a MAX recalculated) used to
 * take a fresh pending nonce and pay again. Written against the API of 05b432b9d so it runs on both versions.
 */
class EvmRetryDoublePayRegressionTest {
    private val credentials = Credentials.create(PRIVATE_KEY)
    private val web3j = mockk<Web3j>()
    private val service = mockk<HttpService>()
    private val connection = mockk<EthereumChainConnection>()
    private val pool = mockk<EthereumConnectionPool>()
    private val journal = EvmSendJournal(InMemoryPreferences(), pool, mockk(relaxed = true))
    private val source = EthereumRemoteSource(pool, journal)
    private val chain: Chain = WalletTestModels.chain(id = CHAIN_ID, name = "Ethereum", ecosystem = Ecosystem.Ethereum)
    private val asset: Asset = WalletTestModels.asset(id = "ETH", chainId = CHAIN_ID, precision = 2, isUtility = true, type = ChainAssetType.Normal)
        .copy(chainName = "Ethereum")

    init {
        every { connection.web3j } returns web3j
        coEvery { connection.awaitWeb3j() } returns web3j
        every { connection.service } returns service
        coEvery { pool.await(CHAIN_ID) } returns connection
        every { web3j.ethGetBlockByNumber(DefaultBlockParameterName.LATEST, false) } returns request(
            EthBlock().apply { result = EthBlock.Block().apply { baseFeePerGas = "0xa" } }
        )
        every { service.send(any(), MaxPriorityFeePerGas::class.java) } answers { MaxPriorityFeePerGas().apply { result = "0x2" } }
        every { web3j.ethGetTransactionCount(credentials.address, any()) } returns request(
            EthGetTransactionCount().apply { result = "0x9" }
        )
        every { web3j.ethEstimateGas(any()) } returns request(EthEstimateGas().apply { result = "0x5208" })
        every { web3j.ethChainId() } returns request(EthChainId().apply { result = "0x1" })
        // The node never answers a broadcast and knows nothing yet: every outcome stays unknown.
        every { web3j.ethSendRawTransaction(any()) } throws java.io.IOException("timeout")
        every { web3j.ethGetTransactionByHash(any()) } returns request(EthTransaction())
        every { web3j.ethGetTransactionReceipt(any()) } returns request(EthGetTransactionReceipt())
    }

    @Test
    fun shouldNotBroadcastAnEditedAmount_whenTheFirstSendIsUnknown(): Unit = runBlocking {
        val first = transfer(BigDecimal("12.34"))
        assertTrue(source.performTransfer(chain, first, key()).exceptionOrNull() is EvmBroadcastUnknown)

        val edited = source.performTransfer(chain, transfer(BigDecimal("12.35")), key())

        assertTrue(edited.isFailure)
        verify(exactly = 1) { web3j.ethSendRawTransaction(any()) }
    }

    @Test
    fun shouldNotBroadcastAnotherRecipient_whenTheFirstSendIsUnknown(): Unit = runBlocking {
        assertTrue(source.performTransfer(chain, transfer(BigDecimal("12.34")), key()).exceptionOrNull() is EvmBroadcastUnknown)

        val other = source.performTransfer(chain, transfer(BigDecimal("12.34"), OTHER_RECIPIENT), key())

        assertTrue(other.isFailure)
        verify(exactly = 1) { web3j.ethSendRawTransaction(any()) }
    }

    // The payment landed. Of the endpoint's servers one has its nonce and none has its receipt yet.
    @Test
    fun shouldNotPayAgain_whenTheNonceWasUsedAndNoReceiptIsFound(): Unit = runBlocking {
        val first = source.performTransfer(chain, transfer(BigDecimal("12.34")), key()).exceptionOrNull() as EvmBroadcastUnknown
        every { web3j.ethGetTransactionCount(credentials.address, any()) } returns request(
            EthGetTransactionCount().apply { result = "0xa" }
        )

        val again = source.performTransfer(chain, transfer(BigDecimal("12.34")), key()).exceptionOrNull()

        verify(exactly = 1) { web3j.ethSendRawTransaction(any()) }
        assertEquals(first.transactionHash, (again as PriorSendUnverified).transactionHash)
        UserScreen.showsOutcome(first.transactionHash)
        assertTrue(source.performTransfer(chain, transfer(BigDecimal("12.34")), key()).exceptionOrNull() is EvmBroadcastUnknown)
        verify(exactly = 2) { web3j.ethSendRawTransaction(any()) }
    }

    @Test
    fun shouldHoldThePayment_whenItsAnswerIsLostAndTheNodeRefusesACopy(): Unit = runBlocking {
        // The node counts the payment it took, so a copy of it has too little left: that refusal must not reach the app.
        val refusal = """{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"insufficient funds for gas * price + value"}}"""
        DroppingServer({ _, body -> "eth_sendRawTransaction" in body }, { _, _ -> Reply(200, """{"jsonrpc":"2.0","id":0,"result":"0x1"}""") }) {
            Reply(200, refusal)
        }.use { server ->
            val http = EVMConnection.HTTP(server.url) {}
            every { web3j.ethSendRawTransaction(any()) } answers { http.web3j.also { it.ethChainId().send() }.ethSendRawTransaction(firstArg()) }

            assertTrue(source.performTransfer(chain, transfer(BigDecimal("12.34")), key()).exceptionOrNull() is EvmBroadcastUnknown)
            assertTrue(source.performTransfer(chain, transfer(BigDecimal("12.35")), key()).isFailure)

            assertEquals(1, server.submissions.size)
            http.close()
        }
    }

    private fun transfer(amount: BigDecimal, recipient: String = RECIPIENT) =
        Transfer(credentials.address, recipient, amount, asset, BigDecimal("0.0000252"))

    private fun key() = Numeric.hexStringToByteArray(PRIVATE_KEY)

    private inline fun <reified T : Response<*>> request(response: T): Request<*, T> = mockk {
        every { send() } returns response
    }

    private companion object {
        const val CHAIN_ID = "1"
        const val PRIVATE_KEY = "0x4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318"
        const val RECIPIENT = "0x3333333333333333333333333333333333333333"
        const val OTHER_RECIPIENT = "0x4444444444444444444444444444444444444444"
    }
}
