package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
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

/** Issue #27 part 4: the overlap primitive, both themes (docs/screenshots/1.27.0). Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class PrimitiveScreensTest {
    @get:Rule val rule = createComposeRule()

    private val md = """
        ```ui
        {"type":"overlap","title":"Team overlap","window":{"start":"09:00","end":"12:00"},"people":[{"name":"Alex","free":[["09:00","10:30"],["11:00","12:00"]]},{"name":"Sam","free":[["09:30","11:00"]]},{"name":"Priya","free":[["09:00","11:30"]]},{"name":"Jordan","free":[["10:00","12:00"]]}]}
        ```
    """.trimIndent()

    @Test fun `overlap in both themes`() {
        var light by mutableStateOf(false)
        rule.setContent {
            HearthTheme(if (light) ThemeChoice.Light else ThemeChoice.Dark, AccentChoice.Gold) {
                CompositionLocalProvider(
                    LocalReplyEnv provides ReplyEnv(send = {}),
                    LocalMsg provides MsgCtx("k1", "e1", false),
                ) {
                    Box(Modifier.size(390.dp, 500.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.27.0/overlap-dark.png", RoborazziOptions())
        light = true; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.27.0/overlap-light.png", RoborazziOptions())
    }

    @Test fun `overlap shows people and the all free row`() {
        rule.setContent {
            HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
                CompositionLocalProvider(
                    LocalReplyEnv provides ReplyEnv(send = {}),
                    LocalMsg provides MsgCtx("k1", "e1", false),
                ) {
                    Box(Modifier.padding(16.dp)) { MarkdownText(md, false) }
                }
            }
        }
        rule.onNodeWithText("Team overlap").assertExists()
        rule.onNodeWithText("Alex").assertExists()
        rule.onNodeWithText("Priya").assertExists()
        rule.onNodeWithText("All free").assertExists()
    }
}