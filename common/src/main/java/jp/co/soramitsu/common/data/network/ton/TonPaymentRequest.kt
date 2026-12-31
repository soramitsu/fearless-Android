package jp.co.soramitsu.common.data.network.ton

import java.math.BigInteger
import java.net.URLDecoder
import org.ton.block.AddrStd

/**
 * A TON payment link, `ton://transfer/<address>?amount=<units>&text=<memo>&jetton=<master>`. The memo tells an exchange
 * whose payment it is, so a link whose memo or token cannot be carried over is refused instead of being read in part.
 */
class TonPaymentRequest private constructor(
    val address: String,
    /** Nanotons, or the smallest units of [jetton] when it is set. */
    val units: BigInteger?,
    val comment: String?,
    /** Raw address of the jetton master, the form of the wallet's asset ids. */
    val jetton: String?
) {
    companion object {
        private const val PREFIX = "ton://transfer/"
        private const val MAX_LENGTH = 2_048
        private val UNITS = Regex("[0-9]{1,38}")

        /** Parameters that change the message in a way this wallet cannot show or build. */
        private val UNSUPPORTED = setOf("bin", "init", "stateinit")

        /** Identifies malformed payment links too, so scanners do not fall back to generic address extraction. */
        fun isLink(content: String): Boolean = content.trim().startsWith(PREFIX, ignoreCase = true)

        fun parse(content: String, nowSeconds: Long = System.currentTimeMillis() / 1_000): TonPaymentRequest? {
            val value = content.trim()
            if (!isLink(value) || value.length > MAX_LENGTH) return null
            val body = value.drop(PREFIX.length)
            val address = body.substringBefore('?').removeSuffix("/")
            if (address.isBlank()) return null

            val parameters = mutableMapOf<String, String>()
            for (pair in body.substringAfter('?', "").split('&').filter(String::isNotEmpty)) {
                val key = pair.substringBefore('=').lowercase()
                // In a payment link "+" is a plus sign, as in BIP21, and not a space.
                val text = runCatching { URLDecoder.decode(pair.substringAfter('=', "").replace("+", "%2B"), "UTF-8") }.getOrNull()
                if (text == null || key in UNSUPPORTED || parameters.put(key, text) != null) return null
            }

            val units = parameters["amount"]?.let { amount ->
                amount.takeIf(UNITS::matches)?.toBigInteger()?.takeIf { it.signum() > 0 } ?: return null
            }
            val jetton = parameters["jetton"]?.let { master ->
                runCatching { AddrStd.parse(master).toString(userFriendly = false).lowercase() }.getOrNull() ?: return null
            }
            parameters["exp"]?.let { expiry ->
                if ((expiry.toLongOrNull() ?: return null) <= nowSeconds) return null
            }
            return TonPaymentRequest(address, units, parameters["text"]?.trim()?.takeIf(String::isNotEmpty), jetton)
        }
    }
}
