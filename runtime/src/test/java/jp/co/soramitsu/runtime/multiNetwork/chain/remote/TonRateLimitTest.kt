package jp.co.soramitsu.runtime.multiNetwork.chain.remote

import jp.co.soramitsu.common.data.network.ton.TonProviderUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class TonRateLimitTest {

    private val waits = mutableListOf<Long>()
    private var reads = 0

    @Test
    fun `a refusal is recognised directly and behind the network check`() {
        assertTrue(TonRateLimit.isRefusal(http(429)))
        assertTrue(TonRateLimit.isRefusal(TonProviderUnavailableException("no endpoint", http(429))))
        assertFalse(TonRateLimit.isRefusal(http(404)))
        assertFalse(TonRateLimit.isRefusal(TonProviderUnavailableException("no endpoint")))
    }

    @Test
    fun `an answered read does not wait`() {
        assertEquals("ok", retrying { "ok" })
        assertEquals(1, reads)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun `a refused read waits longer each time and is given up after the last wait`() {
        assertEquals("ok", retrying { if (reads < 3) throw http(429) else "ok" })
        assertEquals(listOf(2_000L, 4_000L), waits)

        waits.clear()
        reads = 0
        assertThrows(HttpException::class.java) { retrying { throw http(429) } }
        assertEquals(TonRateLimit.WAITS_MILLIS, waits)
        assertEquals(4, reads)
    }

    @Test
    fun `other failures and cancellation are not repeated`() {
        assertThrows(HttpException::class.java) { retrying { throw http(500) } }
        assertThrows(CancellationException::class.java) { retrying { throw CancellationException("left the screen") } }
        assertEquals(2, reads)
        assertTrue(waits.isEmpty())
    }

    private fun retrying(read: () -> String): String = runBlocking {
        TonRateLimit.retrying(wait = { waits += it }) {
            reads++
            read()
        }
    }

    private fun http(code: Int) = HttpException(Response.error<String>(code, "".toResponseBody(null)))
}
