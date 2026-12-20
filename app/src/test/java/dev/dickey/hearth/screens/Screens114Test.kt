package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.brain.SchedulePickerContent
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

/** 1.14 screenshots: the When dialog at the two common phone widths. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class Screens114Test {
    @get:Rule val rule = createComposeRule()

    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
    private fun shot(name: String, width: Int) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                Box(Modifier.size(width.dp, 780.dp).background(Hearth.colors.background).padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Hearth.colors.raised)) {
                        var days by androidx.compose.runtime.remember { mutableStateOf(setOf(1, 2, 3, 4, 5)) }
                        val t = androidx.compose.material3.rememberTimePickerState(11, 45, is24Hour = false)
                        SchedulePickerContent(days, { days = it }, t, {}, {})
                    }
                }
            }
        }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.14.0/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.14.0/$name-light.png", RoborazziOptions())
    }

    @Test @Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi") fun whenDialog360() = shot("when-360", 360)
    @Test @Config(sdk = [34], qualifiers = "w411dp-h900dp-xxhdpi") fun whenDialog411() = shot("when-411", 411)

    private fun chatShot(name: String, accent: AccentChoice, profile: dev.dickey.hearth.feature.profiles.ProfileItem, family: dev.dickey.hearth.ui.components.ModelFamily, model: String) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, accent) {
                androidx.compose.foundation.layout.Column(Modifier.size(360.dp, 200.dp).background(Hearth.colors.background).padding(horizontal = 8.dp)) {
                    dev.dickey.hearth.feature.shell.ChatHeader(dev.dickey.hearth.feature.shell.ChatHeaderUi(id = "c1", title = "Fix the garden gate", profile = dev.dickey.hearth.feature.profiles.ProfileUi(profile, listOf(profile))))
                    Box(Modifier.padding(16.dp)) { dev.dickey.hearth.feature.chat.ModelChip(model, {}, family) }
                }
            }
        }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.14.0/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.14.0/$name-light.png", RoborazziOptions())
    }

    @Test fun personalChat() = chatShot("chat-personal", AccentChoice.Gold, dev.dickey.hearth.feature.profiles.ProfileItem("personal", "Personal", androidx.compose.ui.graphics.Color(AccentChoice.Gold.value), 3, "home"), dev.dickey.hearth.ui.components.ModelFamily.Claude, "Opus 5.5")
    @Test fun workChat() = chatShot("chat-work", AccentChoice.Blue, dev.dickey.hearth.feature.profiles.ProfileItem("work", "Work", androidx.compose.ui.graphics.Color(AccentChoice.Blue.value), 1, "briefcase"), dev.dickey.hearth.ui.components.ModelFamily.Qwen, "Qwen4-35B-A3B")

    @Test fun modelPicker() {
        val models = listOf(
            dev.dickey.hearth.model.ModelInfo("claude-opus-5.5", "Claude Opus 5.5", "anthropic", 1_000_000), dev.dickey.hearth.model.ModelInfo("qwen4-35b-a3b", "Qwen: Qwen4-35B-A3B", "qwen", 262_144),
            dev.dickey.hearth.model.ModelInfo("glm-4.6", "Z.ai: GLM 4.6", "z-ai", 200_000), dev.dickey.hearth.model.ModelInfo("minimax-m2", "MiniMax: MiniMax M2", "minimax", 200_000),
            dev.dickey.hearth.model.ModelInfo("mistral-large-3", "Mistral: Mistral Large 3", "mistralai", 128_000), dev.dickey.hearth.model.ModelInfo("gpt-5", "OpenAI: GPT-5", "openai", 400_000))
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(360.dp, 760.dp).background(Hearth.colors.background)) {
            dev.dickey.hearth.feature.profiles.ModelPickerContent(models, emptyMap(), models[1].ref, listOf(models[0].ref), "Work", null, false, {}, {})
        } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.14.0/picker-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.14.0/picker-light.png", RoborazziOptions())
    }
}
