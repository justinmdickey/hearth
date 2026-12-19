package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.profiles.ModelPickerContent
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

/** 1.10: the model chip in the composer row and the model picker, at 360 dp in both themes (docs/screenshots/1.10). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class Screens110Test {
    @get:Rule val rule = createComposeRule()

    private val models = listOf(
        ModelInfo("qwen4-35b-a3b", "Qwen4-35B-A3B", "llm-collective", 262144, images = true, costIn = 0.0, costOut = 0.0),
        ModelInfo("small-8b", "Small 8B", "llm-collective", 32768, costIn = 0.0, costOut = 0.0),
        ModelInfo("anthropic/claude-sonnet-5-5", "Anthropic: Claude Sonnet 5.5", "openrouter", 1_000_000, images = true, costIn = 3.0, costOut = 15.0),
        ModelInfo("meta/llama-4-70b", "Llama 4 70B", "openrouter", 131072, costIn = 0.35, costOut = 0.4),
        ModelInfo("my-local-7b", "my-local-7b", "my-box", null, costIn = 0.0, costOut = 0.0),
    )
    private val names = mapOf("llm-collective" to "LLM Collective", "openrouter" to "OpenRouter", "my-box" to "My box")

    private fun shot(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.width(360.dp).background(Hearth.colors.background)) { content() } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.10/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.10/$name-light.png", RoborazziOptions())
    }

    @Test fun `the picker groups by provider, lists recent first, and offers the default after a pick`() {
        var picked: ModelInfo? by mutableStateOf(null)
        val recent = listOf(ModelRef("openrouter", "anthropic/claude-sonnet-5-5"))
        shot("picker") { ModelPickerContent(models, names, ModelRef("llm-collective", "qwen4-35b-a3b"), recent, "Work", picked, false, { picked = it }, {}, null) }
        rule.onNodeWithText("RECENT").assertExists(); rule.onNodeWithText("LLM COLLECTIVE").assertExists(); rule.onNodeWithText("OPENROUTER").assertExists()
        rule.onNodeWithText("262K · Free").assertExists(); rule.onNodeWithText("— · Free").assertExists(); rule.onNodeWithText("131K · \$0.35 / \$0.4 per M").assertExists()
        rule.onNodeWithText("Small 8B").performClick()
        assertEquals("small-8b", picked?.id)
        rule.onNodeWithText("Using Small 8B").assertExists(); rule.onNodeWithText("Make default for Work").assertExists()
    }

    @Test fun `search narrows the list`() {
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ModelPickerContent(models, names, null, emptyList(), null, null, false, {}, {}, null) } }
        rule.onNodeWithText("Search models").performTextInput("llama")
        rule.onNodeWithText("Llama 4 70B").assertExists(); rule.onNodeWithText("Small 8B").assertDoesNotExist()
    }

    @Test fun `the composer row shows the model chip and still fits`() {
        val chat = ChatState(attached = true, transcript = Transcript(items = listOf(UserItem("u:1", "Hi"), AssistantItem("a:2:0", "Hello."))))
        shot("composer-chip") { Box(Modifier.size(360.dp, 560.dp)) { ChatContent(null, chat, 0L, ComposerState(), ChatActions(modelName = "Claude Sonnet 5.5")) } }
        rule.onNodeWithText("Claude Sonnet 5.5").assertExists()
    }
}
