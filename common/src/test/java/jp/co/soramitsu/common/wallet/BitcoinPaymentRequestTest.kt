package jp.co.soramitsu.common.wallet

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinPaymentRequest
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BitcoinPaymentRequestTest {
    @Test
    fun `scans legacy and witness addresses and binds an exact BTC amount to its own network`() {
        val address = "31h38a54tFMrR8kzBnP2241MFD2EUHtGha"
        val payment = requireNotNull(BitcoinPaymentRequest.parse("BITCOIN:$address?amount=0.00000540&message=Two%20words"))
        assertEquals(address, payment.address)
        assertEquals(BigDecimal("0.00000540"), payment.amount)
        assertEquals(BitcoinIndexerRoutes.Network.Mainnet, payment.network)
        val taproot = "tb1pqqqqp399et2xygdj5xreqhjjvcmzhxw4aywxecjdzew6hylgvsesf3hn0c"
        val raw = requireNotNull(BitcoinPaymentRequest.parse(taproot.uppercase()))
        assertEquals(taproot, raw.address)
        assertEquals(BitcoinIndexerRoutes.Network.Testnet, raw.network)
        assertNull(raw.amount)
    }

    @Test
    fun `refuses ambiguous malformed unsupported and out-of-range links`() {
        val address = "112D2adLM3UKy4Z4giRbReR6gjWuvHUqB"
        val prefix = "bitcoin:$address?"
        for (query in listOf("amount=1&amount=2", "amount=-1", "amount=0.000000001", "amount=2e-4", "amount=21000001",
            "amount=1#address", "amount=0", "req-unknown=true", "r=https://example.org", "label=%zz")) {
            assertNull(query, BitcoinPaymentRequest.parse(prefix + query))
        }
        assertEquals(true, BitcoinPaymentRequest.isLink(" bitcoin:invalid"))
        assertNull(BitcoinPaymentRequest.parse("$address?amount=2"))
        assertNull(BitcoinPaymentRequest.parse("bitcoin://$address"))
    }
}
