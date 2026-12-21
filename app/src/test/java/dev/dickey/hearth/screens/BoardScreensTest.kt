package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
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
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Issue #7: the work board, both themes (docs/screenshots/1.17.0). Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class BoardScreensTest {
    @get:Rule val rule = createComposeRule()

    private val sent = ArrayList<String>()

    private val md = """
        ```board Work board
        Widget plain-English states | chips, plain steps | deployed | 1.15.0
        Chart reference lines | in the picker | deployed | 1.14.1
        Cancel queued messages | CI green, branch up | ready | Ship: cancel queued messages
        Vision fix (server) | PR #1 green | ready | Ship: vision fix (hearth-server PR #1)
        Per-message queue cancel | needs a server command | next
        Colour exploration | issue #5, mockups first | next
        footer: Ship the vision fix to unblock colour work
        ```
    """.trimIndent()

    private fun host(): @Composable () -> Unit = {
        HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
            CompositionLocalProvider(
                LocalReplyEnv provides ReplyEnv(send = { sent += it }),
                LocalMsg provides MsgCtx("k1", "e1", false),
            ) {
                Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
            }
        }
    }

    @Test fun `work board in both themes`() {
        var light by mutableStateOf(false)
        rule.setContent {
            HearthTheme(if (light) ThemeChoice.Light else ThemeChoice.Dark, AccentChoice.Gold) {
                CompositionLocalProvider(
                    LocalReplyEnv provides ReplyEnv(send = { sent += it }),
                    LocalMsg provides MsgCtx("k1", "e1", false),
                ) {
                    Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.17.0/work-board-dark.png", RoborazziOptions())
        light = true; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.17.0/work-board-light.png", RoborazziOptions())
    }

    @Test fun `lanes carry their counts and the footer`() {
        rule.setContent(host())
        rule.onNodeWithText("Deployed").assertExists()
        rule.onNodeWithText("Ready — not deployed").assertExists()
        rule.onNodeWithText("Next").assertExists()
        rule.onNodeWithText("Ship the vision fix to unblock colour work").assertExists()
    }

    @Test fun `ship it sends the item-specific message`() {
        rule.setContent(host())
        val buttons = rule.onAllNodesWithText("Ship it")
        assertEquals(2, buttons.fetchSemanticsNodes().size)
        buttons[0].performClick()
        buttons[1].performClick()
        assertEquals(listOf("Ship: cancel queued messages", "Ship: vision fix (hearth-server PR #1)"), sent)
    }
}