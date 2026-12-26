package jp.co.soramitsu.common.di.modules

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TonApiHostMatcherTest {

    @Test
    fun `public testnet requests omit empty bearer credentials`() {
        val request = Request.Builder().url("https://testnet.tonapi.io/v2/blockchain/masterchain-head").build()
        listOf("", "  ").forEach { key ->
            val headers = request.withTonApiHeaders(key).headers
            assertNull(headers["Authorization"])
            assertEquals("application/json", headers["Accept"])
        }
    }

    @Test
    fun `configured credentials are restricted to TonAPI`() {
        listOf("tonapi.io", "testnet.tonapi.io").forEach { host ->
            val request = Request.Builder().url("https://$host/v2/blockchain/message").build()
            assertEquals("Bearer fixture", request.withTonApiHeaders("fixture").header("Authorization"))
        }
        val provider = Request.Builder().url("https://test.tonswap.org/api/indexer/v1/service-info").build()
        assertSame(provider, provider.withTonApiHeaders("fixture"))
    }

    @Test
    fun `isTonApiHost should allow tonapi root and subdomains`() {
        assertTrue(isTonApiHost("tonapi.io"))
        assertTrue(isTonApiHost("api.tonapi.io"))
        assertTrue(isTonApiHost("V2.TONAPI.IO"))
    }

    @Test
    fun `isTonApiHost should reject sibling and partial domains`() {
        assertFalse(isTonApiHost("eviltonapi.io"))
        assertFalse(isTonApiHost("tonapi.io.evil.com"))
        assertFalse(isTonApiHost("tonapi.i"))
    }
}
