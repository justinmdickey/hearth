package dev.dickey.hearth.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTextInput
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.Composer
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.7.1: typing came out backwards once a dictation had set cursorSeq above 0 (a stale cursor was re-applied on every key). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class ComposerTypingTest {
    @get:Rule val rule = createComposeRule()
    private var state by mutableStateOf(ComposerState())

    private fun show() = rule.setContent {
        HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
            Composer(state, null, false, ChatActions(onText = { state = state.copy(text = it) }), null, false, false)
        }
    }
    private fun type(s: String) = s.forEach { rule.onNode(hasSetTextAction()).performTextInput(it.toString()); rule.waitForIdle() }

    @Test fun `typed characters keep their order`() { show(); type("hello world"); assertEquals("hello world", state.text) }

    @Test fun `typing after a dictation keeps its order and stays after the dictated words`() {
        state = state.copy(text = "dictated words", cursor = 3, cursorSeq = 1)     // what a finished dictation leaves behind
        show(); rule.waitForIdle()
        rule.onNode(hasSetTextAction()).performTextInput("X"); rule.waitForIdle()
        type("abcdef")
        assertEquals("dicXabcdeftated words", state.text)                            // X at the dictation cursor, then abcdef in order after it
    }

    @Test fun `text set from outside moves the cursor, and clearing always shows empty`() {
        show(); type("abc")
        state = state.copy(text = "from dictation", cursor = 4, cursorSeq = 1); rule.waitForIdle()
        type("Z"); assertEquals("fromZ dictation", state.text)
        state = state.copy(text = "", cursor = -1, cursorSeq = 1); rule.waitForIdle()      // sent: the field empties
        type("ab"); assertEquals("ab", state.text)
    }
}
