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
            val amount = numberInputValue(normalized, precision, previous = text) ?: return@TextField
            text = normalized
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
 * The amount for the field's [text], or null when the edit must be refused. A blank field or a
 * lone separator is zero: every accepted edit reports an amount, so the amount sent can never be
 * an earlier one that the field no longer shows.
 *
 * Typing never goes past [precision] decimals. Only deleting from the end of the [previous] text
 * may leave more, so a longer amount put in by the screen can still be shortened.
 */
internal fun numberInputValue(text: String, precision: Int, previous: String = ""): BigDecimal? {
    if (text.isEmpty() || text == ".") return BigDecimal.ZERO
    val deletingFromEnd = text.length < previous.length && previous.startsWith(text)
    if (!deletingFromEnd && !text.matches(Regex("""\d*(\.\d{0,$precision})?"""))) return null
    return text.toBigDecimalOrNull()
}

/**
 * The text to show once the model echoes [initial]. Text that already means that amount stays,
 * so an echo of a typed "." or "1.0" does not rewrite what the person is typing.
 */
internal fun numberInputText(text: String, initial: BigDecimal, precision: Int): String {
    return if (numberInputValue(text, precision)?.compareTo(initial) == 0) {
        text
    } else {
        initial.stripTrailingZeros().toPlainString()
    }
}
