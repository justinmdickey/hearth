package dev.dickey.hearth.screens

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.brain.MemoryContent
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.Composer
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.TookBack
import dev.dickey.hearth.feature.chat.Cleared
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.profiles.ProfileDetailScreen
import dev.dickey.hearth.feature.profiles.ProviderEditScreen
import dev.dickey.hearth.feature.projects.DocEditorPage
import dev.dickey.hearth.feature.projects.DocState
import dev.dickey.hearth.feature.settings.EndpointActions
import dev.dickey.hearth.feature.settings.EndpointForm
import dev.dickey.hearth.feature.settings.EndpointUi
import dev.dickey.hearth.feature.shell.OnSheet
import dev.dickey.hearth.model.Fact
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.ui.components.Ask
import dev.dickey.hearth.ui.components.AskStep
import dev.dickey.hearth.ui.components.Asks
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import dev.dickey.hearth.voice.WaitingRecordings
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import okhttp3.Headers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/** Robolectric never comes to rest with a text field in a dialog on a screen wider than this (robolectric issue 8460). */
private const val NARROW = "w320dp-h800dp-xxhdpi"

/** What cannot be got back is asked for before it goes: one tap removes nothing, Cancel changes nothing, the second tap removes. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi", application = Application::class)
class AskFirstTest {
    @get:Rule val rule = createComposeRule()
    private fun onScreen(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun until(cond: () -> Boolean) = rule.waitUntil(30_000) { rule.waitForIdle(); cond() }
    private fun show(content: @Composable () -> Unit) = rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    private fun tap(text: String) { rule.onNodeWithText(text).performClick(); rule.waitForIdle() }

    /** [open] gets to the button; [first] is what it says; [gone] counts what was removed. */
    private fun asksFirst(ask: Ask, first: String, gone: () -> Int, open: () -> Unit = {}) {
        open(); tap(first)
        until { onScreen(ask.question) }
        assertEquals("one tap removes nothing", 0, gone()); assertTrue(ask.note, onScreen(ask.note)); ask.name?.let { assertTrue(it, onScreen(it)) }
        rule.onNodeWithText("Cancel").assertHeightIsAtLeast(48.dp); tap("Cancel"); until { !onScreen(ask.question) }
        assertEquals("Cancel changes nothing", 0, gone())
        if (!onScreen(first)) open()
        tap(first); until { onScreen(ask.question) }; tap(ask.verb)
        until { gone() == 1 && !onScreen(ask.question) }
    }

    @Test fun `a recording`() {
        var gone = 0
        show { ChatContent(null, ChatState(attached = true, transcript = Transcript()), 0L, ComposerState(dictationAvailable = true, recordings = WaitingRecordings(1, null)), ChatActions(onDropRecording = { gone++ })) }
        asksFirst(Asks.recording(1), "Delete\u2026", { gone })
    }

    @Config(qualifiers = NARROW)
    @Test fun `a memory, and what was typed is still there after Cancel`() {
        var gone = 0; val fact = Fact("1", "Likes the window seat", "preference")
        show { MemoryContent(listOf(fact), {}, {}, { _, _ -> }, { gone++ }, {}) }
        tap(fact.text); rule.onNode(hasSetTextAction()).performTextReplacement("Likes the aisle seat")
        tap("Remove\u2026"); until { onScreen("Remove this memory?") }; tap("Cancel"); until { onScreen("Likes the aisle seat") }
        rule.onNodeWithText("Cancel").performClick(); rule.waitForIdle()
        asksFirst(Asks.memory(fact.text), "Remove\u2026", { gone }) { if (!onScreen("Remove\u2026")) tap(fact.text) }
    }

    @Test fun `a speech address, by the one that is saved`() {
        var gone = 0; var saved by mutableStateOf(true)
        show { Column { EndpointForm(EndpointUi("https://typed.example.com", savedAddress = "https://speech.example.com/v1", savedKey = true, model = "whisper-1", saved = saved), EndpointActions(onRemove = { gone++; saved = false })) } }
        asksFirst(Asks.speech("https://speech.example.com/v1", true), "Remove\u2026", { gone })
        assertFalse(onScreen("Remove\u2026"))
    }

    @Test fun `a text that was set aside`() {
        var gone = 0
        show { DocEditorPage("AGENTS.md", "", DocState(loading = false, text = "Water at eight", kept = "mine"), {}, {}, {}, {}, {}, {}, {}, asideText = { "Water at nine" }, onDeleteAside = { gone++ }) }
        asksFirst(Asks.setAside(), "Delete this copy\u2026", { gone }) { if (!onScreen("Delete this copy\u2026")) tap("See it") }
    }

    private fun json(body: String) = MockResponse(200, Headers.headersOf("Content-Type", "application/json"), body)
    private fun withServer(block: (AppContainer, changes: List<String>) -> Unit) {
        val host = FakePiHost(); val changes = CopyOnWriteArrayList<String>()
        val profile = { dirs: String -> """{"id":"work","name":"Work","icon":"briefcase","template":"work","archived":false,"active":true,"engine":"durable","permissions":{"shell":"workspace"},"knowledgeDirs":[$dirs]}""" }
        val provider = { hint: String -> """{"id":"example","name":"Example Models","configured":true,"enabled":true,"modelCount":2,"status":"ok","keyHint":$hint,"baseUrl":"https://models.example.com/v1","builtin":false}""" }
        host.rest = { r ->
            val p = r.url.encodedPath
            if (r.method != "GET") changes += "${r.method} $p ${r.body?.utf8()}"
            when {
                r.headers["Upgrade"] != null -> null
                p == "/api/profiles" -> json("""{"profiles":[${profile("\"/srv/garden\",\"/srv/recipes\"")}],"active":"work"}""")
                p == "/api/profiles/work" && r.method == "PATCH" -> json("""{"profile":${profile("\"/srv/recipes\"")}}""")
                p == "/api/providers" -> json("""{"providers":[${provider("\"…abcd\"")}]}""")
                p == "/api/providers/example" -> json("""{"provider":${provider("null")}}""")
                else -> MockResponse.Builder().code(404).build()
            }
        }
        host.start(); host.acceptNext(4)
        val container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        try {
            runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)); assertTrue(container.profiles.refresh()); container.profiles.loadProviders() }
            block(container, changes)
        } finally { container.client.disconnect(); container.scope.cancel(); host.stop() }
    }

    @Config(qualifiers = NARROW)
    @Test fun `a folder of a profile`() = withServer { container, changes ->
        show { ProfileDetailScreen(container, "work", {}) }
        until { onScreen("garden") }
        asksFirst(Asks.folder("/srv/garden", "Work"), "Remove\u2026", { changes.size }) { if (!onScreen("Remove\u2026")) { rule.onNodeWithText("garden").performScrollTo().performClick(); rule.waitForIdle() } }
        assertEquals(listOf("""PATCH /api/profiles/work {"knowledgeDirs":["/srv/recipes"]}"""), changes.toList())
        until { !onScreen("garden") }
    }

    @Config(qualifiers = NARROW)
    @Test fun `the key of a provider`() = withServer { container, changes ->
        show { ProviderEditScreen(container, "example") {} }
        until { onScreen("…abcd") }
        asksFirst(Asks.providerKey("Example Models"), "Remove\u2026", { changes.size }) { if (!onScreen("Remove\u2026")) { rule.onNodeWithText("API key").performScrollTo().performClick(); rule.waitForIdle() } }
        assertEquals(listOf("""PUT /api/providers/example {"apiKey":""}"""), changes.toList())
        until { onScreen("Not set") }
    }

    @Test fun `the questions, as they look`() {
        var ask by mutableStateOf(Asks.recording(1)); var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { OnSheet { s -> Box(Modifier.fillMaxWidth().background(s).padding(top = 24.dp)) { AskStep(ask, {}, {}) } } } }
        val all = listOf("recording" to Asks.recording(1), "recordings" to Asks.recording(3), "memory" to Asks.memory("Likes the window seat on trains, and the quiet coach when there is one"), "copy" to Asks.setAside(),
            "key" to Asks.providerKey("Example Models"), "speech" to Asks.speech("https://speech.example.com/v1", true), "folder" to Asks.folder("/srv/garden/plans", "Work"))
        for ((name, a) in all) for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { ask = a; theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/ask-first/$name-$n.png", RoborazziOptions()) }
    }

    @Test fun `Clear turns into Undo, in the same place, until the box changes`() {
        var undone = 0; var cleared = 0; var queued by mutableStateOf(2); var theme by mutableStateOf(ThemeChoice.Dark)
        val back = ComposerState(text = "Water the beds").let { it.copy(tookBack = TookBack.of(ComposerState(), it, Cleared.of(listOf(Cleared("Water the beds"))))) }
        var box by mutableStateOf(ComposerState())
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.fillMaxWidth().background(Hearth.colors.background).padding(8.dp)) { Composer(box, null, offline = false, a = ChatActions(onClearQueue = { cleared++ }, onUndoClear = { undone++ }), queued = queued) } } }
        tap("Clear"); assertEquals(1, cleared); assertFalse(onScreen("Undo"))
        val was = rule.onNodeWithText("Clear").fetchSemanticsNode().boundsInRoot.top
        queued = 0; box = back; rule.waitForIdle()
        assertTrue(onScreen(TookBack.LINE)); assertEquals(was, rule.onNodeWithText("Undo").fetchSemanticsNode().boundsInRoot.top, 0.5f)
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/ask-first/queue-undo-$n.png", RoborazziOptions()) }
        tap("Undo"); assertEquals(1, undone)
        box = back.copy(text = "Water the beds tonight"); rule.waitForIdle(); assertFalse("the box changed: there is nothing to undo any more", onScreen("Undo"))
    }
}
