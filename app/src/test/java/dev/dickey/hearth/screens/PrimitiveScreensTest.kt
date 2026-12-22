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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.Ui18
import dev.dickey.hearth.feature.chat.UiView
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

/** Issue #27 part 2: a `poll` primitive in dark and light (docs/screenshots/1.27.0). Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class PrimitiveScreensTest {
    @get:Rule val rule = createComposeRule()

    @org.junit.Before fun fresh() { dev.dickey.hearth.feature.chat.UiGuard.resetForTest(androidx.test.core.app.ApplicationProvider.getApplicationContext()) }

    private val sent = ArrayList<String>()

    private val json = """{"type":"poll","question":"Which colour should the next release use?","options":["Gold","Teal","Coral"],"multi":true}"""

    private fun block() = checkNotNull(Ui18.parse("x", json))

    @Composable private fun host() {
        HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) {
            CompositionLocalProvider(
                LocalReplyEnv provides ReplyEnv(send = { sent += it }),
                LocalMsg provides MsgCtx("k1", "e1", false),
            ) {
                Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { UiView(block()) }
            }
        }
    }

    @Test fun `poll shows the question and options and tapping does not send`() {
        sent.clear()
        rule.setContent { host() }
        rule.onNodeWithText("Which colour should the next release use?").assertExists()
        rule.onNodeWithText("Gold").assertExists()
        rule.onNodeWithText("Teal").assertExists()
        rule.onNodeWithText("Coral").assertExists()
        rule.onNodeWithText("Teal").performClick()
        rule.waitForIdle()
        assertTrue("poll selection is local only", sent.isEmpty())
    }

    @Test fun `poll in both themes`() {
        var light by mutableStateOf(false)
        rule.setContent {
            HearthTheme(if (light) ThemeChoice.Light else ThemeChoice.Dark, AccentChoice.Gold) {
                CompositionLocalProvider(
                    LocalReplyEnv provides ReplyEnv(send = { sent += it }),
                    LocalMsg provides MsgCtx("k1", "e1", false),
                ) {
                    Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { UiView(block()) }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Teal").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.27.0/poll-dark.png", RoborazziOptions())
        light = true; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.27.0/poll-light.png", RoborazziOptions())
    }
}