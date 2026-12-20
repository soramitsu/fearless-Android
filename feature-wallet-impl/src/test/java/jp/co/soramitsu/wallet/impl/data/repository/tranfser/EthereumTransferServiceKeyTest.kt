package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import io.mockk.coEvery
import io.mockk.mockk
import java.math.BigDecimal
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRemoteSource
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Ethereum private key reaches the signer as bytes and is wiped on every way out of a transfer. */
class EthereumTransferServiceKeyTest {

    private val chain = WalletTestModels.chain(
        id = "ethereum",
        ecosystem = Ecosystem.Ethereum,
        assets = listOf(WalletTestModels.asset(id = "eth", chainId = "ethereum", precision = 18, isUtility = true))
    )
    private val transfer = Transfer(WalletTestModels.ETH_A, WalletTestModels.ETH_B, BigDecimal.ONE, chain.assets.single())

    // Synthetic bytes, never a real key.
    private val secret = ByteArray(32) { (it + 1).toByte() }
    private val privateKey = secret.copyOf()
    private val keypairs = mockk<KeypairProvider> {
        coEvery { getKeypairFor(chain, any()) } returns BaseKeypair(privateKey = privateKey, publicKey = ByteArray(64))
    }
    private val source = mockk<EthereumRemoteSource>()
    private var received: Any? = null
    private var receivedBytes: ByteArray? = null

    private fun recordKey(argument: Any?) {
        received = argument
        receivedBytes = (argument as? ByteArray)?.copyOf()
    }

    @Test
    fun `a sent transfer gets the key as bytes and wipes it afterwards`(): Unit = runBlocking {
        coEvery { source.performTransfer(chain, transfer, any()) } answers {
            recordKey(thirdArg<Any?>())
            Result.success("0xhash")
        }

        EthereumTransferService(chain, source, keypairs).transfer(transfer)

        assertTrue("the signer must get bytes, never a string", received is ByteArray)
        assertArrayEquals(secret, receivedBytes)
        assertWiped()
    }

    @Test
    fun `a refused transfer still wipes the key`(): Unit = runBlocking {
        coEvery { source.performTransfer(chain, transfer, any()) } answers {
            recordKey(thirdArg<Any?>())
            Result.failure(IllegalStateException("Payment sender changed"))
        }

        val failure = runCatching { EthereumTransferService(chain, source, keypairs).transfer(transfer) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertWiped()
    }

    @Test
    fun `a cancelled transfer still wipes the key`(): Unit = runBlocking {
        coEvery { source.performTransfer(chain, transfer, any()) } answers {
            recordKey(thirdArg<Any?>())
            throw CancellationException("left the screen")
        }

        val failure = runCatching { EthereumTransferService(chain, source, keypairs).transfer(transfer) }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertWiped()
    }

    private fun assertWiped() {
        assertTrue("the key bytes must be zero once the transfer returns", privateKey.all { it == 0.toByte() })
        val bytes = received as? ByteArray
        assertTrue("the signer's bytes must be the wiped array", bytes == null || bytes.all { it == 0.toByte() })
    }
}
