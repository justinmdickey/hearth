package dev.dickey.hearth.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.HandoffCard
import dev.dickey.hearth.feature.chat.HandoffLogic
import dev.dickey.hearth.feature.profiles.ModelPickerContent
import dev.dickey.hearth.model.Handoff
import dev.dickey.hearth.model.HandoffItem
import dev.dickey.hearth.model.HandoffSide
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneId

/** Projects, part 5 on screen: the handoff card and the picker that lists both engines. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi")
class HandoffScreensTest {
    @get:Rule val rule = createComposeRule()
    private val utc = ZoneId.of("UTC")
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private fun show(height: Int = 420, width: Int = 360, content: @Composable () -> Unit) {
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(width.dp, height.dp).background(Hearth.colors.background).padding(16.dp)) { content() } } }
    }
    private fun shoot(name: String) {
        theme = ThemeChoice.Dark; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/projects/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/projects/$name-light.png", RoborazziOptions())
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }
    private fun gone(text: String) = assertEquals("\"$text\" should not be on screen", 0, rule.onAllNodes(hasText(text)).fetchSemanticsNodes().size)

    private fun handoff(pending: Boolean = true, resumed: Boolean = false) = Handoff(
        "h1", 1_798_003_600_000L, pending, HandoffSide("durable", "llm-collective", "local-a", "Local A", "c1"), HandoffSide("claude-code", "claude-code", "opus", "Claude Opus", "c1-s2"), resumed,
        listOf(HandoffItem("summary", "A summary of the chat so far"), HandoffItem("messages", "Your last 6 messages"), HandoffItem("files", "The project files as they are now")),
        listOf(HandoffItem("earlier_messages", "Not the 41 earlier messages word for word"), HandoffItem("working_steps", "Not the 18 working steps")),
    )
    private fun m(id: String, name: String, provider: String, usable: Boolean = true, code: String? = null) = ModelInfo(id, name, provider, 200_000, usable = usable, reasonCode = code)
    private val models = listOf(
        m("opus", "Claude Opus", "claude-code"), m("sonnet", "Claude Sonnet", "claude-code"),
        m("local-a", "Local A 35B", "llm-collective"), m("local-b", "Local B 9B", "llm-collective"),
        m("x1", "Example Large", "example", usable = false, code = "no_key"), m("off", "Hidden One", "acme", usable = false, code = "off_for_profile"),
    )
    private val names = mapOf("claude-code" to "Claude Code", "llm-collective" to "LLM Collective", "example" to "Example AI", "acme" to "Acme")

    @Test fun `handoff - waiting for the next message`() {
        show { HandoffCard(HandoffLogic.ui(handoff(), sent = false, zone = utc)) }
        rule.onNodeWithText("Switched from Local A to Claude Opus · 5:26 AM").assertIsDisplayed()
        rule.onNodeWithContentDescription("Handoff to Claude Opus.", substring = true).assertIsDisplayed()
        shoot("handoff-waiting")
    }

    @Test fun `handoff - sent folds to one line that opens again`() {
        show { HandoffCard(HandoffLogic.ui(handoff(pending = false), sent = true, zone = utc)) }
        rule.onNodeWithContentDescription("Handed off to Claude Opus · 5:26 AM").assertIsDisplayed()
        gone("Sent with your next message."); gone("Show")
        shoot("handoff-sent")
        rule.onNodeWithContentDescription("Handed off to Claude Opus · 5:26 AM").performClick()
        rule.onNodeWithContentDescription("Handoff to Claude Opus.", substring = true).assertIsDisplayed()
        gone("Hide")
        shoot("handoff-sent-open")
        // The whole row is the target, not only its words.
        rule.onNodeWithContentDescription("Handed off to Claude Opus \u00b7 5:26 AM").assertWidthIsAtLeast(320.dp).assertHeightIsAtLeast(48.dp).performClick()
        rule.waitForIdle(); assertEquals(0, rule.onAllNodes(hasContentDescription("Handoff to Claude Opus.", substring = true)).fetchSemanticsNodes().size)
    }

    @Test fun `handoff - switching back`() {
        show { HandoffCard(HandoffLogic.ui(handoff(resumed = true), sent = false, zone = utc)) }
        rule.onNodeWithText("Switched back from Local A to Claude Opus · 5:26 AM").assertIsDisplayed()
        shoot("handoff-back")
    }

    @Test fun `handoff - large font on a small phone`() {
        show(height = 960, width = 320) {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(3f, 1.8f)) { HandoffCard(HandoffLogic.ui(handoff(), sent = false, zone = utc)) }
        }
        shoot("handoff-large-font")
    }

    @Test fun `picker - both engines, what is off is left out, what cannot answer says why`() {
        var picked: ModelInfo? = null; var logins = 0; var blocked = ""
        show(height = 760) { ModelPickerContent(models, names, ModelRef("llm-collective", "local-a"), emptyList(), null, null, false, { picked = it }, {}, allowed = true, onLogins = { logins++ }, onBlocked = { blocked = it }) }
        rule.onNodeWithText("CLAUDE").assertIsDisplayed(); rule.onNodeWithText("LLM COLLECTIVE · ON YOUR SERVER").assertIsDisplayed()
        rule.onNodeWithText("No key saved").assertIsDisplayed()
        gone("Hidden One"); gone("ACME"); gone("Example Large")
        rule.onNodeWithText("Opus").performClick(); assertEquals("opus", picked?.id)
        rule.onNodeWithText("No key saved").performClick(); assertEquals("example", blocked)
        rule.onNodeWithText("Models and logins").performClick(); assertEquals(1, logins)
        shoot("picker-both-engines")
    }

    @Test fun `picker - while a run is working nothing can be picked, and it says when`() {
        var picked: ModelInfo? = null
        show(height = 760) { ModelPickerContent(models, names, ModelRef("llm-collective", "local-a"), emptyList(), null, null, false, { picked = it }, {}, allowed = true, locked = HandoffLogic.BUSY) }
        rule.onNodeWithText("You can switch when this run ends.").assertIsDisplayed()
        rule.onNodeWithText("Opus").performClick(); assertEquals(null, picked)
        shoot("picker-run-working")
    }
}
