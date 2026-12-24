package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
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

/** 1.12.2: a real `ui` reply that crashed the app. No `ui` block may ever take the app down. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class Release122Test {
    @get:Rule val rule = createComposeRule()

    @org.junit.Before fun fresh() { dev.dickey.hearth.feature.chat.UiGuard.resetForTest(androidx.test.core.app.ApplicationProvider.getApplicationContext()) }

    private fun fixture(name: String) = javaClass.classLoader!!.getResource("fixtures/$name")!!.readText()
    private fun block(json: String) = "Here you go.\n\n```ui\n$json\n```\n\nAnything else?"

    private fun draw(md: String, theme: ThemeChoice = ThemeChoice.Dark) {
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                    Column(Modifier.verticalScroll(rememberScrollState()).width(360.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(md, false) }
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun `the exact reply that crashed 1 12 1 draws in both themes`() {
        draw(block(fixture("ui-crash-1219.json")))
        rule.onNodeWithText("Needs attention").assertExists()
        rule.onNodeWithText("server-a guests").assertExists()
    }

    @Test fun `the same reply in the light theme`() { draw(block(fixture("ui-crash-1219.json")), ThemeChoice.Light); rule.onNodeWithText("cluster-b (kube)").assertExists() }

    /** Every container around every leaf, at 360 dp: nothing may throw while measuring (a table or chart inside a grid, a row, a card, tabs, a section). */
    @Test fun `every container around every leaf draws`() {
        val leaves = listOf(
            """{"type":"table","columns":["A","B","C"],"rows":[["1","2","3"],["4","5","6"]]}""",
            """{"type":"table","columns":["A","B","C","D","E"],"rows":[["1","2","3","4","5"]]}""",
            """{"type":"meter","label":"Disk","value":82,"unit":"%"}""", """{"type":"stat","label":"Load","value":"1.4","level":"success"}""",
            """{"type":"chart","kind":"bar","labels":["a","b"],"series":[{"name":"s","values":[1,2]}]}""",
            """{"type":"notice","level":"warning","text":"x"}""", """{"type":"tags","items":["a","b"]}""", """{"type":"text","text":"hello"}""",
            """{"type":"choices","id":"c","prompt":"Go?","options":["Yes","No"]}""", """{"type":"timeline","events":[{"time":"9:00","title":"A"},{"time":"10:00","title":"B"}]}""",
        )
        val containers = listOf("grid", "stack", "card", "section")
        val parts = ArrayList<String>()
        for (c in containers) for (l in leaves) {
            val inner = if (c == "stack") """{"type":"stack","row":true,"children":[$l,$l]}""" else """{"type":"$c","children":[$l,$l]}"""
            parts += """{"type":"grid","children":[{"type":"card","title":"t","children":[$inner]},{"type":"card","children":[$inner]}]}"""
            parts += inner
        }
        val md = parts.joinToString("\n\n") { "```ui\n$it\n```" }
        draw(md); rule.onAllNodesWithText("hello").onFirst().assertExists()
    }

    @Test fun `a block that died while drawing is not drawn again`() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val b = dev.dickey.hearth.feature.chat.Ui18.parse("ui", fixture("ui-crash-1219.json"))!!
        val key = dev.dickey.hearth.feature.chat.UiGuard.key(b)
        // The process "died" mid-draw: the note is left behind. The next start reads it.
        ctx.getSharedPreferences("hearth_ui_guard", android.content.Context.MODE_PRIVATE).edit().putString("drawing", key).commit()
        dev.dickey.hearth.feature.chat.UiGuard.forgetLoaded()   // a new process: storage is read again
        draw(block(fixture("ui-crash-1219.json")))
        rule.onNodeWithText("This layout could not be drawn").assertExists()
        rule.onNodeWithText("Needs attention", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Source").performClick()
        rule.onNodeWithText("Needs attention", substring = true).assertExists()
        rule.onNodeWithText("Needs attention").assertDoesNotExist()
    }

    /** The screenshots in docs/screenshots/1.12.2 (generic names only: this repo is public). Run with recordRoborazziDebug. */
    @Test fun `screenshots of the reply`() {
        var theme by androidx.compose.runtime.mutableStateOf(ThemeChoice.Dark)
        rule.setContent {
            HearthTheme(theme, AccentChoice.Gold) {
                CompositionLocalProvider(LocalReplyEnv provides ReplyEnv(), LocalMsg provides MsgCtx("k1", "e1", false)) {
                    Box(Modifier.width(360.dp).requiredHeight(2300.dp).background(Hearth.colors.background).padding(16.dp)) { MarkdownText(block(fixture("ui-crash-1219.json")), false) }
                }
            }
        }
        for (t in listOf(ThemeChoice.Dark, ThemeChoice.Light)) {
            theme = t; rule.waitForIdle()
            rule.onRoot().captureRoboImage("../docs/screenshots/1.12.2/ui-reply-${t.name.lowercase()}.png", RoborazziOptions())
        }
    }
}
