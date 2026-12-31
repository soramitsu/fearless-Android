package jp.co.soramitsu.common.di.modules

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class TonApiHeadersTest {

    @Test
    fun `a build without a key sends no Authorization header`() {
        val request = withTonApiHeaders(request("https://tonapi.io/v2/rates"), apiKey = " ")

        assertNull(request.header("Authorization"))
        assertEquals("application/json", request.header("Accept"))
    }

    @Test
    fun `a build with a key sends it to TonAPI only`() {
        assertEquals("Bearer test", withTonApiHeaders(request("https://tonapi.io/v2/rates"), "test").header("Authorization"))

        val other = request("https://ti.soramitsu.io/api/indexer/v1/service-info")
        assertSame(other, withTonApiHeaders(other, "test"))
    }

    private fun request(url: String) = Request.Builder().url(url).build()
}
