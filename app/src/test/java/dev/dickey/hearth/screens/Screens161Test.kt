package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.*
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

/** 1.6.1 screenshots (fake data), light and dark: chart with units and long labels, and aligned step-row chevrons. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class Screens161Test {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(390.dp, 500.dp).background(Hearth.colors.background).padding(16.dp)) { content() } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.6.1/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.6.1/$name-light.png", RoborazziOptions())
    }

    @Test fun chartUnits() = shot("chart-units") {
        val md = "```chart bar\nunit: GB\n| Model | Size |\n|---|---|\n| Qwen3.8 27B Q4_K_M | 16 |\n| Llama 3.1 8B | 4.9 |\n| Gemma 12B instruct, long name for a long file | 7.3 |\n| Phi | 2.3 |\n```"
        Column { Markdown.parse(md).forEachIndexed { i, b -> BlockView(b, i) } }
    }

    @Test fun stepRowsAlign() = shot("step-rows") {
        Column(verticalArrangementSpace()) {
            WorkLine(Row.Working("working:t:1", listOf(StepItem("t:1", StepKind.Tool, "bash", status = StepStatus.Done))), {})
            val work = Row.Working("working:t:1", listOf(StepItem("t:1", StepKind.Tool, "bash", status = StepStatus.Done), StepItem("k:1", StepKind.Thought, "thinking", status = StepStatus.Done),
                StepItem("t:2", StepKind.Search, "web_search", input = "{\"query\":\"x\"}", status = StepStatus.Running, startedAt = 0L)), WorkState.Live)
            StepsContent(StepsOpen(work), work, 14_000L)
        }
    }
    private fun verticalArrangementSpace() = Modifier.fillMaxSize()
}
