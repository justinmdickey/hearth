package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.LastRun
import dev.dickey.hearth.feature.chat.RunStatus
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.profiles.ProfileItem
import dev.dickey.hearth.feature.profiles.ProfileUi
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The speed while the model writes, in the line above the field, and the turn's average under its reply. Invented data only: docs/screenshots/speed. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxhdpi")
class SpeedScreensTest {
    @get:Rule val rule = createComposeRule()

    private val header = ChatHeaderUi(id = "c1", title = "Garden shed inventory", profile = ProfileUi(ProfileItem("personal", "Personal", Color(AccentChoice.Gold.value), 3, "home"), emptyList()))
    private val question = UserItem("u:1", "What is missing from the shed?")
    private val answer = AssistantItem("a:9", "Two things are missing: the **hedge trimmer** and the spare hose reel.", stop = "stop")
    private var speed: Int? = 42
    private var chat by mutableStateOf(ChatState())
    private var seconds by mutableStateOf(13L)
    private var theme by mutableStateOf(ThemeChoice.Dark)

    private fun live(status: RunStatus? = null) = ChatState(attached = true, transcript = Transcript(running = true, items = listOf(question, answer.copy(stop = null, streaming = true))), runSince = 0L, runStatus = status)

    private fun show(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        val actions = ChatActions(header = header, modelName = "Opus", speed = { speed })
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.fillMaxSize().background(Hearth.colors.background).testTag("shot")) { ChatContent(null, chat, 0L, ComposerState(dictationAvailable = true), actions, runElapsedSec = seconds) } } }
    }

    private fun settle() { rule.waitForIdle(); rule.mainClock.advanceTimeBy(700); rule.waitForIdle() }
    private fun shoot(name: String) = listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light").forEach { (t, label) ->
        theme = t; settle()
        rule.onNodeWithTag("shot").captureRoboImage("../docs/screenshots/speed/$name-$label.png", RoborazziOptions())
    }

    private fun node(part: String) = rule.onAllNodes(hasText(part, substring = true)).fetchSemanticsNodes()
    private fun words(part: String): String = node(part).single().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") { it.text }

    private fun liveAndFinished(name: String, scale: Float, says: String) {
        speed = null; chat = live(); show(scale); settle()
        assertEquals("nothing to say yet", 0, node("tok/s").size)
        speed = 42; settle()
        assertEquals(says, words("tok/s"))
        val height = node("tok/s").single().size.height
        shoot("live-$name")
        // Another number has the same shape and the same height.
        for (n in listOf(9, 188)) { speed = n; settle(); assertEquals(says.replace("42", "$n"), words("tok/s")); assertEquals(height, node("tok/s").single().size.height) }
        speed = null; settle()
        assertEquals("a tool runs", 0, node("tok/s").size)
        chat = ChatState(attached = true, transcript = Transcript(items = listOf(question, answer)), lastRun = LastRun(42, 1240, 295)); settle()
        assertEquals("42 tok/s · 1,240 tokens in 30s", words("tok/s"))
        shoot("finished-$name")
    }

    @Test fun `360 dp`() = liveAndFinished("360", 1f, "Working · 13 s · ~42 tok/s")
    @Test fun `360 dp, large text`() = liveAndFinished("360-large", 1.3f, "13 s · ~42 tok/s")
    @Test fun `360 dp, the largest text`() = liveAndFinished("360-largest", 2f, "13 s · ~42 tok/s")
    @Test @Config(qualifiers = "w412dp-h732dp-xxhdpi") fun `412 dp`() = liveAndFinished("412", 1f, "Working · 13 s · ~42 tok/s")
    @Test @Config(qualifiers = "w412dp-h732dp-xxhdpi") fun `412 dp, large text`() = liveAndFinished("412-large", 1.3f, "Working · 13 s · ~42 tok/s")

    @Test fun `what else goes on gives its place to the speed, and takes it back`() {
        chat = live(RunStatus(subagents = 1)); seconds = 372; show(1f); settle()
        assertEquals("Working · 6 min · ~42 tok/s", words("Working"))
        speed = null; settle()
        assertEquals("Working · 6 min · 1 subagent", words("Working"))
    }

    @Test fun `a turn without a reply does not put its average under the one before`() {
        chat = ChatState(attached = true, transcript = Transcript(items = listOf(question, answer, UserItem("u:2", "And the garage?"))), lastRun = LastRun(42, 1240, 295)); show(1f); settle()
        assertEquals(0, node("tok/s").size)
    }
}
