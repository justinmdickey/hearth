package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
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

/** Issue #1: charts with a reference line, in both themes (docs/screenshots/1.14.1), and the caption. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class ChartRefScreensTest {
    @get:Rule val rule = createComposeRule()

    private val line = "```chart line\nunit: GB\nref: 32 limit\n| Day | Used |\n|---|---|\n| Mon | 12 |\n| Tue | 30 |\n| Wed | 41 |\n| Thu | 22 |\n```"
    private val bar = "```chart bar\nref: 32\n| Week | GB |\n|---|---|\n| W1 | 12 |\n| W2 | 28 |\n| W3 | 35 |\n```"

    private fun host(md: String, theme: ThemeChoice): @Composable () -> Unit = {
        HearthTheme(theme, AccentChoice.Gold) {
            CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
            }
        }
    }

    @Test fun `charts with a reference line in both themes`() {
        var theme by mutableStateOf(ThemeChoice.Dark)
        var md by mutableStateOf(line)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                    Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
                }
            }
        }
        listOf("line" to line, "bar" to bar).forEach { (name, text) ->
            md = text; theme = ThemeChoice.Dark; rule.waitForIdle()
            rule.onRoot().captureRoboImage("../docs/screenshots/1.14.1/chart-ref-$name-dark.png", RoborazziOptions())
            theme = ThemeChoice.Light; rule.waitForIdle()
            rule.onRoot().captureRoboImage("../docs/screenshots/1.14.1/chart-ref-$name-light.png", RoborazziOptions())
        }
    }

    @Test fun `the reference caption names the value under the chart`() {
        rule.setContent(host(line, ThemeChoice.Dark))
        rule.onNodeWithText("— limit 32 GB").assertExists()
    }

    @Test fun `a bar chart without a label says Reference`() {
        rule.setContent(host(bar, ThemeChoice.Dark))
        rule.onNodeWithText("— Reference 32 GB").assertExists()
    }
}