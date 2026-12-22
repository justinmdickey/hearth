package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Issue #27 part 1: sparkline and quote primitives. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class PrimitiveScreensTest {
    @get:Rule val rule = createComposeRule()

    @Before fun fresh() {
        dev.dickey.hearth.feature.chat.UiGuard.resetForTest(androidx.test.core.app.ApplicationProvider.getApplicationContext())
    }

    private fun shot(name: String, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                    Box(Modifier.size(390.dp, 500.dp).background(Hearth.colors.background).padding(16.dp)) { content() }
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.27.0/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.27.0/$name-light.png", RoborazziOptions())
    }

    private fun view(json: String) = Ui18.parse("ui", json)!!

    @Test fun sparkline() = shot("sparkline") {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            UiView(view("""{"type":"sparkline","values":[12,18,14,22,19,24],"label":"Example readings","unit":"°C"}"""))
            UiView(view("""{"type":"sparkline","values":[4,4,4]}"""))
        }
    }

    @Test fun quote() = shot("quote") {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            UiView(view("""{"type":"quote","text":"Less, but better.","source":"Dieter Rams"}"""))
            UiView(view("""{"type":"quote","text":"Simplicity is the soul of efficiency."}"""))
        }
    }
}