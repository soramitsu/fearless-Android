// Key, ciphertext and digest sizes of the two key agreements.
@file:Suppress("MagicNumber")

package jp.co.soramitsu.irohaconnect.impl.protocol

/**
 * The key agreement of a session. A ledger of data model 4, as SORA Nexus and Taira are now, uses X25519, and the
 * approval names the account, whose address holds its key. A ledger of data model 5 uses ML-KEM-768, and the approval
 * also carries the account's key, because the address no longer holds it (iroha `specs/account_id_commitment.md`,
 * section 6.4).
 */
internal enum class IrohaConnectAgreement(
    val appKeyBytes: Int,
    val walletShareBytes: Int,
    sidPrefix: String,
    saltPrefix: String
) {
    X25519(32, 32, "iroha-connect|sid|", "iroha-connect|salt|"),
    ML_KEM_768(1184, 1088, "iroha-connect|sid|ml-kem-768|", "iroha-connect|salt|ml-kem-768|");

    private val sidPrefixBytes = sidPrefix.toByteArray(Charsets.US_ASCII)
    private val saltPrefixBytes = saltPrefix.toByteArray(Charsets.US_ASCII)

    /** blake2b-256(prefix || NetworkId || app_pk || nonce): the sid binds the key agreement, network and app key. */
    fun sessionId(
        networkIdBytes: ByteArray,
        appPublicKey: ByteArray,
        nonce: ByteArray
    ): ByteArray =
        IrohaConnectCrypto.blake2b256(NoritoBytes.concat(sidPrefixBytes, networkIdBytes, appPublicKey, nonce))

    /** Whether the app's key can be used at all: an ML-KEM key must be the canonical encoding of its coefficients. */
    fun isUsableAppKey(publicKey: ByteArray): Boolean {
        val filled = publicKey.size == appKeyBytes && publicKey.any { it.toInt() != 0 }
        return filled && (this == X25519 || IrohaConnectCrypto.isMlKem768PublicKey(publicKey))
    }

    /**
     * Agrees the session's keys with the app's public key. [entropy] is for the protocol vectors only: the X25519
     * private key, or the ML-KEM encapsulation coins. The wallet passes none and draws fresh ones for each session.
     */
    fun agree(
        appPublicKey: ByteArray,
        sidBytes: ByteArray,
        entropy: ByteArray? = null
    ): IrohaConnectSessionShare {
        val coins = entropy?.copyOf() ?: IrohaConnectCrypto.randomBytes(IrohaConnectCrypto.KEY_BYTES)
        var secret: ByteArray? = null
        try {
            val share = if (this == ML_KEM_768) {
                val encapsulated = IrohaConnectCrypto.mlKem768Encapsulate(appPublicKey, coins)
                secret = encapsulated.second
                encapsulated.first
            } else {
                secret = x25519Secret(coins, appPublicKey)
                IrohaConnectCrypto.x25519PublicKey(coins)
            }
            val salt = IrohaConnectCrypto.blake2b256(NoritoBytes.concat(saltPrefixBytes, sidBytes))
            return IrohaConnectSessionShare(
                share,
                IrohaConnectDirectionKeys(
                    appKey = IrohaConnectCrypto.hkdfSha256(secret, salt, K_APP, 32),
                    walletKey = IrohaConnectCrypto.hkdfSha256(secret, salt, K_WALLET, 32)
                )
            )
        } finally {
            coins.fill(0)
            secret?.fill(0)
        }
    }

    private fun x25519Secret(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        val shared = IrohaConnectCrypto.x25519SharedSecret(privateKey, publicKey)
        try {
            return IrohaConnectCrypto.hkdfSha256(shared, X25519_HKDF_SALT, X25519_HKDF_INFO, 32)
        } finally {
            shared.fill(0)
        }
    }

    private companion object {
        val K_APP = "iroha-connect|k_app".toByteArray(Charsets.US_ASCII)
        val K_WALLET = "iroha-connect|k_wallet".toByteArray(Charsets.US_ASCII)
        val X25519_HKDF_SALT = "iroha:x25519:hkdf:v1".toByteArray(Charsets.US_ASCII)
        val X25519_HKDF_INFO = "iroha:x25519:session-key".toByteArray(Charsets.US_ASCII)
    }
}

/** What the wallet adds to the key agreement (its X25519 public key or its ML-KEM ciphertext), and the agreed keys. */
internal class IrohaConnectSessionShare(val walletShare: ByteArray, val keys: IrohaConnectDirectionKeys)

/** Per-direction ChaCha20-Poly1305 keys of an approved session. */
internal class IrohaConnectDirectionKeys(val appKey: ByteArray, val walletKey: ByteArray) {
    fun wipe() {
        appKey.fill(0)
        walletKey.fill(0)
    }
}
