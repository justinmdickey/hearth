package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.ModelChip
import dev.dickey.hearth.feature.chat.UserBubble
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.profiles.ModelPickerContent
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.ui.components.ModelFamily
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

/** 1.28.1 screens: Claude models named with their version and the Claude logo in its own colour; a message a Stop left unsent. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class Screens1281Test {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, height: Int = 600, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, height.dp).background(Hearth.colors.background)) { content() }
            }
        }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.28.1/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.28.1/$name-light.png", RoborazziOptions())
    }

    @Test fun claudeModelsWithVersions() {
        val models = listOf(
            ModelInfo("opus", "Claude Opus", "claude-code", 1_000_000, available = true, resolvedModel = "claude-opus-5-6", description = "Most capable", versionName = "Opus 5.6"),
            ModelInfo("sonnet", "Claude Sonnet", "claude-code", 1_000_000, resolvedModel = "claude-sonnet-5-6", description = "Fast and capable", versionName = "Sonnet 5.6"),
            // Not known yet: the plain name, no guess.
            ModelInfo("haiku", "Claude Haiku", "claude-code", 200_000, description = "Fastest"),
            ModelInfo("fable", "Claude Fable", "claude-code", 1_000_000, available = false, reason = "Not available on this plan", description = "Claude Fable", versionName = "Fable 5.2"),
            ModelInfo("opusplan", "Claude Opus Plan", "claude-code", 1_000_000, description = "Opus 5.6 plans, Sonnet 5.6 does the work"),
        )
        var picked: ModelInfo? = null
        shot("claude-models", 700) {
            ModelPickerContent(models, mapOf("claude-code" to "Claude Code"), models[0].ref, emptyList(), "Work", null, false, { picked = it }, {})
        }
        rule.onNodeWithText("Opus 5.6").assertIsDisplayed()
        rule.onNodeWithText("Most capable · 1M").assertIsDisplayed()
        rule.onNodeWithText("Sonnet 5.6").assertIsDisplayed()
        rule.onNodeWithText("Haiku").assertIsDisplayed()
        rule.onNodeWithText("Fable 5.2").assertIsDisplayed()
        rule.onNodeWithText("Opus Plan").assertIsDisplayed()
        rule.onNodeWithText("Opus 5.6 plans, Sonnet 5.6 does the work · 1M").assertIsDisplayed()
        // The name is said once: no "Claude Opus" line, no raw id.
        rule.onAllNodesWithText("Claude Opus").assertCountEquals(0)
        rule.onAllNodesWithText("claude-opus-5-6").assertCountEquals(0)
        // The row still sends the alias.
        rule.onNodeWithText("Sonnet 5.6").performClick()
        assertEquals("sonnet", picked?.id)
    }

    @Test fun modelChips() {
        shot("model-chips", 220) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ModelChip("Opus 5.6", {}, ModelFamily.Claude)
                ModelChip("Qwen4-35B-A3B", {}, ModelFamily.Qwen)
                ModelChip("GPT-5", {}, ModelFamily.OpenAI)
            }
        }
        rule.onNodeWithText("Opus 5.6").assertIsDisplayed()
    }

    @Test fun messageLeftUnsentByStop() {
        var resent = 0
        shot("stop-not-sent", 260) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                UserBubble(UserItem("q1", "Also check the gate latch", queued = true))
                UserBubble(UserItem("q2", "And water the raised beds", failed = true), onResend = { resent++ })
            }
        }
        rule.onNodeWithText("Queued").assertIsDisplayed()
        rule.onNodeWithText("Not sent").assertIsDisplayed()
        rule.onNodeWithText("Retry").performClick()
        assertEquals(1, resent)
    }
}
