package jp.co.soramitsu.ui_core.component.input.number

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigDecimal

/** The decisions BasicNumberInput makes for each edit and each model echo, without Compose. */
class NumberInputValueTest {

    @Test
    fun loneSeparatorReportsZeroInsteadOfKeepingTheEarlierAmount() {
        assertEquals(0, numberInputValue(".", 8)!!.signum())
        assertEquals(0, numberInputValue("", 8)!!.signum())
    }

    @Test
    fun replacingAnAmountWithASeparatorSendsZeroAndKeepsTheTypedText() {
        val field = Field(text = "5", amount = BigDecimal("5"))

        field.edit(".")
        assertEquals(0, field.amount.signum())
        assertEquals(".", field.text)

        field.edit(".5")
        assertEquals(BigDecimal("0.5"), field.amount)
        assertEquals(".5", field.text)
    }

    @Test
    fun echoKeepsTextThatMeansTheSameAmount() {
        assertEquals("1.0", numberInputText("1.0", BigDecimal.ONE, 8))
        assertEquals(".", numberInputText(".", BigDecimal.ZERO, 8))
        assertEquals("", numberInputText("", BigDecimal.ZERO, 8))
        assertEquals("2.5", numberInputText("1.0", BigDecimal("2.50"), 8))
    }

    @Test
    fun malformedOrTooPreciseEditsAreStillRefused() {
        assertNull(numberInputValue("12.345", 2))
        assertNull(numberInputValue("-1", 2))
        assertNull(numberInputValue("abc", 2))
        assertNull(numberInputValue("1..2", 2))
        assertEquals(BigDecimal("12.34"), numberInputValue("12.34", 2))
    }

    /** One field and its model: every accepted edit is reported and then echoed back, as in the app. */
    private class Field(var text: String, var amount: BigDecimal, val precision: Int = 8) {
        fun edit(candidate: String) {
            numberInputValue(candidate, precision)?.let { value ->
                text = candidate
                amount = value
            }
            text = numberInputText(text, amount, precision)
        }
    }
}
