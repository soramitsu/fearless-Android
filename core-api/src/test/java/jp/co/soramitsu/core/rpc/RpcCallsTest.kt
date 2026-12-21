package jp.co.soramitsu.core.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigInteger

class RpcCallsTest {

    @Test
    fun `normalizes exact decimal payment fee strings`() {
        val fee = normalizePaymentPartialFee(
            mapOf("partialFee" to "123456789012345678901234567890")
        )

        assertEquals(BigInteger("123456789012345678901234567890"), fee)
    }

    @Test
    fun `normalizes hex integer rpc fields`() {
        val value = normalizeRpcBigInteger("0x0100", "nonce")

        assertEquals(BigInteger("256"), value)
    }

    @Test
    fun `rejects missing payment fee`() {
        assertThrows(IllegalArgumentException::class.java) {
            normalizePaymentPartialFee(mapOf("weight" to 100))
        }
    }

    @Test
    fun `rejects negative rpc integers`() {
        assertThrows(IllegalArgumentException::class.java) {
            normalizeRpcBigInteger("-1", "nonce")
        }
    }

    @Test
    fun `rejects fractional rpc integers`() {
        assertThrows(ArithmeticException::class.java) {
            normalizeRpcBigInteger(1.25, "nonce")
        }
    }

    @Test
    fun `normalizes 32 byte rpc block hashes`() {
        val blockHash = "0x" + "33".repeat(32)

        assertEquals(blockHash, normalizeRpcBlockHash(blockHash, "block hash"))
    }

    @Test
    fun `rejects null rpc block hashes`() {
        assertThrows(IllegalArgumentException::class.java) {
            normalizeRpcBlockHash(null, "block hash")
        }
    }

    @Test
    fun `rejects malformed rpc block hashes`() {
        assertThrows(IllegalArgumentException::class.java) {
            normalizeRpcBlockHash("0x1234", "block hash")
        }
    }
}
