package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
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

/** Issue #5, treatment D: callouts and notices as tinted blocks with a state-coloured left edge, in both themes. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class NoticeScreensTest {
    @get:Rule val rule = createComposeRule()

    private fun ui(json: String) = "```ui\n$json\n```"

    private val md = listOf(
        "> [!WARNING]\n> The backup drive is 94% full; the next nightly may fail.",
        ui("""{"type":"notice","level":"warning","title":"Certificate expires soon","text":"The media server certificate expires in 9 days. Renew it from Settings."}"""),
        ui("""{"type":"notice","level":"info","text":"A new version is ready to install."}"""),
        ui("""{"type":"notice","level":"success","title":"Backup finished","text":"2.4 GB archived, 12,308 files, 9 min."}"""),
    ).joinToString("\n\n")

    private fun host(): @Composable () -> Unit = {
        CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(send = {}), LocalMsg provides MsgCtx("k1", "e1", false)) {
            Column(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
        }
    }

    @Test fun `notices in both themes`() {
        var light by mutableStateOf(false)
        rule.setContent { HearthTheme(if (light) ThemeChoice.Light else ThemeChoice.Dark, AccentChoice.Gold) { host()() } }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.18.0/notice-dark.png", RoborazziOptions())
        light = true; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.18.0/notice-light.png", RoborazziOptions())
    }

    @Test fun `a plain notice without a title is only its words, and one that warns keeps its word`() {
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { host()() } }
        rule.onNodeWithText("Info").assertDoesNotExist()                 // "Info" over a tip says nothing
        rule.onNodeWithText("A new version is ready to install.").assertExists()
        rule.onNodeWithText("Certificate expires soon").assertExists()
        rule.onNodeWithText("Warning").assertExists()                    // the markdown callout keeps its kind word
    }
}