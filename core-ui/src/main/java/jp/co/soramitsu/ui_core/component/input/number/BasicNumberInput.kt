package jp.co.soramitsu.ui_core.component.input.number

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.TextField
import androidx.compose.material.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import java.math.BigDecimal
import java.math.RoundingMode

@Composable
fun BasicNumberInput(
    modifier: Modifier = Modifier,
    onFocusChanged: (Boolean) -> Unit = {},
    textStyle: TextStyle = TextStyle.Default,
    enabled: Boolean = true,
    precision: Int = 8,
    initial: BigDecimal = BigDecimal.ZERO,
    onValueChanged: (BigDecimal) -> Unit = {},
    focusRequester: FocusRequester? = null,
    cursorColor: Color = Color.Unspecified,
    placeholder: @Composable (() -> Unit)? = null,
    onKeyboardDone: () -> Unit = {}
) {
    var text by remember { mutableStateOf(initial.stripTrailingZeros().toPlainString()) }
    val focusModifier = focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier

    LaunchedEffect(initial, precision) {
        text = numberInputText(text, initial, precision)
    }

    TextField(
        modifier = modifier
            .then(focusModifier)
            .onFocusChanged { onFocusChanged(it.isFocused) },
        value = text,
        onValueChange = { candidate ->
            val normalized = candidate.replace(',', '.').ifBlank { "" }
            val accepted = numberInputEdit(normalized, precision, previous = text) ?: return@TextField
            val amount = numberInputValue(accepted, precision) ?: return@TextField
            text = accepted
            onValueChanged(amount)
        },
        enabled = enabled,
        textStyle = textStyle,
        singleLine = true,
        placeholder = placeholder,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Decimal,
            imeAction = ImeAction.Done
        ),
        keyboardActions = KeyboardActions(onDone = { onKeyboardDone() }),
        colors = TextFieldDefaults.textFieldColors(
            cursorColor = cursorColor.takeUnless { it == Color.Unspecified } ?: Color.White,
            backgroundColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent
        )
    )
}

/**
 * The text the field takes for an edit to [candidate], or null when the edit must be refused.
 *
 * Typing never goes past [precision] decimals. Deleting from the end of the [previous] text is
 * always taken, cut to [precision] decimals, so a longer amount put in by the screen can still be
 * shortened and the field never shows a digit that the amount it reports leaves out.
 */
internal fun numberInputEdit(
    candidate: String,
    precision: Int,
    previous: String = ""
): String? {
    val deletingFromEnd = candidate.length < previous.length && previous.startsWith(candidate)
    val text = if (deletingFromEnd) withinPrecision(candidate, precision) else candidate
    return text.takeIf { numberInputValue(it, precision) != null }
}

/**
 * The amount for the field's [text], or null for text the field does not take. A blank field or a
 * lone separator is zero: every accepted edit reports an amount, so the amount sent can never be
 * an earlier one that the field no longer shows.
 */
internal fun numberInputValue(text: String, precision: Int): BigDecimal? {
    if (text.isEmpty() || text == ".") return BigDecimal.ZERO
    if (!text.matches(Regex("""\d*(\.\d{0,$precision})?"""))) return null
    return text.toBigDecimalOrNull()
}

// The text without the decimals past the precision.
private fun withinPrecision(text: String, precision: Int): String {
    val separator = text.indexOf('.')
    if (separator < 0) return text
    return text.substring(0, minOf(text.length, separator + 1 + maxOf(precision, 0)))
}

/**
 * The text to show once the model echoes [initial]. Text that already means that amount stays,
 * so an echo of a typed "." or "1.0" does not rewrite what the person is typing.
 */
internal fun numberInputText(
    text: String,
    initial: BigDecimal,
    precision: Int
): String {
    return if (numberInputValue(text, precision)?.compareTo(initial) == 0) {
        text
    } else {
        // An amount with more decimals than the asset is sent cut down to the asset's precision,
        // so that is what the field shows.
        initial.setScale(maxOf(precision, 0), RoundingMode.DOWN).stripTrailingZeros().toPlainString()
    }
}
