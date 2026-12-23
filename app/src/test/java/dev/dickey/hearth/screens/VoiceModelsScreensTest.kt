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
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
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
import dev.dickey.hearth.feature.settings.SttModelsActions
import dev.dickey.hearth.feature.settings.SttModelsContent
import dev.dickey.hearth.feature.settings.SttModelsUi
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
    private val many = live + (1..6).map { SttModel("gw:asr-$it", "Example ASR $it", "Example Gateway", false) } + (1..44).map { SttModel("router:v/stt-$it", "Vendor: Speech $it", "Example Router", false) }
    private fun state(models: List<SttModel>, unreachable: List<String> = emptyList()) = SttModelsState("work", SttModelList(models, unreachable))
    private fun scrollTo(text: String) { rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text)) }

    @Test fun `the picker - live first, a tap chooses`() {
        var picked: SttChoice? = null
        show { SttModelsContent(SttModelsUi(state(many), SttChoice.Model("house", "House", "This server"), profile = "Work"), SttModelsActions(onPick = { picked = it })) }
        rule.onNodeWithText("House").assertIsSelected()
        rule.onNodeWithText("House, slower").performClick(); assertEquals(SttChoice.Model("house-slow", "House, slower", "This server"), picked)
        rule.onNodeWithText("Server default").performClick(); assertEquals(SttChoice.Default, picked)
        shoot("stt-models")
    }

    @Test fun `the picker - what is not live is by provider, and is not chosen by a tap`() {
        var picked: SttChoice? = null; var address = false
        show { SttModelsContent(SttModelsUi(state(live + many.drop(2).take(9), listOf("Another Gateway")), SttChoice.Own, ownAddress = true), SttModelsActions(onPick = { picked = it }, onOwn = { address = true })) }
        rule.onNodeWithText("Own address").assertIsSelected()
        scrollTo("Example ASR 1"); rule.onNodeWithText("Example ASR 1").performClick(); assertEquals(null, picked)
        shoot("stt-models-after")
        scrollTo("Can't reach Another Gateway right now."); scrollTo("Change own address")
        rule.onNodeWithText("Change own address").performClick(); assertTrue(address)
        shoot("stt-models-end")
    }

    @Test fun `the picker - live models of more than one provider are under their provider`() {
        show { SttModelsContent(SttModelsUi(state(live + SttModel("gw:live", "Example Live", "Example Gateway", true))), SttModelsActions()) }
        rule.onNodeWithText("This server").assertIsDisplayed(); rule.onNodeWithText("Example Gateway").assertIsDisplayed()
        shoot("stt-models-live-providers")
    }

    @Test fun `the picker - search`() {
        show { SttModelsContent(SttModelsUi(state(many)), SttModelsActions()) }
        rule.onNodeWithContentDescription("Search models").performTextInput("gateway")
        rule.onNodeWithText("Example ASR 1").assertIsDisplayed()
        rule.onNodeWithText("Server default").assertDoesNotExist()
        shoot("stt-models-search")
    }

    @Test fun `the picker - offline shows the choice and why`() {
        var again = false
        show { SttModelsContent(SttModelsUi(SttModelsState("work", problem = "Can't reach the server. Check the connection and try again."), SttChoice.Model("house", "House", "This server")), SttModelsActions(onRetry = { again = true })) }
        rule.onNodeWithText("House").assertIsSelected(); rule.onNodeWithText("Try again").performClick(); assertTrue(again)
        shoot("stt-models-offline")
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
