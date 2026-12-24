package dev.dickey.hearth.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.SearchHit
import dev.dickey.hearth.feature.brain.AutomationsContent
import dev.dickey.hearth.feature.brain.BrainContent
import dev.dickey.hearth.feature.brain.KnowledgeContent
import dev.dickey.hearth.feature.brain.MemoryContent
import dev.dickey.hearth.feature.brain.SkillsContent
import dev.dickey.hearth.feature.chat.ChatActions
import dev.dickey.hearth.feature.chat.ChatContent
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.ComposerState
import dev.dickey.hearth.feature.projects.AllProjectsPage
import dev.dickey.hearth.feature.projects.ArchivedProjectsPage
import dev.dickey.hearth.feature.projects.ProjectPage
import dev.dickey.hearth.feature.projects.ProjectPageActions
import dev.dickey.hearth.feature.projects.ProjectPageUi
import dev.dickey.hearth.feature.shell.ApprovalsContent
import dev.dickey.hearth.feature.shell.ChatsPage
import dev.dickey.hearth.feature.shell.DrawerActions
import dev.dickey.hearth.feature.shell.DrawerPanel
import dev.dickey.hearth.feature.shell.DrawerProjects
import dev.dickey.hearth.feature.shell.ListNow
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/** Loading, none, and could not load: the chat list, a chat and the projects say which of the three it is. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h700dp-xxhdpi")
class ListStatesTest {
    @get:Rule val rule = createComposeRule()
    private val today = LocalDate.of(2026, 12, 23)
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var now by mutableStateOf(ListNow.Loading)
    private var tries = 0
    private val a = DrawerActions(onRetry = { tries++ })

    private fun show(content: @Composable () -> Unit) = rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(360.dp, 700.dp).background(Hearth.colors.background)) { content() } } }
    private fun onScreen(text: String): Boolean { rule.waitForIdle(); return rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }
    private fun shoot(name: String) {
        for ((t, n) in listOf(ThemeChoice.Light to "light", ThemeChoice.Dark to "dark")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/1.37.2/$name-$n.png", RoborazziOptions()) }
    }
    private fun retry() { val was = tries; rule.onNodeWithText("Try again").performClick(); rule.waitForIdle(); assertEquals(was + 1, tries) }

    @Test fun `which of the three it is`() {
        assertEquals(ListNow.Loading, ListNow.of(false, null, LinkState.Idle)); assertEquals(ListNow.Loading, ListNow.of(false, null, LinkState.Connecting)); assertEquals(ListNow.Loading, ListNow.of(false, null, LinkState.Connected))
        assertEquals(ListNow.Failed, ListNow.of(false, "The server is resting.", LinkState.Connected)); assertEquals(ListNow.Failed, ListNow.of(false, null, LinkState.Reconnecting(1))); assertEquals(ListNow.Failed, ListNow.of(false, null, LinkState.Refused))
        assertEquals("what was loaded stays, whatever happens after", ListNow.Ready, ListNow.of(true, "The server is resting.", LinkState.Reconnecting(3)))
    }

    @Test fun `the menu says no chats and no projects only when it knows`() {
        show { DrawerPanel(emptyList(), null, 0, true, a, today = today, projects = DrawerProjects(emptyList(), note = "Offline. Showing the last saved copy.", listed = now), listed = now) }
        val idea = "A project is a folder of code with its own chats. Add a repo, or start from an idea."
        assertEquals(2, rule.onAllNodes(hasText("Loading")).fetchSemanticsNodes().size)
        assertFalse(onScreen("No chats")); assertFalse(onScreen(idea)); assertFalse("no copy is shown", onScreen("Offline. Showing the last saved copy."))
        now = ListNow.Failed
        assertTrue(onScreen("Couldn\u2019t load the projects")); assertTrue(onScreen("Couldn\u2019t load the chats")); assertFalse(onScreen("No chats")); assertFalse(onScreen(idea)); assertFalse(onScreen("Loading"))
        shoot("menu-not-loaded")
        rule.onAllNodes(hasText("Try again")).let { all -> assertEquals(2, all.fetchSemanticsNodes().size); all[0].performClick(); all[1].performClick() }
        rule.waitForIdle(); assertEquals(2, tries)
        now = ListNow.Ready
        assertTrue(onScreen("No chats")); assertTrue(onScreen(idea)); assertFalse(onScreen("Try again"))
    }

    @Test fun `the page of all chats`() {
        show { ChatsPage(emptyList(), null, a, today = today, listed = now) {} }
        assertFalse(onScreen("No chats"))
        now = ListNow.Failed; assertTrue(onScreen("Couldn\u2019t load the chats")); assertFalse(onScreen("No chats")); shoot("chats-not-loaded"); retry()
        now = ListNow.Ready; assertTrue(onScreen("No chats")); assertFalse(onScreen("Try again"))
    }

    @Test fun `a search that is going on or failed is not one without matches`() {
        var answer = CompletableDeferred<List<SearchHit>?>(); var asked = 0
        show { DrawerPanel(listOf(ChatSummary("c1", "Dinner plans", lastAt = 1L)), null, 0, true, a, search = { asked++; answer.await() }, today = today, initialQuery = "latch") }
        rule.mainClock.advanceTimeBy(400); rule.waitForIdle()
        assertEquals(1, asked); assertTrue(onScreen("Searching")); assertFalse(onScreen("No matches"))
        answer.complete(null); assertTrue(onScreen("Couldn\u2019t search the messages")); assertFalse(onScreen("No matches")); shoot("search-failed")
        answer = CompletableDeferred(); rule.onNodeWithText("Try again").performClick(); rule.waitForIdle(); rule.mainClock.advanceTimeBy(400)
        assertTrue(onScreen("Searching")); assertEquals(2, asked)
        answer.complete(listOf(SearchHit("c5", "Garden gate", ChatKind.Chat, "the latch needs a spring", 0L, "e4", listOf(4 until 9))))
        assertTrue(onScreen("Garden gate") || rule.onAllNodes(hasText("Garden gate", substring = true)).fetchSemanticsNodes().isNotEmpty()); assertFalse(onScreen("Try again")); assertFalse(onScreen("Searching"))
    }

    @Test fun `the page of all projects`() {
        show { AllProjectsPage(emptyList(), 0L, today, {}, {}, {}, {}, {}, listed = now, onRetry = { tries++ }) }
        assertFalse(onScreen("No projects yet"))
        now = ListNow.Failed; assertTrue(onScreen("Couldn\u2019t load the projects")); assertFalse(onScreen("No projects yet")); shoot("projects-not-loaded"); retry()
        now = ListNow.Ready; assertTrue(onScreen("No projects yet"))
    }

    /** Loading says nothing yet, failed has its own line and Try again, and only a list that was read says none. */
    private fun three(none: String, failed: String, picture: String? = null) {
        now = ListNow.Loading; assertFalse(onScreen(none)); assertFalse(onScreen(failed))
        now = ListNow.Failed; assertTrue(onScreen(failed)); assertFalse(onScreen(none)); if (picture != null) shoot(picture); retry()
        now = ListNow.Ready; assertTrue(onScreen(none)); assertFalse(onScreen("Try again"))
    }
    private val again: () -> Unit = { tries++ }

    @Test fun `past approvals`() { show { ApprovalsContent(emptyList(), if (now == ListNow.Ready) emptyList() else null, {}, {}, now, again) }; three("Nothing yet", "Couldn\u2019t load the past approvals", "approvals-not-loaded") }
    @Test fun `past approvals that failed are said under a chat that waits`() {
        now = ListNow.Failed; show { ApprovalsContent(listOf("c1" to "Trip to the lake"), null, {}, {}, now, again) }
        assertTrue(onScreen("Trip to the lake")); assertTrue(onScreen("Couldn\u2019t load the past approvals")); retry()
    }
    @Test fun `memory`() { show { MemoryContent(emptyList(), {}, {}, { _, _ -> }, {}, {}, listed = now, onRetry = again) }; three("Nothing remembered yet", "Couldn\u2019t load the memory", "memory-not-loaded") }
    @Test fun `skills`() { show { SkillsContent(emptyList(), {}, {}, {}, {}, listed = now, onRetry = again) }; three("No skills yet", "Couldn\u2019t load the skills") }
    @Test fun `automations`() { show { AutomationsContent(emptyList(), {}, {}, {}, {}, listed = now, onRetry = again) }; three("No automations yet", "Couldn\u2019t load the automations") }
    @Test fun `knowledge`() { show { KnowledgeContent(emptyList(), {}, {}, {}, {}, listed = now, onRetry = again) }; three("No notes yet", "Couldn\u2019t load the notes") }
    @Test fun `the Brain page writes no number it does not know`() {
        var failed by mutableStateOf(true)
        show { if (failed) BrainContent(null, 4, null, {}, {}, failed = true, onRetry = again) else BrainContent(0, 4, 3, {}, {}) }
        assertFalse(onScreen("0")); assertTrue(onScreen("Couldn\u2019t load the Brain")); shoot("brain-not-loaded"); retry()
        failed = false; assertTrue(onScreen("0")); assertFalse(onScreen("Couldn\u2019t load the Brain"))
    }

    @Test fun `archived projects that could not be loaded can be asked for again`() {
        show { ArchivedProjectsPage(null, "The server is resting.", {}, {}, {}, onRetry = { tries++ }) }
        assertTrue(onScreen("The server is resting.")); retry()
    }

    @Test fun `a project whose chats could not be read does not say it has none`() {
        val p = ProjectParse.project(FakeProjects().project("p1", "Soda tracker"))!!
        var ui by mutableStateOf(ProjectPageUi(p, loading = true, today = today))
        show { ProjectPage(ui, ProjectPageActions(onRetry = { tries++ })) }
        assertFalse(onScreen("No chats yet"))
        ui = ui.copy(loading = false, problem = "The server is resting."); assertFalse(onScreen("No chats yet")); assertTrue(onScreen("Couldn\u2019t load the chats")); retry()
        ui = ui.copy(problem = null); assertTrue(onScreen("No chats yet"))
    }

    @Test fun `an open chat without a message says so, a moment later, and not before it is loaded`() {
        var chat by mutableStateOf(ChatState())
        show { ChatContent(null, chat, 0L, ComposerState(), ChatActions()) }
        rule.mainClock.advanceTimeBy(2_000); assertFalse(onScreen("No messages yet"))
        rule.mainClock.autoAdvance = false
        chat = ChatState(attached = true)
        // In small steps, each with a pause: a line that comes at once has the time to be drawn.
        repeat(6) { rule.mainClock.advanceTimeBy(50); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); rule.waitForIdle() }
        assertEquals("a chat that was just made does not flash it", 0, rule.onAllNodes(hasText("No messages yet")).fetchSemanticsNodes().size)
        rule.mainClock.autoAdvance = true; rule.mainClock.advanceTimeBy(700); assertTrue(onScreen("No messages yet")); shoot("chat-empty")
    }
}
