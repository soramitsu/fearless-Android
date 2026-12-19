package jp.co.soramitsu.common.data.network.bitcoin

import java.math.BigDecimal
import java.net.URLDecoder

/** Bitcoin QR input. Never carry a BTC amount over to an asset or network selected by a different route. */
class BitcoinPaymentRequest private constructor(
    val address: String,
    val network: BitcoinIndexerRoutes.Network,
    val amount: BigDecimal?
) {
    companion object {
        private const val SCHEME = "bitcoin:"
        private val btcAmount = Regex("[0-9]{1,8}(\\.[0-9]{1,8})?")

        /** Identifies malformed payment links too, so scanners do not fall back to generic address extraction. */
        fun isLink(content: String): Boolean = content.trim().startsWith(SCHEME, ignoreCase = true)

        /** Supports bare addresses and BIP21 address payments with an optional exact BTC amount. */
        fun parse(content: String): BitcoinPaymentRequest? {
            val value = content.trim()
            if (value.length !in 25..2048 || '#' in value) return null
            val link = isLink(value)
            val body = if (link) value.drop(SCHEME.length) else value
            val address = body.substringBefore('?')
            if (address != address.trim() || (!link && '?' in value)) return null
            val network = BitcoinIndexerRoutes.Network.entries.singleOrNull {
                runCatching { BitcoinPaymentAddress.decode(address, it) }.isSuccess
            } ?: return null
            val canonical = BitcoinPaymentAddress.decode(address, network)
            var amount: BigDecimal? = null
            if ('?' in body) {
                val seen = mutableSetOf<String>()
                for (pair in body.substringAfter('?').split('&')) {
                    val key = pair.substringBefore('=')
                    if ('=' !in pair || key !in setOf("amount", "label", "message") || !seen.add(key)) return null
                    val parameter = runCatching { URLDecoder.decode(pair.substringAfter('='), "UTF-8") }.getOrNull() ?: return null
                    if (key == "amount") {
                        if (!btcAmount.matches(parameter)) return null
                        amount = BigDecimal(parameter)
                        if (amount.signum() <= 0 || amount.movePointRight(8) > BigDecimal.valueOf(BitcoinUtxoSelector.MAX_SATOSHI)) return null
                    }
                }
            }
            return BitcoinPaymentRequest(canonical.address, network, amount)
        }
    }
}
