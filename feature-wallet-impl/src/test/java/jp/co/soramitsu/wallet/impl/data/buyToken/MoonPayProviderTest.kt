package jp.co.soramitsu.wallet.impl.data.buyToken

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.data.buyToken.MoonPayProvider.BuyAvailability
import jp.co.soramitsu.wallet.impl.domain.model.BuyTokenRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MoonPayProviderTest {

    private val cutoff = Instant.parse("2027-01-08T00:00:00Z")
    private val atCutoff = Clock.fixed(cutoff, ZoneOffset.UTC)
    private val usdt = WalletTestModels.asset(id = "usdt").copy(purchaseProviders = listOf("moonpay", "ramp"))

    @Test
    fun `only the MoonPay offer disappears in each EEA country from January 8 UTC`() {
        val ramp = RampProvider("ramp.example", "test")
        val before = Clock.fixed(cutoff.minusMillis(1), ZoneOffset.UTC)
        val eea = "AT BE BG CY CZ DE DK EE ES FI FR GR HR HU IE IS IT LI LT LU LV MT NL NO PL PT RO SE SI SK"
        for (country in eea.split(" ")) {
            val moonPay = MoonPayProvider("buy.moonpay.com", "pk_test", atCutoff) { " ${country.lowercase()} " }
            val registry = BuyTokenRegistry(listOf(moonPay, ramp))
            for (symbol in listOf("usdt", " PyUsD ")) {
                val asset = usdt.copy(symbol = symbol)
                assertTrue(country, MoonPayProvider("buy.moonpay.com", "pk_test", before) { country }.isTokenSupported(asset))
                assertEquals(country, listOf(ramp), registry.availableProviders(asset))
            }
            for (symbol in listOf("USDC", "DOT", "oUSDT", "TUSD", "PYUSDx")) {
                assertEquals(country, listOf(moonPay, ramp), registry.availableProviders(usdt.copy(symbol = symbol)))
            }
        }
    }

    @Test
    fun `unknown countries get a notice and non EEA countries keep ordinary checkout`() {
        val after = Clock.fixed(cutoff.plusSeconds(1), ZoneOffset.UTC)
        for (country in listOf(null, "", "DE-DE", "XX", "EEA", "GB", "CH", "JP", "US")) {
            val provider = MoonPayProvider("buy.moonpay.com", "pk_test", after) { country }
            val expected = if (country in listOf("GB", "CH", "JP", "US")) BuyAvailability.AVAILABLE else BuyAvailability.UNKNOWN_REGION
            assertEquals(country, expected, provider.buyAvailability("usdt"))
            assertTrue(provider.isTokenSupported(usdt))
            assertFalse(provider.isTokenSupported(usdt.copy(purchaseProviders = listOf("ramp"))))
        }
    }

    @Test
    fun `builds unsigned hosted URL with manual wallet entry`() {
        val url = createMoonPayPurchaseLink(
            host = "buy.moonpay.com",
            publicKey = "pk_live_public",
            currencyCode = "DOT",
            color = "#A1b2C3",
            redirectUrl = "https://fearlesswallet.io"
        )

        assertEquals(
            "https://buy.moonpay.com/?" +
                "apiKey=pk_live_public&" +
                "currencyCode=DOT&" +
                "colorCode=%23A1b2C3&" +
                "showWalletAddressForm=true&" +
                "redirectURL=https%3A%2F%2Ffearlesswallet.io",
            url
        )
        assertFalse(Regex("[?&]walletAddress=", RegexOption.IGNORE_CASE).containsMatchIn(url))
        assertFalse(Regex("[?&]signature=", RegexOption.IGNORE_CASE).containsMatchIn(url))
        assertFalse(url.contains("secret", ignoreCase = true))
    }

    @Test
    fun `returns to the wallet through its own buy-success link`() {
        // The integrator always passes the app's registered fearless://buy-success redirect; refusing it made every
        // MoonPay purchase fail with "Invalid MoonPay redirect URL" before the page opened.
        val url = validLink(redirectUrl = ExternalProvider.REDIRECT_URL_BASE)

        assertEquals(
            "https://buy.moonpay.com/?" +
                "apiKey=pk_live_public&" +
                "currencyCode=DOT&" +
                "colorCode=%23123456&" +
                "showWalletAddressForm=true&" +
                "redirectURL=fearless%3A%2F%2Fbuy-success",
            url
        )
        assertFalse(Regex("[?&]signature=", RegexOption.IGNORE_CASE).containsMatchIn(url))
    }

    @Test
    fun `accepts no other custom-scheme redirect`() {
        listOf(
            "fearless://buy-success.evil.example",
            "fearless://buy-success@evil.example",
            "fearless://onboarding/importAccountFragment/0",
            "FEARLESS://buy-success",
            "intent://buy-success#Intent;scheme=fearless;end",
            "javascript:alert(1)"
        ).forEach { redirect ->
            assertThrows(redirect, IllegalArgumentException::class.java) {
                validLink(redirectUrl = redirect)
            }
        }
    }

    @Test
    fun `supports only the production and sandbox MoonPay hosts`() {
        listOf(
            "buy.moonpay.com.evil.example",
            "BUY.MOONPAY.COM",
            "https://buy.moonpay.com",
            "buy-staging.moonpay.com",
            "buy.moonpay.com/path",
            "buy.moonpay.com\n.evil.example"
        ).forEach { host ->
            assertThrows(IllegalArgumentException::class.java) {
                validLink(host = host)
            }
        }

        assertTrue(validLink(host = "buy-sandbox.moonpay.com").startsWith("https://buy-sandbox.moonpay.com/?"))
    }

    @Test
    fun `encodes public key and currency query injection as data`() {
        val url = createMoonPayPurchaseLink(
            host = "buy.moonpay.com",
            publicKey = "pk_live_public&signature=attacker",
            currencyCode = "USDC&walletAddress=attacker",
            color = "#123456",
            redirectUrl = "https://fearlesswallet.io/return?source=android&state=safe"
        )

        assertTrue(url.contains("apiKey=pk_live_public%26signature%3Dattacker"))
        assertTrue(url.contains("currencyCode=USDC%26walletAddress%3Dattacker"))
        assertTrue(url.contains("redirectURL=https%3A%2F%2Ffearlesswallet.io%2Freturn%3Fsource%3Dandroid%26state%3Dsafe"))
        assertFalse(url.contains("&signature="))
        assertFalse(url.contains("&walletAddress="))
    }

    @Test
    fun `rejects missing oversized and control-bearing public keys`() {
        listOf("", "   ", "pk_live_bad\nkey", "x".repeat(257)).forEach { publicKey ->
            assertThrows(IllegalArgumentException::class.java) {
                validLink(publicKey = publicKey)
            }
        }
    }

    @Test
    fun `rejects malformed currency color and redirect values`() {
        listOf("", " ", "DOT\rINJECT", "X".repeat(65)).forEach { currency ->
            assertThrows(IllegalArgumentException::class.java) {
                validLink(currencyCode = currency)
            }
        }
        listOf("123456", "#12345", "#12345Z", "#123456789").forEach { color ->
            assertThrows(IllegalArgumentException::class.java) {
                validLink(color = color)
            }
        }
        listOf("", "http://fearlesswallet.io", "https://fearlesswallet.io\n.evil.example", "x".repeat(2049)).forEach { redirect ->
            assertThrows(IllegalArgumentException::class.java) {
                validLink(redirectUrl = redirect)
            }
        }
    }

    private fun validLink(
        host: String = "buy.moonpay.com",
        publicKey: String = "pk_live_public",
        currencyCode: String = "DOT",
        color: String = "#123456",
        redirectUrl: String = "https://fearlesswallet.io"
    ): String = createMoonPayPurchaseLink(
        host = host,
        publicKey = publicKey,
        currencyCode = currencyCode,
        color = color,
        redirectUrl = redirectUrl
    )
}
