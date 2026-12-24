package dev.dickey.hearth.screens

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import dev.dickey.hearth.feature.settings.SpeechPicker
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import dev.dickey.hearth.voice.PickOption
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Typing in the picker. Apart from the pictures: with native graphics Robolectric never comes to rest with a text field in a dialog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpeechPickerTest {
    @get:Rule val rule = createComposeRule()

    @Test fun `a long list is searched`() {
        var picked: String? = null
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { SpeechPicker("Example Router", (1..40).map { PickOption("v/stt-$it", "Speech $it", "v/stt-$it") }, emptyList(), "", { false }, { picked = it }) {} } }
        rule.onNode(hasSetTextAction()).performTextInput("STT-33")
        rule.onNodeWithText("Speech 2").assertDoesNotExist(); rule.onNodeWithText("Speech 33").performClick(); assertEquals("v/stt-33", picked)
        rule.onNode(hasSetTextAction()).performTextReplacement("nothing like it"); rule.onNodeWithText("No matches").assertIsDisplayed()
    }
}
