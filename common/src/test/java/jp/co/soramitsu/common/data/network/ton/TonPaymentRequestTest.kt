package jp.co.soramitsu.common.data.network.ton

import java.math.BigInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TonPaymentRequestTest {

    @Test
    fun `a link carries its address, nanotons and memo`() {
        val request = requireNotNull(parse("ton://transfer/$ADDRESS?amount=1500000000&text=Order%20%23104%2B7"))

        assertEquals(ADDRESS, request.address)
        assertEquals(BigInteger("1500000000"), request.units)
        assertEquals("Order #104+7", request.comment)
        assertNull(request.jetton)
        assertEquals("a+b", parse("ton://transfer/$ADDRESS?text=a+b")?.comment)
        assertEquals("104 5", parse("ton://transfer/$ADDRESS?text=%20104%205%0A")?.comment)
    }

    @Test
    fun `a jetton is named by the raw address of its master`() {
        val request = requireNotNull(parse("ton://transfer/$ADDRESS?jetton=$USDT_FRIENDLY&amount=2500000"))

        assertEquals(USDT_RAW, request.jetton)
        assertEquals(BigInteger("2500000"), request.units)
    }

    @Test
    fun `an address alone and unknown parameters are read`() {
        for (link in listOf("ton://transfer/$ADDRESS", " TON://transfer/$ADDRESS/ ", "ton://transfer/$ADDRESS?utm=1&text=")) {
            val request = requireNotNull(parse(link)) { link }
            assertEquals(ADDRESS, request.address)
            assertNull(request.units)
            assertNull(request.comment)
        }
    }

    @Test
    fun `a link that cannot be carried over whole is refused`() {
        for (link in listOf(
            "ton://transfer/", "ton://transfer/?amount=1", "$ADDRESS?text=1", "ton://connect/$ADDRESS",
            "ton://transfer/$ADDRESS?amount=1.5", "ton://transfer/$ADDRESS?amount=0", "ton://transfer/$ADDRESS?amount=-1",
            "ton://transfer/$ADDRESS?amount=1&amount=2", "ton://transfer/$ADDRESS?text=1&text=2", "ton://transfer/$ADDRESS?text=%ZZ",
            "ton://transfer/$ADDRESS?bin=te6cck", "ton://transfer/$ADDRESS?init=te6cck", "ton://transfer/$ADDRESS?jetton=USDT",
            "ton://transfer/$ADDRESS?exp=soon", "ton://transfer/$ADDRESS?text=${"1".repeat(3_000)}"
        )) {
            assertNull(link, parse(link))
        }
    }

    @Test
    fun `an expired link is refused`() {
        assertNull(parse("ton://transfer/$ADDRESS?exp=1000"))
        assertNotNull(parse("ton://transfer/$ADDRESS?exp=1001"))
    }

    @Test
    fun `malformed payment links are still recognised as links`() {
        assertTrue(TonPaymentRequest.isLink("ton://transfer/broken?amount=x"))
        assertFalse(TonPaymentRequest.isLink(ADDRESS))
        assertFalse(TonPaymentRequest.isLink("https://example.invalid/ton://transfer/$ADDRESS"))
    }

    private fun parse(link: String) = TonPaymentRequest.parse(link, nowSeconds = 1_000)

    private companion object {
        const val ADDRESS = "EQCD39VS5jcptHL8vMjEXrzGaRcCVYto7HUn4bpAOg8xqB2N"
        const val USDT_FRIENDLY = "EQCxE6mUtQJKFnGfaROTKOt1lZbDiiX1kCixRv7Nw2Id_sDs"
        const val USDT_RAW = "0:b113a994b5024a16719f69139328eb759596c38a25f59028b146fecdc3621dfe"
    }
}
