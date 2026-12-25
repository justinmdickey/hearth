package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.MarkdownText
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.MsgCtx
import dev.dickey.hearth.reply.ReplyEnv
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

/** Issue #1 continuation: grouped (side-by-side) bar charts, in both themes (docs/screenshots/1.18.0). Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class GroupedChartScreensTest {
    @get:Rule val rule = createComposeRule()

    private val grouped = "```chart bar\nunit: kWh\n| Month | Heating | Cooling | Hot water |\n|---|---|---|---|\n| Jan | 22 | 4 | 9 |\n| Feb | 35 | 6 | 8 |\n| Mar | 18 | 12 | 11 |\n```"

    @Test fun `a grouped bar chart in both themes`() {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                    Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(grouped, false) }
                }
            }
        }
        theme = ThemeChoice.Dark; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.18.0/chart-grouped-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.18.0/chart-grouped-light.png", RoborazziOptions())
    }

    @Test fun `the legend names every series and the axis carries the unit`() {
        rule.setContent {
            HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                    Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(grouped, false) }
                }
            }
        }
        rule.onNodeWithText("Heating").assertExists()
        rule.onNodeWithText("Cooling").assertExists()
        rule.onNodeWithText("Hot water").assertExists()
        rule.onNodeWithText("40 kWh").assertExists()   // the top of the scale, in the chart's unit
    }
}