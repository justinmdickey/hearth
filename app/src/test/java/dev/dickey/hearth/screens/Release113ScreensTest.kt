package dev.dickey.hearth.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.SearchHit
import dev.dickey.hearth.feature.brain.BrainContent
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.settings.SettingsActions
import dev.dickey.hearth.feature.settings.SettingsContent
import dev.dickey.hearth.feature.settings.SettingsUi
import dev.dickey.hearth.feature.settings.NotifyPrefs
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.feature.shell.DrawerActions
import dev.dickey.hearth.feature.shell.DrawerPanel
import dev.dickey.hearth.feature.shell.NewChatEmpty
import dev.dickey.hearth.data.Appearance
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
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
import java.time.LocalDate
import java.time.ZoneId

/** The 1.13 screens, fake data only, light and dark at 360 and 400 dp: docs/screenshots/1.13. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w420dp-h800dp-xxhdpi")
class Release113ScreensTest {
    @get:Rule val rule = createComposeRule()

    private val today = LocalDate.of(2026, 12, 20)
    private fun at(d: LocalDate, h: Int = 10) = d.atTime(h, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val chats = listOf(
        ChatSummary("c0", "Trip to the coast", pinned = true, lastAt = at(today.minusDays(9))),
        ChatSummary("c1", "Dinner plans", lastAt = at(today, 9)),
        ChatSummary("c2", "Quarterly plan", unread = true, lastAt = at(today, 8)),
        ChatSummary("c3", "Morning briefing", kind = ChatKind.Auto, unread = true, lastAt = at(today, 7)),
        ChatSummary("c4", "Compare electricity plans", lastAt = at(today.minusDays(1))),
        ChatSummary("c5", "Fix the garden gate", lastAt = at(today.minusDays(4))),
        ChatSummary("c6", "Taxes 2026", lastAt = at(LocalDate.of(2026, 11, 3))),
        ChatSummary("c7", "Recipe ideas", lastAt = at(LocalDate.of(2025, 3, 3))),
    )

    private fun shot(name: String, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        var w by mutableStateOf(360)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(w.dp, 760.dp).background(Hearth.colors.background).testTag("shot")) { content() } } }
        for (width in listOf(360, 400)) {
            w = width
            for ((t, label) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) {
                theme = t
                rule.waitForIdle(); rule.mainClock.advanceTimeBy(700); rule.waitForIdle()
                rule.onNodeWithTag("shot").captureRoboImage("../docs/screenshots/1.13/$name-$label-$width.png", RoborazziOptions())
            }
        }
    }

    @Test fun drawer() = shot("drawer") { DrawerPanel(chats, "c1", 2, true, DrawerActions(), today = today) }
    @Test fun drawerSearch() = shot("drawer-search") {
        DrawerPanel(chats, "c1", 0, true, DrawerActions(), search = { listOf(SearchHit("c5", "Fix the garden gate", ChatKind.Chat, "…the latch on the gate needs a new spring", 0L, "e4", listOf(18 until 22))) }, today = today, initialQuery = "gate")
    }
    @Test fun drawerOffline() = shot("drawer-offline") { DrawerPanel(chats, "c1", 0, false, DrawerActions(), today = today) }

    private val state = ChatState(attached = true, transcript = Transcript(items = listOf(
        UserItem("u1", "What should we cook this week?"),
        AssistantItem("a1", "Start with a **lentil stew** and a tray bake.\n\n- Monday: stew\n- Tuesday: tray bake"),
        UserItem("u2", "Add a pasta night", failed = true),
    )))
    @Test fun chat() = shot("chat") {
        ChatContent(null, state, 0L, ComposerState(dictationAvailable = true), ChatActions(header = ChatHeaderUi(id = "c1", title = "Dinner plans", unreadElsewhere = true), modelName = "Qwen4"))
    }
    @Test fun chatOffline() = shot("chat-offline") {
        ChatContent("Offline", state, 0L, ComposerState(), ChatActions(header = ChatHeaderUi(id = "c1", title = "Dinner plans")))
    }
    @Test fun newChat() = shot("chat-new") {
        ChatContent(null, ChatState(attached = true), 0L, ComposerState(dictationAvailable = true), ChatActions(
            header = ChatHeaderUi(title = "New chat"),
            empty = { NewChatEmpty(listOf("personal" to "Personal", "work" to "Work", "homelab" to "Homelab"), "personal", {}, listOf("Plan my week", "Summarise a long article", "Help me write an email", "Explain something simply"), {}) }))
    }
    @Test fun brain() = shot("brain") { BrainContent(12, 4, 3, {}, {}) }
    @Test fun settings() = shot("settings") {
        SettingsContent(SettingsUi(ServerConfig("https://hearth.example.com", "t"), true, SttConfig("https://speech.example.com/v1"), TtsConfig("https://speech.example.com/v1"), NotifyPrefs(), Appearance(ThemeChoice.Dark, AccentChoice.Gold), providers = "3 providers"), SettingsActions())
    }
}
