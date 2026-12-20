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

    @Test
    fun typingStopsAtThePrecisionButALongerScreenAmountCanStillBeShortened() {
        assertNull(numberInputEdit("1.234", 2, previous = "1.23"))
        assertEquals("1.23", numberInputEdit("1.234", 2, previous = "1.2345"))
        assertEquals("1.2", numberInputEdit("1.2", 2, previous = "1.2345"))
        // Changing a digit is typing, not deleting.
        assertNull(numberInputEdit("9.234", 2, previous = "1.2345"))
        assertNull(numberInputEdit("1.2349", 2, previous = "1.2345"))
    }

    @Test
    fun aShortenedScreenAmountShowsExactlyTheAmountItReports() {
        // The field held more decimals than the asset has. A deletion that still leaves too many
        // used to keep them on screen while the amount sent was cut to the asset's precision.
        val oneDecimal = Field(text = "5.0555", amount = BigDecimal("5.0555"), precision = 1)
        oneDecimal.edit("5.05")
        assertEquals("5.0", oneDecimal.text)
        assertEquals(0, BigDecimal("5.0").compareTo(oneDecimal.amount))

        val whole = Field(text = "5.0555", amount = BigDecimal("5.0555"), precision = 0)
        whole.edit("5.05")
        assertEquals(BigDecimal("5"), numberInputValue(whole.text, 0))
        assertEquals(0, BigDecimal("5").compareTo(whole.amount))
    }

    @Test
    fun aScreenAmountWithMoreDecimalsIsShownAsItIsSent() {
        assertEquals("1.23", numberInputText("", BigDecimal("1.23456"), 2))
        assertEquals("5", numberInputText("", BigDecimal("5.9"), 0))
        assertEquals("0", numberInputText("1", BigDecimal("0.004"), 2))
    }

    /** One field and its model: every accepted edit is reported and then echoed back, as in the app. */
    private class Field(var text: String, var amount: BigDecimal, val precision: Int = 8) {
        fun edit(candidate: String) {
            numberInputEdit(candidate, precision, previous = text)?.let { accepted ->
                text = accepted
                amount = numberInputValue(accepted, precision)!!
            }
            text = numberInputText(text, amount, precision)
        }
    }
}
