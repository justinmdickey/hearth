package dev.dickey.hearth.ui.components

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType

/** What Hearth's text fields ask of the keyboard: free text capitalizes sentences; numbers stay numbers. */
object HKeyboard {
    fun text(ime: ImeAction = ImeAction.Default, number: Boolean = false) = KeyboardOptions(
        keyboardType = if (number) KeyboardType.Decimal else KeyboardType.Text,
        capitalization = if (number) KeyboardCapitalization.None else KeyboardCapitalization.Sentences,
        imeAction = ime,
    )
}