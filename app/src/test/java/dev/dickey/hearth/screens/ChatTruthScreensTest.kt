package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.Appearance
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatItem
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.ContextCard
import dev.dickey.hearth.feature.chat.ContextUsage
import dev.dickey.hearth.feature.chat.Row
import dev.dickey.hearth.feature.chat.RunStatus
import dev.dickey.hearth.feature.chat.SavedLine
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.chat.WorkState
import dev.dickey.hearth.feature.chat.WorkingCard
import dev.dickey.hearth.feature.profiles.ProfileItem
import dev.dickey.hearth.feature.profiles.ProfileUi
import dev.dickey.hearth.feature.settings.NotifyPrefs
import dev.dickey.hearth.feature.settings.SettingsActions
import dev.dickey.hearth.feature.settings.SettingsContent
import dev.dickey.hearth.feature.settings.SettingsUi
import dev.dickey.hearth.feature.shell.ChatHeaderUi
import dev.dickey.hearth.model.ServerConfig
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

/** A long chat that does not mislead: the saved-copy line, the Work card's states, the queue, Stopped. Invented data only: docs/screenshots/chat-truth. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class ChatTruthScreensTest {
    @get:Rule val rule = createComposeRule()

    private fun shot(name: String, height: Int = 760, check: () -> Unit = {}, content: @Composable () -> Unit) {
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(390.dp, height.dp).background(Hearth.colors.background).testTag("shot")) { content() } } }
        for ((t, label) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) {
            theme = t
            rule.waitForIdle(); rule.mainClock.advanceTimeBy(700); rule.waitForIdle()
            check()
            rule.onNodeWithTag("shot").captureRoboImage("../docs/screenshots/chat-truth/$name-$label.png", RoborazziOptions())
        }
    }

    private fun tool(n: Int, name: String = "bash", input: String = """{"command":"ls sheds"}""", status: StepStatus = StepStatus.Done) = StepItem("t:$n", StepKind.Tool, name, input = input, status = status, startedAt = 0L, endedAt = if (status == StepStatus.Running) null else n * 4_000L)
    private val personal = ProfileUi(ProfileItem("personal", "Personal", Color(AccentChoice.Gold.value), 3, "home"), emptyList())
    private val header = ChatHeaderUi(id = "c1", title = "Garden shed inventory", profile = personal)
    private val question = UserItem("u:1", "Go through the shed list and tell me what is missing.")
    private val answer = AssistantItem("a:9", "Two things are missing: the **hedge trimmer** and the spare hose reel. Everything else on the list is in the shed.", stop = "stop")

    // ---- 1. the saved copy ----

    private val cutOff = Transcript(items = listOf(question, tool(1), tool(2, "read", """{"path":"shed-list.md"}"""), tool(3, status = StepStatus.Running)))

    @Test fun savedCopyConnecting() = shot("saved-copy-connecting", check = {
        rule.onNodeWithText("Saved copy from 1:51 PM · connecting…").assertExists()
        rule.onNodeWithText("WORK").assertExists()
        rule.onNodeWithText("WORK DONE").assertDoesNotExist()
        rule.onNodeWithText("Ended without a reply").assertDoesNotExist()
    }) {
        ChatContent(null, ChatState(attached = false, transcript = cutOff), 0L, ComposerState(dictationAvailable = true), ChatActions(header = header, modelName = "Opus", saved = SavedLine("Saved copy from 1:51 PM · connecting…")))
    }

    @Test fun savedCopyOffline() {
        var retried = 0
        shot("saved-copy-offline", check = { rule.onNodeWithText("Try again").assertExists() }) {
            ChatContent(null, ChatState(attached = false, transcript = Transcript(items = listOf(question, tool(1), answer))), 0L, ComposerState(), ChatActions(header = header, modelName = "Opus", onReconnect = { retried++ }, saved = SavedLine("Saved copy from 1:51 PM · offline", "Try again")))
        }
        rule.onNodeWithText("Try again").performClick()
        assertEquals(1, retried)
    }

    @Test fun savedCopyGone() = shot("saved-copy-gone", check = { rule.onNodeWithText("Try again").assertDoesNotExist() }) {
        ChatContent(null, ChatState(attached = false, failed = true, errorCode = "not_found", transcript = Transcript(items = listOf(question, tool(1), answer))), 0L, ComposerState(), ChatActions(header = header, saved = SavedLine("Saved copy from Nov 28, 1:51 PM · this chat is no longer on the server")))
    }

    // ---- 2. answers stay out of the card ----

    @Test fun answerBetweenSteps() = shot("answer-between-steps", check = { rule.onNodeWithText("The shed list has 14 things on it", substring = true).assertExists() }) {
        ChatContent(null, ChatState(attached = true, transcript = Transcript(items = listOf(
            question, tool(1),
            AssistantItem("a:2", "The shed list has 14 things on it. Twelve are where they should be: the mower, both rakes, the spade, the fork, the wheelbarrow, the watering cans, the trowels, the loppers, the secateurs, the kneeler, the twine and the seed trays. I could not find two of them, so I am checking the garage list next in case they were moved there over the winter.", stop = "stop"),
            tool(2, "read", """{"path":"garage-list.md"}"""), tool(3),
            answer,
        ))), 0L, ComposerState(dictationAvailable = true), ChatActions(header = header, modelName = "Opus"))
    }

    // ---- 3. the queue ----

    @Test fun queuedOnce() = shot("queued-once", check = {
        rule.onNodeWithText("1 message waiting for the next step").assertExists()
        rule.onNodeWithText("Working · 6 min · Running a command · 1 subagent").assertExists()
    }) {
        val t = Transcript(running = true, items = listOf(question, tool(1), tool(2, status = StepStatus.Running)), queued = listOf("Also check the greenhouse")).withWaiting(1, "Also check the greenhouse", emptyList())
        ChatContent(null, ChatState(attached = true, transcript = t, runSince = 0L, runStatus = RunStatus("bash", subagents = 1)), 372_000L, ComposerState(dictationAvailable = true), ChatActions(header = header, modelName = "Opus"), runElapsedSec = 372)
    }

    // ---- 4. the Work card ----

    @Test fun cardStates() = shot("work-card-states", height = 420, check = {
        rule.onNodeWithText("WORKING").assertExists(); rule.onNodeWithText("WORK").assertExists(); rule.onAllNodesWithText("WORK DONE").assertCountEquals(2)
        rule.onAllNodesWithText("2 steps").assertCountEquals(2)   // live: the thought is not a step, and the timer is above the field
        rule.onNodeWithText("1 step · 4s").assertExists(); rule.onNodeWithText("3 steps · 1 error · 12s").assertExists()
    }) {
        val live = listOf<ChatItem>(StepItem("k:1", StepKind.Thought, "thinking", output = "Start with the list.", status = StepStatus.Done), tool(1), tool(2, status = StepStatus.Running))
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            WorkingCard(Row.Working("working:a", live, state = WorkState.Live), now = 14_000L)
            WorkingCard(Row.Working("working:b", live, state = WorkState.Unknown), now = 14_000L)
            WorkingCard(Row.Working("working:c", listOf(tool(1), tool(2), tool(3, status = StepStatus.Failed)), state = WorkState.Done), now = 14_000L)
            WorkingCard(Row.Working("working:d", listOf(tool(1)), state = WorkState.Done), now = 14_000L)
        }
    }

    @Test fun cardOpened() = shot("work-card-opened", height = 520, check = {
        rule.onNodeWithText("2 earlier steps · details weren't saved").assertExists()
        rule.onNodeWithText("Failed").assertExists()
        rule.onNodeWithText("Used tool").assertDoesNotExist()
    }) {
        val items = listOf<ChatItem>(
            StepItem("t:o1", StepKind.Tool, "tool", output = "ok", status = StepStatus.Done), StepItem("t:o2", StepKind.Tool, "tool", output = "ok", status = StepStatus.Done),
            tool(1, "web_search", """{"query":"hedge trimmer blade size"}""").copy(kind = StepKind.Search),
            AssistantItem("a:n", "The list is in two files. Reading the second one."),
            tool(2, "read", """{"path":"garage-list.md"}"""), tool(3, status = StepStatus.Failed), tool(4),
        )
        Box(Modifier.padding(16.dp)) { WorkingCard(Row.Working("working:o", items, expanded = true, state = WorkState.Done), now = 20_000L) }
    }

    @Test fun cardLong() = shot("work-card-long", height = 760, check = {
        rule.onNodeWithText("Show earlier steps").assertExists(); rule.onNodeWithText("160 more").assertExists()
    }) {
        Box(Modifier.padding(16.dp)) { WorkingCard(Row.Working("working:l", (1..200).map { tool(it) }, expanded = true, state = WorkState.Done), now = 0L) }
    }

    @Test fun stopped() = shot("stopped", check = { rule.onNodeWithText("Stopped").assertExists(); rule.onNodeWithText("WORK").assertExists(); rule.onNodeWithText("Ended without a reply").assertDoesNotExist() }) {
        ChatContent(null, ChatState(attached = true, transcript = Transcript(items = listOf(question, tool(1), tool(2), AssistantItem("a:local:stop:1", "", stop = "aborted")))), 0L, ComposerState(dictationAvailable = true), ChatActions(header = header, modelName = "Opus"))
    }

    @Test fun endedWithoutReply() = shot("ended-without-reply", check = { rule.onNodeWithText("Ended without a reply").assertExists() }) {
        ChatContent(null, ChatState(attached = true, transcript = Transcript(items = listOf(question, tool(1), tool(2)))), 0L, ComposerState(dictationAvailable = true), ChatActions(header = header, modelName = "Opus"))
    }

    // ---- 6. settings and effort ----

    @Test fun settingsProfiles() {
        var opened = 0
        shot("settings-profiles", check = { rule.onNodeWithText("Profiles").assertExists(); rule.onNodeWithText("3 profiles").assertExists() }) {
            SettingsContent(SettingsUi(ServerConfig("https://hearth.example.com", "t"), true, SttConfig("https://speech.example.com/v1"), TtsConfig("https://speech.example.com/v1"), NotifyPrefs(), Appearance(ThemeChoice.Dark, AccentChoice.Gold), providers = "3 providers", profiles = "3 profiles"), SettingsActions(onProfiles = { opened++ }))
        }
        rule.onNodeWithText("Profiles").performClick()
        assertEquals(1, opened)
    }

    @Test fun effortRow() {
        var opened = 0
        shot("context-effort", height = 420, check = { rule.onNodeWithText("Effort").assertExists(); rule.onNodeWithText("High").assertExists() }) {
            ContextCard(ContextUsage(42_000, 200_000, 21.0), true, {}, 0L, Modifier.padding(16.dp), model = "Opus", effort = "High", onEffort = { opened++ })
        }
        rule.onNodeWithText("Effort").performClick()
        assertEquals(1, opened)
    }
}
