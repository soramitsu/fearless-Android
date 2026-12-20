package jp.co.soramitsu.common.compose.component

import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Test

/** The amount field never accepts more decimals than its asset has. */
class AmountInputPrecisionTest {

    @Test
    fun `a long amount cannot take more decimals than the asset has`() {
        for (amount in listOf("123456789", "12345678.123456", "1000000000000")) {
            assertEquals(6, state(amount, precision = 6).inputPrecision())
        }
    }

    @Test
    fun `every amount the field accepts converts to base units exactly`() {
        val state = state("123456789", precision = 6)
        val typed = BigDecimal("123456789." + "1".repeat(state.inputPrecision()))
        // Throws if converting to base units would have to drop a digit.
        typed.movePointRight(6).toBigIntegerExact()
    }

    @Test
    fun `a short amount keeps the asset precision`() {
        assertEquals(18, state("0.5", precision = 18).inputPrecision())
        assertEquals(10, state("0", precision = 10).inputPrecision())
    }

    private fun state(amount: String, precision: Int) = AmountInputViewState(
        totalBalance = "0",
        fiatAmount = null,
        tokenAmount = BigDecimal(amount),
        precision = precision
    )
}
