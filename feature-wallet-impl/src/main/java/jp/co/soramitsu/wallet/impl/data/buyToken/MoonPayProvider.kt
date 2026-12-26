package jp.co.soramitsu.wallet.impl.data.buyToken

import android.content.Context
import java.time.Clock
import java.time.Instant
import java.util.Locale
import jp.co.soramitsu.common.utils.showBrowser
import jp.co.soramitsu.common.utils.toHexColor
import jp.co.soramitsu.common.utils.urlEncoded
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.wallet.impl.domain.model.BuyTokenRegistry

class MoonPayProvider(
    private val host: String,
    private val publicKey: String,
    private val clock: Clock = Clock.systemUTC(),
    // Only a verified ISO 3166-1 alpha-2 country belongs here. Android has no such source today.
    private val trustedCountryCode: () -> String? = { null }
) : ExternalProvider {

    override val name: String = "Moonpay"

    override val icon: Int = R.drawable.ic_moonpay

    internal enum class BuyAvailability { AVAILABLE, EEA_RESTRICTED, UNKNOWN_REGION }

    internal fun buyAvailability(symbol: String): BuyAvailability {
        if (symbol.trim().uppercase() !in RESTRICTED_SYMBOLS || clock.instant() < EEA_BUY_CUTOFF) {
            return BuyAvailability.AVAILABLE
        }
        return when (trustedCountryCode()?.trim()?.uppercase()) {
            in EEA_COUNTRIES -> BuyAvailability.EEA_RESTRICTED
            in ISO_COUNTRIES -> BuyAvailability.AVAILABLE
            else -> BuyAvailability.UNKNOWN_REGION
        }
    }

    override fun isTokenSupported(chainAsset: Asset) =
        super.isTokenSupported(chainAsset) && buyAvailability(chainAsset.symbol) != BuyAvailability.EEA_RESTRICTED

    override fun createIntegrator(chainAsset: Asset, address: String): BuyTokenRegistry.Integrator<Context> {
        return MoonPayIntegrator(chainAsset)
    }

    inner class MoonPayIntegrator internal constructor(private val tokenType: Asset) : BuyTokenRegistry.Integrator<Context> {

        override fun integrate(using: Context) {
            // The user may have opened the address sheet before the cutoff.
            if (!isTokenSupported(tokenType)) return
            using.showBrowser(createPurchaseLink(using))
        }

        private fun createPurchaseLink(context: Context): String {
            val color = context.getColor(R.color.colorAccentDark).toHexColor()

            return createMoonPayPurchaseLink(
                host = host,
                publicKey = publicKey,
                currencyCode = tokenType.symbol,
                color = color,
                redirectUrl = ExternalProvider.REDIRECT_URL_BASE
            )
        }
    }
}

private val EEA_BUY_CUTOFF = Instant.parse("2027-01-08T00:00:00Z")
private val RESTRICTED_SYMBOLS = setOf("USDT", "PYUSD")
private val ISO_COUNTRIES = Locale.getISOCountries().toSet()
private val EEA_COUNTRIES = setOf(
    "AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR",
    "DE", "GR", "HU", "IS", "IE", "IT", "LV", "LI", "LT", "LU",
    "MT", "NL", "NO", "PL", "PT", "RO", "SK", "SI", "ES", "SE"
)

private val MOONPAY_ALLOWED_HOSTS = setOf("buy-sandbox.moonpay.com", "buy.moonpay.com")
private val MOONPAY_COLOR = Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$")

/**
 * Builds the unsigned hosted-widget URL. Supplying walletAddress requires a
 * backend-generated signature, so the client intentionally leaves it for the
 * user to enter in MoonPay instead of embedding a server secret in the APK.
 *
 * The redirect is an https page or exactly the wallet's own registered
 * [ExternalProvider.REDIRECT_URL_BASE] link, which brings the user back to
 * the app after a purchase.
 */
internal fun createMoonPayPurchaseLink(
    host: String,
    publicKey: String,
    currencyCode: String,
    color: String,
    redirectUrl: String
): String {
    require(host in MOONPAY_ALLOWED_HOSTS) { "Unsupported MoonPay host" }
    require(publicKey.isNotBlank() && publicKey.length <= 256 && !publicKey.hasControlCharacters()) {
        "Invalid MoonPay public key"
    }
    require(currencyCode.isNotBlank() && currencyCode.length <= 64 && !currencyCode.hasControlCharacters()) {
        "Invalid MoonPay currency code"
    }
    require(MOONPAY_COLOR.matches(color)) { "Invalid MoonPay color" }
    require(
        (redirectUrl.startsWith("https://") || redirectUrl == ExternalProvider.REDIRECT_URL_BASE) &&
            redirectUrl.length <= 2048 &&
            !redirectUrl.hasControlCharacters()
    ) { "Invalid MoonPay redirect URL" }

    val parameters = listOf(
        "apiKey" to publicKey,
        "currencyCode" to currencyCode,
        "colorCode" to color,
        "showWalletAddressForm" to "true",
        "redirectURL" to redirectUrl
    )

    return "https://$host/?" + parameters.joinToString("&") { (name, value) ->
        "$name=${value.urlEncoded()}"
    }
}

private fun String.hasControlCharacters(): Boolean = any { it.isISOControl() }
