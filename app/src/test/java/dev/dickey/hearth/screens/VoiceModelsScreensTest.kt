package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.Appearance
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.SttModelsState
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.chat.DictView
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.projects.MakeProjectActions
import dev.dickey.hearth.feature.projects.MakeProjectContent
import dev.dickey.hearth.feature.projects.MakeProjectUi
import dev.dickey.hearth.feature.projects.ProjectOptionsSheet
import dev.dickey.hearth.feature.projects.ToChatsDialog
import dev.dickey.hearth.feature.settings.NotifyPrefs
import dev.dickey.hearth.feature.settings.SettingsActions
import dev.dickey.hearth.feature.settings.SettingsContent
import dev.dickey.hearth.feature.settings.SettingsUi
import dev.dickey.hearth.feature.settings.EndpointActions
import dev.dickey.hearth.feature.settings.EndpointForm
import dev.dickey.hearth.feature.settings.EndpointUi
import dev.dickey.hearth.feature.settings.SttActions
import dev.dickey.hearth.feature.settings.SttContent
import dev.dickey.hearth.feature.settings.SttUi
import dev.dickey.hearth.voice.FoundModels
import dev.dickey.hearth.model.ProjectDraft
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import dev.dickey.hearth.voice.SttChoice
import dev.dickey.hearth.voice.SttModel
import dev.dickey.hearth.voice.SttModelList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Choosing a speech model, dictation with one, and a project turned back into chats: dark and light, normal and large type. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class VoiceModelsScreensTest {
    @get:Rule val rule = createComposeRule()
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var scale by mutableStateOf(1f)

    private fun show(height: Int = 780, content: @Composable () -> Unit) = rule.setContent {
        CompositionLocalProvider(LocalDensity provides Density(3f, scale)) {
            HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(360.dp, height.dp).background(Hearth.colors.background)) { content() } }
        }
    }
    /** The window on top: a sheet or a dialog when one is open. */
    private fun shoot(name: String) {
        for (s in listOf(1f, 1.6f)) for (t in listOf(ThemeChoice.Dark, ThemeChoice.Light)) {
            scale = s; theme = t; rule.waitForIdle()
            rule.onAllNodes(isRoot()).onLast().captureRoboImage("../docs/screenshots/1.32/$name${if (s > 1f) "-large" else ""}-${if (t == ThemeChoice.Dark) "dark" else "light"}.png", RoborazziOptions())
        }
        scale = 1f; theme = ThemeChoice.Dark; rule.waitForIdle()
    }

    /** A sheet or a dialog takes its type size from the phone, not from the screen under it: set before it opens. */
    private fun shootWindow(name: String, large: Boolean) {
        for (t in listOf(ThemeChoice.Dark, ThemeChoice.Light)) {
            theme = t; rule.waitForIdle()
            rule.onAllNodes(isRoot()).onLast().captureRoboImage("../docs/screenshots/1.32/$name${if (large) "-large" else ""}-${if (t == ThemeChoice.Dark) "dark" else "light"}.png", RoborazziOptions())
        }
        theme = ThemeChoice.Dark; rule.waitForIdle()
    }

    private val live = listOf(SttModel("house", "House", "This server", true), SttModel("house-slow", "House, slower", "This server", true))
    private val gateway = listOf(SttModel("gw:some-asr", "some-asr", "Example Gateway", false, true), SttModel("gw:vendor/some-asr", "some-asr", "Example Gateway", false, true), SttModel("gw:other-asr", "other-asr", "Example Gateway", false, true))
    private val router = (1..40).map { SttModel("router:v/stt-$it", "Vendor: Speech $it", "Example Router", false, true) }
    private val list = SttModelList(live + gateway + router, unknown = (1..3).map { SttModel("gw:model-$it", "model-$it", "Example Gateway", false, true) } + SttModel("box:some", "some", "Example Box", false, true))
    private val some = SttChoice.Model("gw:some-asr", "some-asr", "Example Gateway", false)
    private fun ui(chosen: SttChoice = SttChoice.Default, l: SttModelList? = list, custom: Boolean = false, added: String? = null) =
        SttUi(SttModelsState("work", l), chosen, ownAddress = custom, custom = custom, canAdd = true, profile = "Work", added = added)
    private var picked: SttChoice? = null

    @Test fun `speech page - a service, then only its models`() {
        var u by mutableStateOf(ui())
        show(500) { SttContent(u, SttActions(onPick = { picked = it; u = u.copy(chosen = it) })) }
        shoot("speech-hearth")
        rule.onNodeWithText("Service").performClick()
        for (n in listOf("Example Gateway", "Example Router")) rule.onNodeWithText(n).assertExists()
        rule.onNodeWithText("Custom").assertDoesNotExist(); rule.onNodeWithText("Example Box").assertDoesNotExist()
        shootWindow("speech-services", false)
        rule.onNodeWithText("Example Gateway").performClick(); assertEquals("nothing is chosen before a model is", null, picked)
        rule.onNodeWithText("gw:vendor/some-asr").assertExists(); rule.onNodeWithText("model-1").assertDoesNotExist(); rule.onNodeWithContentDescription("Search models").assertDoesNotExist()
        shootWindow("speech-models", false)
        rule.onNodeWithText("Show all models").performClick(); rule.onNodeWithText("model-1").assertExists()
        rule.onNodeWithText("gw:vendor/some-asr").performClick()
        assertEquals(SttChoice.Model("gw:vendor/some-asr", "some-asr", "Example Gateway", false), picked)
        shoot("speech-provider")
    }

    @Test fun `speech page - a long name takes a second line before it is cut`() {
        val name = "Example Gateway in the garden"
        show(500) { SttContent(ui(SttChoice.Model("gw:a", "a-speech-model-with-a-name", name, false), SttModelList(listOf(SttModel("gw:a", "a-speech-model-with-a-name", name, false, true)))), SttActions()) }
        scale = 1.6f; rule.waitForIdle()
        for (words in listOf(name, "a-speech-model-with-a-name")) {
            val got = ArrayList<androidx.compose.ui.text.TextLayoutResult>()
            rule.onNodeWithText(words, useUnmergedTree = true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!.invoke(got)
            assertEquals(words, 2, got.single().lineCount); assertTrue("$words is cut", !got.single().hasVisualOverflow)
        }
        val title = ArrayList<androidx.compose.ui.text.TextLayoutResult>()
        rule.onNodeWithText("Service", useUnmergedTree = true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!.invoke(title)
        assertEquals("the title is not broken inside its word", 1, title.single().lineCount)
        shoot("speech-long-name")
    }

    @Test fun `speech page - Hearth's own models say Live`() {
        show(500) { SttContent(ui(), SttActions(onPick = { picked = it })) }
        rule.onNodeWithText("Model").performClick(); assertEquals(2, rule.onAllNodes(hasText("Live")).fetchSemanticsNodes().size)
        shootWindow("speech-live", false)
        rule.onNodeWithText("House, slower").performClick(); assertEquals(SttChoice.Model("house-slow", "House, slower", "This server"), picked)
    }

    @Test fun `speech page - the same service again changes nothing`() {
        show(500) { SttContent(ui(SttChoice.Model("house-slow", "House, slower", "This server")), SttActions(onPick = { picked = it })) }
        rule.onNodeWithText("Service").performClick(); rule.onAllNodes(hasText("Hearth")).onLast().performClick(); assertEquals(null, picked)
        rule.onNodeWithText("House, slower").assertIsDisplayed()
    }

    @Test fun `speech page - back from Add provider`() {
        var u by mutableStateOf(ui(added = "Example Gateway")); var add = 0
        show(500) { SttContent(u, SttActions(onPick = { picked = it; u = u.copy(chosen = it) }, onAdd = { add++ }, onAddedSeen = { u = u.copy(added = null) })) }
        rule.onNodeWithText("other-asr").performClick(); assertEquals("gw:other-asr", (picked as SttChoice.Model).id)
        u = u.copy(added = "New"); rule.waitForIdle(); rule.onNodeWithText("New has no speech models.").assertIsDisplayed(); assertEquals("nothing else changed", "gw:other-asr", (picked as SttChoice.Model).id)
        shoot("speech-none")
        rule.onNodeWithText("Add provider").performClick(); assertEquals(1, add)
        u = u.copy(added = "Example Box"); rule.waitForIdle(); rule.onNodeWithText("some").performClick(); assertEquals("box:some", (picked as SttChoice.Model).id)
    }

    @Test fun `speech page - Custom only for those who have it, with its fields on the page`() {
        val found = FoundModels(listOf("whisper-1"), listOf("chat-7b"))
        show { SttContent(ui(SttChoice.Own, custom = true), SttActions(onPick = { picked = it })) { EndpointForm(EndpointUi("https://speech.example.com/v1", keySaved = true, model = "whisper-1", found = found, asked = true, saved = true, ok = true), EndpointActions()) } }
        rule.onNodeWithText("Address").assertIsDisplayed(); rule.onNodeWithText("whisper-1").assertIsDisplayed(); shoot("speech-custom")
        rule.onNodeWithText("Service").performClick(); rule.onNodeWithText("Hearth").performClick(); assertEquals(SttChoice.Default, picked)
    }

    @Test fun `speech page - offline shows the choice and why`() {
        var again = false
        show(500) { SttContent(SttUi(SttModelsState("work", problem = "Can't reach the server. Check the connection and try again."), some, canAdd = true), SttActions(onRetry = { again = true })) }
        rule.onNodeWithText("some-asr").assertIsDisplayed(); rule.onNodeWithText("Try again").performClick(); assertTrue(again)
        shoot("speech-offline")
    }

    @Test fun `text to speech - the same form`() {
        var model: String? = null; var voice: String? = null
        show(600) { EndpointForm(EndpointUi("https://speech.example.com/v1", model = "kokoro", voice = "ann", found = FoundModels(listOf("kokoro", "piper")), voices = listOf("ann", "ben"), asked = true, saved = true, ok = true), EndpointActions(onPickModel = { model = it }, onPickVoice = { voice = it })) }
        shoot("speech-tts")
        rule.onNodeWithText("Voice").performClick(); rule.onNodeWithText("ben").performClick(); assertEquals("ben", voice)
        rule.onNodeWithText("Model").performClick(); rule.onNodeWithText("piper").performClick(); assertEquals("piper", model)
    }

    @Test fun `dictation - a recording that waits`() {
        var again = false; var gone = false
        val box = ComposerState(dictationAvailable = true, recordings = dev.dickey.hearth.voice.WaitingRecordings(1, "Example Gateway isn't answering."))
        show(500) { ChatContent(null, ChatState(attached = true, transcript = Transcript(items = listOf(UserItem("u:1", "Which plan is cheapest?")))), 0L, box, ChatActions(onRetryRecording = { again = true }, onDropRecording = { gone = true })) }
        rule.onNodeWithText("Example Gateway isn't answering. Your recording is kept.").assertIsDisplayed()
        rule.onNodeWithText("Try again").performClick(); shoot("dictation-kept")
        rule.onNodeWithText("Delete…").performClick(); rule.waitForIdle(); assertTrue(again && !gone); rule.onNodeWithText("Delete").performClick(); assertTrue(gone)
    }

    private fun settings(model: String?) = SettingsUi(null, null, SttConfig(), TtsConfig(), NotifyPrefs(), Appearance(), sttModel = model)
    @Test fun `Settings names the model, and an older server's row is as it was`() {
        var ui by mutableStateOf(settings(null))
        show { SettingsContent(ui, SettingsActions()) }
        assertEquals(3, rule.onAllNodes(hasText("Not set")).fetchSemanticsNodes().size)
        ui = settings("House, slower"); rule.waitForIdle()
        rule.onNodeWithText("House, slower").assertExists()
        shoot("settings-stt")
    }

    private fun dictating(d: DictView, composer: ComposerState = ComposerState(dictationAvailable = true, dictating = true, dict = d)): @Composable () -> Unit = {
        ChatContent(null, ChatState(attached = true, transcript = Transcript(items = listOf(UserItem("u:1", "Which plan is cheapest?"), AssistantItem("a:2:0", "Night saver, by about \$165 a year.")))), 0L, composer, ChatActions())
    }
    @Test fun `dictation - connecting`() { show(500, dictating(DictView("", "", "", "", 0.02f, status = "Connecting, keep talking"))); rule.onNodeWithText("Connecting, keep talking").assertIsDisplayed(); shoot("dictation-connecting") }
    @Test fun `dictation - live words`() { show(500, dictating(DictView("", "Remind me to read", "the meter", "", 0.08f))); rule.onNodeWithText("Listening").assertDoesNotExist(); shoot("dictation-live") }
    @Test fun `dictation - words come after you stop`() { show(500, dictating(DictView("Note:", "", "", "", 0.08f, status = "Listening, words come after you stop"))); shoot("dictation-after-stop") }
    @Test fun `dictation - the last words are on their way`() {
        show(500, dictating(DictView("", "Remind me to read", "the meter", "", 0f, status = "Transcribing")))
        rule.onNodeWithText("Transcribing").assertIsDisplayed(); rule.onNodeWithContentDescription("Stop dictation").assertDoesNotExist()
        shoot("dictation-transcribing")
    }
    @Test fun `dictation - dropped, the words are in the box`() {
        show(500, dictating(DictView("", "", "", ""), ComposerState(text = "Remind me to read the meter", dictationAvailable = true, notice = "The connection dropped. What was heard so far is kept.")))
        rule.onNodeWithText("The connection dropped. What was heard so far is kept.").assertIsDisplayed(); shoot("dictation-dropped")
    }

    private val project = ProjectParse.project(FakeProjects().project("p1", "Soda tracker", chatCount = 3))!!
    @Test fun `project options - turn back into chats`() {
        var tapped = false
        show { ProjectOptionsSheet(project, onPage = null, onRename = {}, onArchive = {}, onRestore = {}, onDismiss = {}, onToChats = { tapped = true }) }
        rule.onNodeWithText("Turn back into chats…").performClick(); assertTrue(tapped)
        val word = rule.onNodeWithText("Archive", useUnmergedTree = true).fetchSemanticsNode().size
        assertTrue("Archive is one line, not a column of letters: $word", word.width > word.height)
        shootWindow("project-options", false)
    }
    @Test fun `project options and the question - large type`() {
        RuntimeEnvironment.setFontScale(1.6f)
        var ask by mutableStateOf(false)
        show { if (ask) ToChatsDialog(project, {}, {}) else ProjectOptionsSheet(project, onPage = null, onRename = {}, onArchive = {}, onRestore = {}, onDismiss = {}, onToChats = {}) }
        shootWindow("project-options", true)
        ask = true; rule.waitForIdle()
        shootWindow("to-chats", true)
    }
    @Test fun `project options - an older server does not offer it`() {
        show { ProjectOptionsSheet(project, onPage = null, onRename = {}, onArchive = {}, onRestore = {}, onDismiss = {}) }
        rule.onNodeWithText("Turn back into chats…").assertDoesNotExist()
    }
    @Test fun `turn back into chats - the question`() {
        var yes = false
        show { ToChatsDialog(project, { yes = true }, {}) }
        shootWindow("to-chats", false)
        rule.onNodeWithText("Turn back").performClick(); assertTrue(yes)
    }

    @Test fun `make this a project - the notes about its files`() {
        val d = ProjectDraft("Recipe box", "recipe-box", "Personal / recipe-box", "# Recipe box\n", "model", filesCount = 0, filesComplete = false, filesAgents = "AGENTS.md")
        show { MakeProjectContent(MakeProjectUi(drafting = false, draft = d, name = "Recipe box", agentsMd = d.agentsMd), MakeProjectActions()) }
        rule.onNodeWithText("There may be files Hearth can't see. Those are not brought along.").assertExists()
        rule.onNodeWithText("The AGENTS.md this chat wrote is not brought along. The project has its own.").assertExists()
        shoot("make-project-files")
    }
}
