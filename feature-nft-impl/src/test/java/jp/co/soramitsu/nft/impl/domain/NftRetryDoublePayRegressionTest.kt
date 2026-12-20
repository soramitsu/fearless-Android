package jp.co.soramitsu.nft.impl.domain

import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.common.data.Keypair
import jp.co.soramitsu.common.data.secrets.v3.EthereumSecrets
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.nft.domain.models.NFT
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumChainConnection
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmSendJournal
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.web3j.crypto.TransactionDecoder
import org.web3j.protocol.Web3j
import org.web3j.protocol.http.HttpService
import java.io.IOException
import java.math.BigInteger
import jp.co.soramitsu.core.models.Asset as ChainAsset

/**
 * Defect 3: an NFT send whose reply was lost took the pending nonce again on retry, so a holder of several ERC-1155
 * copies (or of another token) paid once more. The node here pools every broadcast but never answers it.
 * Written against the API of 05b432b9d; only [retryTestInteractor] differs between the two versions.
 */
class NftRetryDoublePayRegressionTest {
    private val broadcasts = mutableListOf<String>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val buffer = Buffer()
        chain.request().body!!.writeTo(buffer)
        val request = JsonParser.parseString(buffer.readUtf8()).asJsonObject
        val params = request.getAsJsonArray("params")
        val result = when (request.get("method").asString) {
            "eth_getTransactionCount" -> {
                // Every broadcast reached the pool: only the pending count moves.
                val pending = params[1].asString == "pending"
                "\"0x" + (7 + if (pending) synchronized(broadcasts) { broadcasts.size } else 0).toString(16) + "\""
            }
            "eth_estimateGas" -> "\"0x5208\""
            "eth_getBlockByNumber" -> "{\"baseFeePerGas\":\"0x3b9aca00\"}"
            "eth_maxPriorityFeePerGas" -> "\"0x77359400\""
            "eth_chainId" -> "\"0x1\""
            "eth_getTransactionByHash", "eth_getTransactionReceipt" -> "null"
            "eth_sendRawTransaction" -> {
                synchronized(broadcasts) { broadcasts += params[0].asString }
                throw IOException("reply lost")
            }
            else -> error("Unexpected RPC method: ${request.get("method")}")
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("{\"jsonrpc\":\"2.0\",\"id\":${request.get("id")},\"result\":$result}".toResponseBody("application/json".toMediaType()))
            .build()
    }.build()
    private val service = HttpService("https://rpc.invalid", client, false)
    private val web3 = Web3j.build(service)
    private val config = mockk<ChainAsset> {
        every { isUtility } returns true
        every { precision } returns 18
    }
    private val chain = mockk<Chain> {
        every { id } returns "1"
        every { assets } returns listOf(config)
        every { ecosystem } returns Ecosystem.Ethereum
        every { externalApi } returns null
    }
    private val connection = mockk<EthereumChainConnection> {
        every { this@mockk.chain } returns this@NftRetryDoublePayRegressionTest.chain
        every { web3j } returns web3
        every { this@mockk.service } returns this@NftRetryDoublePayRegressionTest.service
        coEvery { awaitWeb3j() } returns web3
    }
    private val wallet = mockk<MetaAccount> {
        every { id } returns 7
        every { chainAccounts } returns emptyMap()
        every { ethereumAddress } returns ByteArray(20) { 0x11 }
    }
    private val accounts = mockk<AccountRepository> {
        coEvery { getSelectedMetaAccount() } returns wallet
        coEvery { getEthereumSecrets(7) } answers {
            EthereumSecrets(ethereumKeypair = Keypair(ByteArray(64), ByteArray(32).apply { this[31] = 1 }))
        }
    }
    private val chains = mockk<ChainsRepository> { coEvery { getChain("1") } returns chain }
    private val pool = mockk<EthereumConnectionPool> {
        every { getOrNull("1") } returns connection
        coEvery { await("1") } returns connection
    }
    private val interactor = retryTestInteractor(accounts, chains, pool, EvmSendJournal(nftJournalStorage(), pool, mockk(relaxed = true)))

    @After
    fun closeRpcClient() {
        web3.shutdown()
        service.close()
    }

    @Test
    fun shouldNeverSignASecondNonce_whenTheSameErc1155TransferIsRetried(): Unit = runBlocking {
        val token = token("ERC1155", BigInteger.ONE)
        assertTrue(interactor.send(token, RECEIVER, true).isFailure)

        interactor.send(token, RECEIVER, true)

        assertEquals(1, signedNonces().size)
    }

    @Test
    fun shouldNotSendAnotherToken_whenTheFirstSendIsUnknown(): Unit = runBlocking {
        assertTrue(interactor.send(token("ERC721", BigInteger.ONE), RECEIVER, true).isFailure)

        val other = interactor.send(token("ERC721", BigInteger.TWO), OTHER_RECEIVER, true)

        assertTrue(other.isFailure)
        assertEquals(1, broadcasts.size)
    }

    private fun signedNonces() =
        synchronized(broadcasts) { broadcasts.map { TransactionDecoder.decode(it).nonce }.toSet() }

    private fun token(type: String, id: BigInteger) = mockk<NFT> {
        every { chainId } returns "1"
        every { tokenType } returns type
        every { tokenId } returns id
        every { contractAddress } returns CONTRACT
    }

    private companion object {
        val CONTRACT = "0x" + "22".repeat(20)
        val RECEIVER = "0x" + "33".repeat(20)
        val OTHER_RECEIVER = "0x" + "44".repeat(20)
    }
}
