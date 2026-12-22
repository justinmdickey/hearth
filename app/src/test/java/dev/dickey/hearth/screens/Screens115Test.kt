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
import dev.dickey.hearth.feature.Release115SlashTest
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.Composer
import dev.dickey.hearth.feature.chat.ComposerLine
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.EffortContent
import dev.dickey.hearth.feature.chat.EffortLogic
import dev.dickey.hearth.feature.chat.LineKind
import dev.dickey.hearth.feature.chat.PanelContent
import dev.dickey.hearth.feature.chat.PanelUi
import dev.dickey.hearth.feature.chat.SlashCommands
import dev.dickey.hearth.feature.profiles.ModelPickerContent
import dev.dickey.hearth.model.ClaudeParse
import dev.dickey.hearth.model.CommandEntry
import dev.dickey.hearth.model.ModelInfo
import dev.dickey.hearth.net.parseObject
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

/** 1.15 (Claude Code integration) screens: the catalogue popup, the Claude model list, effort, the usage panel, the limit line. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class Screens115Test {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, height: Int = 600, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(360.dp, height.dp).background(Hearth.colors.background)) { content() }
            }
        }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.15.0/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.15.0/$name-light.png", RoborazziOptions())
    }

    /** The Claude Code catalogue in the server's order (docs/fixtures/commands-claude.json). */
    private val commands by lazy { SlashCommands.usable(Release115SlashTest.catalogue.commands) }

    @Test fun slashPopup() {
        var ran: CommandEntry? = null
        shot("slash-popup") {
            Column(Modifier.padding(top = 40.dp), verticalArrangement = Arrangement.Bottom) {
                Composer(ComposerState(text = "/", commands = commands), null, false, ChatActions(onRunCommand = { ran = it }), null, false, false)
            }
        }
        rule.onNodeWithText("/model").assertIsDisplayed()
        rule.onNodeWithText("Plan limits and this chat's cost").assertIsDisplayed()
        // A picker runs (opens its sheet) at once.
        rule.onNodeWithText("/model").performClick()
        assertEquals("model", ran?.name)
    }

    @Test fun slashPopupPrefix() {
        // "/co" fits two commands: Send does nothing and the popup stays, so both show.
        shot("slash-popup-prefix", 420) {
            Column(Modifier.padding(top = 40.dp), verticalArrangement = Arrangement.Bottom) {
                Composer(ComposerState(text = "/co", commands = commands), null, false, ChatActions(), null, false, false)
            }
        }
        rule.onNodeWithText("/context").assertIsDisplayed()
        rule.onNodeWithText("/compact").assertIsDisplayed()
    }

    @Test fun slashPopupSkill() {
        var typed: String? = null
        shot("slash-popup-skill", 420) {
            Column(Modifier.padding(top = 40.dp), verticalArrangement = Arrangement.Bottom) {
                Composer(ComposerState(text = "/g", commands = commands), null, false, ChatActions(onText = { typed = it }), null, false, false)
            }
        }
        rule.onNodeWithText("/garden-plan").assertIsDisplayed()
        rule.onNodeWithText("Skill").assertIsDisplayed()
        rule.onNodeWithText("Plan the week's garden jobs").assertIsDisplayed()
        // A command with arguments fills the field.
        rule.onNodeWithText("/garden-plan").performClick()
        assertEquals("/garden-plan ", typed)
    }

    @Test fun claudeModelSheet() {
        // As docs/fixtures/models-claude.json (the server's names and descriptions).
        val models = listOf(
            ModelInfo("opus", "Claude Opus", "claude-code", 1_000_000, available = true, resolvedModel = "claude-opus-5-5", description = "Most capable"),
            ModelInfo("sonnet", "Claude Sonnet", "claude-code", 1_000_000, available = true, resolvedModel = "claude-sonnet-5-5", description = "Fast and capable"),
            ModelInfo("haiku", "Claude Haiku", "claude-code", 200_000, description = "Fastest"),
            ModelInfo("fable", "Claude Fable", "claude-code", 1_000_000, available = false, reason = "Not available on this plan", description = "Claude Fable"),
            ModelInfo("opusplan", "Claude Opus Plan", "claude-code", 1_000_000, description = "Opus plans, Sonnet does the work"),
        )
        var picked: ModelInfo? = null
        shot("claude-models", 700) {
            ModelPickerContent(models, mapOf("claude-code" to "Claude Code"), models[0].ref, emptyList(), "Work", null, false, { picked = it }, {})
        }
        rule.onNodeWithText("Not available on this plan").assertIsDisplayed()
        rule.onNodeWithText("claude-opus-5-5").assertIsDisplayed()
        rule.onNodeWithText("Most capable · 1M").assertIsDisplayed()
        rule.onNodeWithText("Opus Plan").assertIsDisplayed()
        // Muted, still tappable.
        rule.onNodeWithText("Not available on this plan").performClick()
        assertEquals("fable", picked?.id)
    }

    @Test fun effortSheet() {
        var picked: String? = null
        shot("effort-sheet", 520) { EffortContent(EffortLogic.CLAUDE_LEVELS, "high", "Opus", { picked = it }) }
        rule.onNodeWithText("Extra high").assertIsDisplayed()
        rule.onNodeWithText("Extra high").performClick()
        assertEquals("xhigh", picked)
    }

    @Test fun usagePanel() {
        val panel = ClaudeParse.panel(parseObject(Release115SlashTest.fixture("panel-usage.json"))!!, "Usage")
        shot("usage-panel", 900) { PanelContent(PanelUi("usage", panel.title, panel)) }
        rule.onNodeWithText("Usage").assertIsDisplayed()
        rule.onNodeWithText("Plan limits").assertIsDisplayed()
        rule.onNodeWithText("Weekly limit nearly reached; resets Mon 6:00").assertIsDisplayed()
        rule.onNodeWithText("Weekly (7 d) · resets Mon 6:00").assertIsDisplayed()
        rule.onNodeWithText("Close to the limit").assertIsDisplayed()
        rule.onNodeWithText("This chat").assertIsDisplayed()
        rule.onNodeWithText("As of 12 min ago").assertIsDisplayed()
        rule.onNodeWithText("$0.42").assertIsDisplayed()
    }

    @Test fun statusPanel() {
        val panel = ClaudeParse.panel(parseObject(Release115SlashTest.fixture("panel-status.json"))!!, "Status")
        shot("status-panel", 620) { PanelContent(PanelUi("status", panel.title, panel)) }
        // Drawn from its ui block, not the text.
        rule.onNodeWithText("Claude Opus (claude-opus-5-5)").assertIsDisplayed()
        rule.onNodeWithText("MCP servers").assertIsDisplayed()
        rule.onNodeWithText("calendar").assertIsDisplayed()
        rule.onAllNodesWithText(panel.text).assertCountEquals(0)
    }

    @Test fun statusPanelTextOnly() {
        shot("status-panel-text", 300) { PanelContent(PanelUi("status", "Status", dev.dickey.hearth.model.Panel("Status", "Claude Code 2.1 · Opus · effort high\nWorking folder: garden"))) }
        rule.onNodeWithText("Claude Code 2.1 · Opus · effort high\nWorking folder: garden").assertIsDisplayed()
    }

    @Test fun rateLimitLine() {
        shot("rate-limit", 260) {
            Column(Modifier.padding(top = 40.dp)) {
                Composer(ComposerState(), null, false, ChatActions(), null, false, false, rateLimit = "Weekly limit 92% · resets Thu 9:00")
            }
        }
        rule.onNodeWithText("Weekly limit 92% · resets Thu 9:00").assertIsDisplayed()
    }

    @Test fun effortDoneLine() {
        shot("effort-done", 260) {
            Column(Modifier.padding(top = 40.dp)) {
                Composer(ComposerState(), ComposerLine(LineKind.Quiet, EffortLogic.doneLine("high"), null), false, ChatActions(), null, false, false)
            }
        }
        rule.onNodeWithText("Effort: high").assertIsDisplayed()
    }
}
