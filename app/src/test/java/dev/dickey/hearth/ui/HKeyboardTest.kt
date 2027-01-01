package dev.dickey.hearth.ui

import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import dev.dickey.hearth.ui.components.HKeyboard
import org.junit.Assert.assertEquals
import org.junit.Test

class HKeyboardTest {
    @Test fun `a text field asks the keyboard for sentence capitalization`() {
        val k = HKeyboard.text()
        assertEquals(KeyboardCapitalization.Sentences, k.capitalization)
        assertEquals(KeyboardType.Text, k.keyboardType)
        assertEquals(ImeAction.Default, k.imeAction)
    }

    @Test fun `a number field keeps its number keyboard and never capitalizes`() {
        val k = HKeyboard.text(number = true)
        assertEquals(KeyboardCapitalization.None, k.capitalization)
        assertEquals(KeyboardType.Decimal, k.keyboardType)
    }

    @Test fun `the ime action passes through`() {
        assertEquals(ImeAction.Done, HKeyboard.text(ime = ImeAction.Done).imeAction)
        assertEquals(ImeAction.Search, HKeyboard.text(ime = ImeAction.Search).imeAction)
    }
}