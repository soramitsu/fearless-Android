package jp.co.soramitsu.common.utils

import jp.co.soramitsu.common.utils.IrohaAddressCodec.ErrorCode
import jp.co.soramitsu.common.utils.IrohaAddressCodec.IrohaAddressException
import org.bouncycastle.crypto.digests.Blake2bDigest

/** The data model of a ledger decides an account ID's bytes and the shape of a signed transaction. */
enum class IrohaDataModel(val version: Int) {
    /** An account ID holds the public key. */
    KEYED(4),

    /** An account ID commits to the public key, which a transaction states next to its signature. */
    COMMITTED(5)
}

/** Key suites of an account ID that this wallet knows by name. It holds and pays only Ed25519 accounts. */
enum class IrohaKeyAlgorithm(val curve: Int, val wireTag: Int, val publicKeyBytes: Int, val signatureBytes: Int) {
    ED25519(curve = 1, wireTag = 0, publicKeyBytes = 32, signatureBytes = 64),
    ML_DSA_65(curve = 2, wireTag = 4, publicKeyBytes = 1952, signatureBytes = 3309),
    SECP256K1(curve = 4, wireTag = 1, publicKeyBytes = 33, signatureBytes = 64),
    ML_DSA_87(curve = 16, wireTag = 11, publicKeyBytes = 2592, signatureBytes = 4627)
}

/** Account IDs of data model 5: `header · curve · BLAKE2b-384(preimage)` (iroha `specs/account_id_commitment.md`). */
object IrohaAccountId {
    const val BYTES = 50
    private const val DIGEST_BYTES = 48
    private const val SINGLE_HEADER = 0x04
    private const val SINGLE_KEY_TAG = 0x00
    private const val EXTENDED_KEY_TAG = 0x02
    private const val MAX_SHORT_KEY_BYTES = 0xff
    private const val NORM_VERSION = 2
    private const val CLASS_MASK = 0b11
    private val PERSONALIZATION = "iroha:acct:id:v1".toByteArray(Charsets.US_ASCII)
    private val HEX = Regex("0x(?:[0-9a-f]{2})*")

    enum class AccountClass { SINGLE, MULTISIG, PROTOCOL }

    /** What an ID says about its account. The key itself is not in it. */
    data class Info(
        val accountClass: AccountClass,
        /** Null for a shared account and for a suite this wallet cannot use. */
        val algorithm: IrohaKeyAlgorithm?
    )

    fun digest(preimage: ByteArray): ByteArray {
        val blake2b = Blake2bDigest(null, DIGEST_BYTES, null, PERSONALIZATION)
        blake2b.update(preimage, 0, preimage.size)
        return ByteArray(DIGEST_BYTES).also { blake2b.doFinal(it, 0) }
    }

    fun ed25519(publicKey: ByteArray): ByteArray {
        if (publicKey.size != IrohaKeyAlgorithm.ED25519.publicKeyBytes) throw IrohaAddressException(ErrorCode.ERR_INVALID_LENGTH)
        return single(IrohaKeyAlgorithm.ED25519.curve, publicKey)
    }

    fun single(curve: Int, publicKey: ByteArray): ByteArray {
        val key = if (publicKey.size <= MAX_SHORT_KEY_BYTES) {
            byteArrayOf(SINGLE_KEY_TAG.toByte(), curve.toByte(), publicKey.size.toByte())
        } else {
            byteArrayOf(EXTENDED_KEY_TAG.toByte(), curve.toByte(), (publicKey.size ushr Byte.SIZE_BITS).toByte(), publicKey.size.toByte())
        }
        return byteArrayOf(SINGLE_HEADER.toByte(), curve.toByte()) + digest(byteArrayOf(SINGLE_HEADER.toByte()) + key + publicKey)
    }

    /**
     * The ID of the account that data model 4 names `header · tag · curve · length · key`. The preimage is those bytes
     * with the new header, so an old address has one new ID and no old address can be read from a new one.
     */
    internal fun fromKeyed(keyed: ByteArray): ByteArray {
        val preimage = keyed.copyOf().also { it[0] = SINGLE_HEADER.toByte() }
        return byteArrayOf(SINGLE_HEADER.toByte(), keyed[2]) + digest(preimage)
    }

    @Suppress("ThrowsCount") // One code for each way an ID can be malformed, in the order the reference checks them.
    fun parse(id: ByteArray): Info {
        if (id.isEmpty()) throw IrohaAddressException(ErrorCode.ERR_INVALID_LENGTH)
        val header = id[0].toInt() and 0xff
        if (header and 1 == 1) throw IrohaAddressException(ErrorCode.ERR_UNEXPECTED_EXTENSION_FLAG)
        val classBits = header ushr 3 and CLASS_MASK
        val accountClass = AccountClass.entries.getOrNull(classBits)
            ?: throw IrohaAddressException(ErrorCode.ERR_UNKNOWN_ADDRESS_CLASS, classBits)
        val version = header ushr 5
        if (version != 0) throw IrohaAddressException(ErrorCode.ERR_INVALID_HEADER_VERSION, version)
        val norm = header ushr 1 and CLASS_MASK
        if (norm != NORM_VERSION) throw IrohaAddressException(ErrorCode.ERR_INVALID_NORM_VERSION, norm)
        if (id.size != BYTES) throw IrohaAddressException(ErrorCode.ERR_INVALID_LENGTH)
        // Only a single key names its curve. A curve this wallet does not know is still an account that can be shown.
        val curve = id[1].toInt() and 0xff
        if ((accountClass == AccountClass.SINGLE) != (curve != 0)) throw IrohaAddressException(ErrorCode.ERR_INVALID_CURVE_BYTE, curve)
        return Info(accountClass, IrohaKeyAlgorithm.entries.firstOrNull { it.curve == curve })
    }

    /** Reads the canonical hex form: `0x` and lowercase digits, nothing else. */
    fun parseHex(hex: String): Info {
        if (!HEX.matches(hex)) throw IrohaAddressException(ErrorCode.ERR_INVALID_HEX_ADDRESS)
        return parse(hex.drop(2).chunked(2).map { it.toInt(16).toByte() }.toByteArray())
    }
}
