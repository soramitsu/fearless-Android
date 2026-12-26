package jp.co.soramitsu.core.extrinsic.keypair_provider

import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.core.models.IChain
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.fearless_utils.encrypt.keypair.Keypair
import jp.co.soramitsu.fearless_utils.encrypt.keypair.substrate.Sr25519Keypair
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock

/** Each caller owns the keypair it gets, so wiping it never reaches another caller. */
class SingleKeypairProviderTest {
    private val chain = mock<IChain>()

    @Test
    fun `wiping one caller's key leaves the next caller's key intact`() = runBlocking {
        val original = ByteArray(32) { (it + 1).toByte() }
        val provider = SingleKeypairProvider(BaseKeypair(original.copyOf(), ByteArray(64) { 7 }), CryptoType.ECDSA)

        val first = provider.getKeypairFor(chain, ByteArray(20))
        first.privateKey.fill(0)
        val second = provider.getKeypairFor(chain, ByteArray(20))

        assertArrayEquals(original, second.privateKey)
        assertTrue(first.privateKey !== second.privateKey)
    }

    @Test
    fun `an sr25519 copy keeps its type and nonce`() = runBlocking {
        val nonce = ByteArray(32) { 3 }
        val provider = SingleKeypairProvider(Sr25519Keypair(ByteArray(32) { 1 }, ByteArray(32) { 2 }, nonce), CryptoType.SR25519)

        val first: Keypair = provider.getKeypairFor(chain, ByteArray(32))
        (first as Sr25519Keypair).nonce.fill(0)
        val second = provider.getKeypairFor(chain, ByteArray(32))

        assertTrue(second is Sr25519Keypair)
        assertArrayEquals(ByteArray(32) { 3 }, (second as Sr25519Keypair).nonce)
    }
}
