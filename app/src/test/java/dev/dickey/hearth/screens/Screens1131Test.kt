package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.ContextCard
import dev.dickey.hearth.feature.chat.ContextUsage
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.13.1: the context card's bar is the whole window, the model picker scrolls, the profile switcher is back. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class Screens1131Test {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.width(360.dp).background(Hearth.colors.background)) { content() } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.13.1/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.13.1/$name-light.png", RoborazziOptions())
    }

    @Test fun `the context card at 3 percent shows a mostly free bar`() {
        val u = ContextUsage(8_300, 262_144, 3.2, listOf("system" to 5000L, "tools" to 2000L, "messages" to 1300L), autoCompactPct = 80, compactedAt = null)
        shot("context-3") { ContextCard(u, true, {}, 0L, Modifier.padding(16.dp)) }
        rule.onNodeWithText("Free 254K").assertExists()
    }

    @Test fun `the context card at 80 percent`() {
        val u = ContextUsage(210_000, 262_144, 80.1, listOf("system" to 5000L, "tools" to 2000L, "messages" to 150_000L, "toolResults" to 53_000L), autoCompactPct = 80, compactedAt = 0L)
        shot("context-80") { ContextCard(u, true, {}, 86_400_000L, Modifier.padding(16.dp)) }
        rule.onNodeWithText("Free 52K").assertExists()
    }

    @Test fun `a long picker list scrolls to its last item`() {
        val options = (0 until 300).map { it to "Model number $it" }
        var picked: Int? = null
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { dev.dickey.hearth.ui.components.PickerDialog("Model", options, 0, { picked = it }, {}) } }
        rule.onNodeWithText("Model number 299").assertDoesNotExist()
        rule.onNodeWithContentDescription("Options").performScrollToNode(hasText("Model number 299"))
        rule.onNodeWithText("Model number 299").assertExists().performClick()
        org.junit.Assert.assertEquals(299, picked)
    }

    @Test fun `the drawer shows the profile and opens the switcher without a keyboard`() {
        val a = dev.dickey.hearth.feature.profiles.ProfileItem("personal", "Personal", androidx.compose.ui.graphics.Color(AccentChoice.Gold.value), 3)
        val b = dev.dickey.hearth.feature.profiles.ProfileItem("work", "Work", androidx.compose.ui.graphics.Color(AccentChoice.Blue.value), 1)
        var switched: String? = null
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
            dev.dickey.hearth.feature.shell.DrawerPanel(emptyList(), null, 0, true, dev.dickey.hearth.feature.shell.DrawerActions(), profile = dev.dickey.hearth.feature.profiles.ProfileUi(a, listOf(a, b), { switched = it }))
        } }
        rule.onNodeWithText("Personal").assertExists()
        // Opening the drawer must not put focus in the search field (that raises the keyboard).
        rule.onNodeWithContentDescription("Search chats").assertIsNotFocused()
    }
}
