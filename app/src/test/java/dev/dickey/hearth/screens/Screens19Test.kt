package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.ContextCard
import dev.dickey.hearth.feature.chat.ContextUsage
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.profiles.ProfileItem
import dev.dickey.hearth.feature.profiles.ProfileSheetContent
import dev.dickey.hearth.feature.profiles.ProfileUi
import dev.dickey.hearth.net.parseObject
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

/** 1.9: the profile bar, the switcher, folded earlier topics and the context card with the profile's threshold (docs/screenshots/1.9), at 360 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class Screens19Test {
    @get:Rule val rule = createComposeRule()

    private val personal = ProfileItem("personal", "Personal", Color(AccentChoice.Gold.value), 7)
    private val work = ProfileItem("work", "Work", Color(AccentChoice.Blue.value), 2)
    private val home = ProfileItem("homelab", "Homelab", Color(AccentChoice.Teal.value), 0)
    private fun ui(active: ProfileItem, onSwitch: (String) -> Unit = {}) = ProfileUi(active, listOf(personal, home, work), onSwitch)
    private fun topic(text: String) = TranscriptReducer.fromEntries(listOf(parseObject("""{"type":"message","id":"e","timestamp":"2026-12-18T10:00:01Z","message":{"role":"user","timestamp":5,"content":"$text"}}""")!!))

    private fun shot(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.width(360.dp).background(Hearth.colors.background)) { content() } } }
        rule.onRoot().captureRoboImage("../docs/screenshots/1.9/$name-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.9/$name-light.png", RoborazziOptions())
    }

    @Test fun `the switcher lists profiles with topics and switches on tap`() {
        var picked: String? = null
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.width(360.dp).background(Hearth.colors.background).padding(16.dp)) { ProfileSheetContent(ui(personal) { picked = it }, {}) } } }
        rule.onNodeWithText("7 topics").assertExists(); rule.onNodeWithText("1 topic", substring = false).assertDoesNotExist(); rule.onNodeWithText("Manage").assertExists()
        rule.onRoot().captureRoboImage("../docs/screenshots/1.9/switcher-dark.png", RoborazziOptions())
        theme = ThemeChoice.Light; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/1.9/switcher-light.png", RoborazziOptions())
        rule.onNodeWithText("Work").performClick()
        assertEquals("work", picked)
    }

    // 1.13 (brief, "Earlier conversations" and "Show older topics" are gone: each chat is its own named chat, found in the drawer).
    @Test fun `the chat has no earlier-topics rows and no profile on the bar`() {
        val now = Transcript(items = listOf(UserItem("u:9", "Where were we?"), AssistantItem("a:9:0", "On the **tax** list.")))
        val chat = ChatState(attached = true, transcript = now, history = listOf(topic("Plan the trip"), topic("Taxes")), historyTitles = listOf("Trip planning", "Taxes 2026"), moreEarlier = "s-1")
        shot("chat-profile") { Box(Modifier.size(360.dp, 700.dp)) { ChatContent(null, chat, 0L, ComposerState(), ChatActions(profile = ui(work))) } }
        rule.onNodeWithText("Where were we?").assertExists()
        rule.onNodeWithText("Earlier: Trip planning").assertDoesNotExist(); rule.onNodeWithText("Show older topics").assertDoesNotExist()
    }

    @Test fun `the context card marks the profile's threshold`() {
        val u = ContextUsage(130_000, 262_144, 49.6, listOf("system" to 5000L, "tools" to 2000L, "summary" to 0L, "messages" to 100_000L, "toolResults" to 23_000L, "images" to 0L), autoCompactPct = 60, compactedAt = 0L)
        shot("context-profile") { ContextCard(u, true, {}, 2 * 86_400_000L, Modifier.padding(16.dp)) }
        rule.onNodeWithText("auto-compacts at 60%").assertExists()
    }
}
