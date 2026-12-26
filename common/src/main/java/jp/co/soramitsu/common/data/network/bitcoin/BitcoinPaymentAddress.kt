package jp.co.soramitsu.common.data.network.bitcoin

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes.Network
import java.math.BigInteger
import java.security.MessageDigest

/** A checked payment destination. Wallet inputs and change remain native P2WPKH. */
class BitcoinPaymentAddress private constructor(
    val address: String,
    val type: Type,
    internal val script: ByteArray
) {
    /** Serialized output sizes include amount and CompactSize. Preserve the wallet's 330 sat witness floor. */
    enum class Type(val outputBytes: Int, val dustSats: Long) {
        P2PKH(34, 546), P2SH(32, 540), P2WPKH(31, 330), P2WSH(43, 330), P2TR(43, 330)
    }

    companion object {
        private const val BASE58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        private const val BECH32 = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
        private const val BECH32M_CHECKSUM = 0x2bc830a3
        private val generators = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

        /** Decode once for the selected network. Only witness addresses are case-insensitive. */
        fun decode(address: String, network: Network): BitcoinPaymentAddress {
            val value = address.trim()
            return when (value.length) {
                in 25..35 -> legacy(value, network)
                42, 62 -> witness(value, network)
                else -> throw IllegalArgumentException("Unsupported Bitcoin address length")
            }
        }

        private fun legacy(value: String, network: Network): BitcoinPaymentAddress {
            val radix = BigInteger.valueOf(58)
            val number = value.fold(BigInteger.ZERO) { acc, char ->
                val digit = BASE58.indexOf(char)
                require(digit >= 0)
                acc * radix + BigInteger.valueOf(digit.toLong())
            }
            val bytes = ByteArray(value.takeWhile { it == '1' }.length) +
                number.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
            require(bytes.size == 25)
            val sha = MessageDigest.getInstance("SHA-256")
            val checksum = sha.digest(sha.digest(bytes.copyOf(21))).copyOf(4)
            require(checksum.contentEquals(bytes.copyOfRange(21, 25)))
            val hash = bytes.copyOfRange(1, 21)
            val mainnet = network == Network.Mainnet
            return when (bytes[0].toInt() and 255) {
                (if (mainnet) 0 else 111) -> BitcoinPaymentAddress(value, Type.P2PKH,
                    byteArrayOf(0x76, 0xa9.toByte(), 20) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte()))
                (if (mainnet) 5 else 196) -> BitcoinPaymentAddress(value, Type.P2SH,
                    byteArrayOf(0xa9.toByte(), 20) + hash + byteArrayOf(0x87.toByte()))
                else -> throw IllegalArgumentException("Bitcoin address version does not match network")
            }
        }

        private fun witness(value: String, network: Network): BitcoinPaymentAddress {
            require(value.all { it.code in 33..126 } && (value == value.lowercase() || value == value.uppercase()))
            val normalized = value.lowercase()
            val hrp = if (network == Network.Mainnet) "bc" else "tb"
            require(normalized.startsWith(hrp + "1"))
            val words = normalized.drop(3).map { BECH32.indexOf(it).also { index -> require(index >= 0) } }
            val version = words.first()
            require(version == 0 || version == 1 && value.length == 62)
            val expanded = hrp.map { it.code shr 5 } + 0 + hrp.map { it.code and 31 }
            var checksum = 1
            (expanded + words).forEach { word ->
                val top = checksum ushr 25
                checksum = ((checksum and 0x1ffffff) shl 5) xor word
                generators.forEachIndexed { index, generator ->
                    if (((top ushr index) and 1) != 0) checksum = checksum xor generator
                }
            }
            require(checksum == if (version == 0) 1 else BECH32M_CHECKSUM)
            val payload = words.subList(1, words.size - 6)
            val program = ByteArray(payload.size * 5 / 8)
            var buffer = 0
            var bits = 0
            var index = 0
            for (word in payload) {
                buffer = (buffer shl 5) or word
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    program[index++] = (buffer ushr bits).toByte()
                }
            }
            require(bits < 5 && buffer and ((1 shl bits) - 1) == 0)
            val type = when {
                version == 1 -> Type.P2TR
                program.size == 32 -> Type.P2WSH
                else -> Type.P2WPKH
            }
            return BitcoinPaymentAddress(normalized, type, byteArrayOf(if (version == 1) 0x51 else 0, program.size.toByte()) + program)
        }
    }
}
