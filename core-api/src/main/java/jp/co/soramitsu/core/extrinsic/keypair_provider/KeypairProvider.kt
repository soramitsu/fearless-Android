package jp.co.soramitsu.core.extrinsic.keypair_provider

import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.core.models.IChain
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.fearless_utils.encrypt.keypair.Keypair
import jp.co.soramitsu.fearless_utils.encrypt.keypair.ethereum.Bip32ExtendedKeyPair
import jp.co.soramitsu.fearless_utils.encrypt.keypair.substrate.KeypairWithSeed
import jp.co.soramitsu.fearless_utils.encrypt.keypair.substrate.Sr25519Keypair

interface KeypairProvider {
    suspend fun getCryptoTypeFor(chain: IChain, accountId: ByteArray): CryptoType

    /**
     * A keypair the caller owns: no other caller holds the same arrays, so the caller may wipe
     * the private key once it has signed.
     */
    suspend fun getKeypairFor(chain: IChain, accountId: ByteArray): Keypair
}

class SingleKeypairProvider(
    private val keypair: Keypair,
    private val cryptoType: CryptoType
) : KeypairProvider {
    override suspend fun getCryptoTypeFor(chain: IChain, accountId: ByteArray): CryptoType = cryptoType

    // A copy per call: a caller that wipes its key after signing must not wipe it for the next caller.
    override suspend fun getKeypairFor(chain: IChain, accountId: ByteArray): Keypair = keypair.ownedCopy()
}

internal fun Keypair.ownedCopy(): Keypair = when (this) {
    is Sr25519Keypair -> Sr25519Keypair(privateKey.copyOf(), publicKey.copyOf(), nonce.copyOf())
    is KeypairWithSeed -> KeypairWithSeed(seed.copyOf(), privateKey.copyOf(), publicKey.copyOf())
    is Bip32ExtendedKeyPair -> Bip32ExtendedKeyPair(privateKey.copyOf(), publicKey.copyOf(), chaincode.copyOf())
    else -> BaseKeypair(privateKey.copyOf(), publicKey.copyOf())
}
