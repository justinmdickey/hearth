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
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.MarkdownText
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.MsgCtx
import dev.dickey.hearth.reply.ReplyEnv
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Issue #1: the gauge block, both themes (docs/screenshots/1.17.0). Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class GaugeScreensTest {
    @get:Rule val rule = createComposeRule()

    private val md = """
        ```gauge Memory use
        label: Memory used
        value: 22.4
        unit: GB
        max: 32
        threshold: 28
        note: cleanup ran last week; it helps for a few days
        ```

        ```gauge Backup size
        label: Last backup
        value: 9.1
        unit: GB
        threshold: 8
        ```
    """.trimIndent()

    private fun host(): @Composable () -> Unit = {
        HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
            CompositionLocalProvider(
                LocalReplyEnv provides ReplyEnv(send = {}),
                LocalMsg provides MsgCtx("k1", "e1", false),
            ) {
                Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
            }
        }
    }

    @Test fun `gauge in both themes`() {
        var light by mutableStateOf(false)
        rule.setContent {
            HearthTheme(if (light) ThemeChoice.Light else ThemeChoice.Dark, AccentChoice.Gold) {
                CompositionLocalProvider(
                    LocalReplyEnv provides ReplyEnv(send = {}),
                    LocalMsg provides MsgCtx("k1", "e1", false),
                ) {
                    Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.17.0/gauge-dark.png", RoborazziOptions())
        light = true; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.17.0/gauge-light.png", RoborazziOptions())
    }

    @Test fun `a gauge shows its label value, limits and threshold`() {
        rule.setContent(host())
        rule.onNodeWithText("Memory use").assertExists()
        rule.onNodeWithText("Memory used").assertExists()
        rule.onNodeWithText("22.4GB").assertExists()
        rule.onAllNodesWithText("0").assertCountEquals(2)                        // both gauges default their min to 0
        rule.onNodeWithText("32").assertExists()
        rule.onNodeWithText("100").assertExists()                                // the second gauge defaults its max to 100
        rule.onNodeWithText("Limit 28GB").assertExists()
        rule.onNodeWithText("cleanup ran last week; it helps for a few days").assertExists()
    }

    @Test fun `past the threshold says so`() {
        rule.setContent(host())
        rule.onNodeWithText("Over the limit of 8GB").assertExists()
    }

    @Test fun `a malformed gauge still shows as code`() {
        rule.setContent {
            HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
                CompositionLocalProvider(
                    LocalReplyEnv provides ReplyEnv(send = {}),
                    LocalMsg provides MsgCtx("k1", "e1", false),
                ) {
                    Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText("```gauge\nvalue: lots\n```", false) }
                }
            }
        }
        rule.onNodeWithText("value: lots").assertExists()
    }
}