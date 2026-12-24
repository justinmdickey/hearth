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
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.StepsContent
import dev.dickey.hearth.feature.chat.StepsOpen
import dev.dickey.hearth.feature.chat.WorkLine
import dev.dickey.hearth.feature.chat.WorkState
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

/** Issue #20: a run of thinking and tool calls is one line; opened, the steps show in order. Fake data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class WorkingGroupScreensTest {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(390.dp, 500.dp).background(Hearth.colors.background).padding(16.dp)) { content() } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.24.0/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.24.0/$name-light.png", RoborazziOptions())
    }

    private fun steps() = listOf<dev.dickey.hearth.feature.chat.ChatItem>(
        StepItem("k:1", StepKind.Thought, "thinking", output = "Checking the plan.", status = StepStatus.Done, startedAt = 0L),
        StepItem("t:1", StepKind.Search, "web_search", input = "{\"query\":\"example\"}", status = StepStatus.Done),
        StepItem("t:2", StepKind.Tool, "bash", input = "ls", status = StepStatus.Running, startedAt = 0L),
    )

    @Test fun collapsed() = shot("working-collapsed") {
        Column {
            WorkLine(Row.Working("working:k:1", steps(), WorkState.Live), {})
            WorkLine(Row.Working("working:k:1", steps().map { if (it is StepItem) it.copy(status = StepStatus.Done, endedAt = 42_000L) else it }), {})
        }
    }

    @Test fun opened() = shot("working-opened") {
        val work = Row.Working("working:k:1", steps(), WorkState.Live)
        StepsContent(StepsOpen(work), work, 14_000L)
    }
}
