// The CRC-16/CCITT-FALSE checksum of Iroha hash literals.
// Infix bit operations keep explicit grouping.
@file:Suppress("MagicNumber", "UnnecessaryParentheses")

package jp.co.soramitsu.irohaconnect.impl.protocol

import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.IrohaDataModel

/**
 * The exact identity of one Iroha network: the marked 32-byte hash of its genesis header, written as the
 * checksummed literal `hash:<64 uppercase hex>#<CRC-16/CCITT-FALSE>` (iroha-js `NetworkId`).
 */
internal class IrohaNetworkId private constructor(private val value: ByteArray, val literal: String) {

    fun toBytes(): ByteArray = value.copyOf()

    override fun equals(other: Any?): Boolean = other is IrohaNetworkId && other.value.contentEquals(value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = literal

    companion object {
        const val BYTES = 32
        private val LITERAL = Regex("^hash:([0-9A-F]{64})#([0-9A-F]{4})$")

        /** Parses one exact canonical literal, or returns null. */
        fun parse(literal: String): IrohaNetworkId? {
            val match = LITERAL.matchEntire(literal) ?: return null
            val bytes = IrohaConnectEncoding.unhex(match.groupValues[1])
            if (!isMarked(bytes)) return null
            return fromBytes(bytes).takeIf { it.literal == literal }
        }

        fun fromBytes(bytes: ByteArray): IrohaNetworkId {
            require(isMarked(bytes)) { "NetworkId must be 32 marked hash bytes" }
            val body = IrohaConnectEncoding.hex(bytes).uppercase()
            return IrohaNetworkId(bytes.copyOf(), "hash:$body#${hashLiteralCrc("hash", body)}")
        }

        fun isMarked(bytes: ByteArray): Boolean = bytes.size == BYTES && (bytes[BYTES - 1].toInt() and 1) == 1

        private fun hashLiteralCrc(tag: String, body: String): String {
            var crc = 0xffff
            "$tag:$body".toByteArray(Charsets.UTF_8).forEach { byte ->
                crc = crc xor ((byte.toInt() and 0xff) shl 8)
                repeat(8) {
                    crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xffff else (crc shl 1) and 0xffff
                }
            }
            return crc.toString(16).uppercase().padStart(4, '0')
        }
    }
}

/** One network a dApp can pair with: its NetworkId, its own Torii root and its I105 address prefix. */
internal data class IrohaConnectProfile(
    val network: IrohaConnectNetwork,
    val chainId: String,
    val toriiBaseUrl: String,
    val networkId: IrohaNetworkId,
    val networkPrefix: Int,
    val dataModel: IrohaDataModel,
    val nativeAssetDefinition: String,
    /** A ledger identity alone cannot attest a deployed, verified Connect relay. */
    val pairingAvailable: Boolean
) {
    /** The ledger's data model fixes the key agreement, so nothing in a link or a frame can change it. */
    val agreement: IrohaConnectAgreement =
        if (dataModel == IrohaDataModel.COMMITTED) IrohaConnectAgreement.ML_KEM_768 else IrohaConnectAgreement.X25519
}

internal enum class IrohaConnectNetwork { TAIRA, NEXUS }

internal object IrohaConnectProfiles {
    val TAIRA_NETWORK_ID = UniversalWalletRegistry.taira.networkId

    val taira = profile(IrohaConnectNetwork.TAIRA, UniversalWalletRegistry.taira, pairingAvailable = true)

    // The public relay exposes /v1/connect/ws. Check the pinned account capabilities before sending a token.
    val nexus = profile(IrohaConnectNetwork.NEXUS, UniversalWalletRegistry.nexus, pairingAvailable = true)

    val all = listOf(taira, nexus)

    private fun profile(
        network: IrohaConnectNetwork,
        ledger: UniversalWalletRegistry.IrohaNetwork,
        pairingAvailable: Boolean
    ) = IrohaConnectProfile(
        network = network,
        chainId = ledger.chainId,
        toriiBaseUrl = requireNotNull(ledger.toriiBaseUrl),
        networkId = requireNotNull(IrohaNetworkId.parse(ledger.networkId)),
        networkPrefix = ledger.chainDiscriminant,
        dataModel = ledger.dataModel,
        nativeAssetDefinition = requireNotNull(ledger.nativeAsset).id,
        pairingAvailable = pairingAvailable
    )

    fun forNetworkId(networkId: IrohaNetworkId): IrohaConnectProfile? = all.singleOrNull { it.networkId == networkId }

    fun forPrefix(prefix: Int): IrohaConnectProfile? = all.singleOrNull { it.networkPrefix == prefix }

    fun assetSymbol(prefix: Int, definition: String): String? =
        if (forPrefix(prefix)?.nativeAssetDefinition == definition) "XOR" else null
}
