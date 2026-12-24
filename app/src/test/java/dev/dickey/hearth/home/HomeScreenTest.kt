package dev.dickey.hearth.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.Appearance
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.LayoutState
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.feature.home.HomeActions
import dev.dickey.hearth.feature.home.HomeChangedCard
import dev.dickey.hearth.feature.home.HomeContent
import dev.dickey.hearth.feature.home.HomeTouch
import dev.dickey.hearth.feature.home.HomeUi
import dev.dickey.hearth.feature.home.LayoutChange
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.feature.inbox.InboxLogic
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.feature.inbox.TapClock
import dev.dickey.hearth.feature.settings.NotifyPrefs
import dev.dickey.hearth.feature.settings.SettingsActions
import dev.dickey.hearth.feature.settings.SettingsContent
import dev.dickey.hearth.feature.settings.SettingsUi
import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.inbox.FakeInbox.Companion.approvalRow
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectState
import dev.dickey.hearth.net.InboxParse
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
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
import java.time.ZoneId
import java.time.ZonedDateTime

/** Home as the assistant laid it out: what stands on it, what a tap does, and what a change does to a finger. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi")
class HomeScreenTest {
    @get:Rule val rule = createComposeRule()
    private val zone = ZoneId.of("America/Chicago")
    private val now = ZonedDateTime.of(2027, 1, 5, 14, 5, 0, 0, zone).toInstant().toEpochMilli()
    private fun ago(min: Int) = now - min * 60_000L

    private val actions = """{"type":"actions","items":[{"label":"Plan my day","prompt":"Plan my day from my calendar"},{"label":"Groceries","prompt":"Start a grocery list"},{"label":"What did I miss?","prompt":"What did I miss since yesterday?"}]}"""
    private val water = """{"type":"card","id":"water","title":"Plants","ui":{"type":"stack","children":[{"type":"grid","children":[{"type":"stat","label":"Fern","value":"41","unit":"%"},{"type":"stat","label":"Basil","value":"18","unit":"%","level":"warning"}]},{"type":"text","text":"Water the basil **today**. See https://example.com"}]}}"""
    private val lists = """{"type":"inbox","limit":2},{"type":"projects","limit":1},{"type":"chats","limit":3}"""
    private fun state(rev: Long, vararg home: String, extra: String = "", broken: Boolean = false, blocked: Boolean = false) =
        LayoutState(available = true, profile = "personal", rev = rev, layout = LayoutLogic.read(parseObject("""{"v":1$extra,"home":[${home.joinToString(",")}]}"""))!!, broken = broken, blocked = blocked)

    private val inbox = FakeInbox().also { it.items["personal"] = listOf(
        approvalRow(chat("c1", "Shed plans", "personal", "needs_you", "approval", since = ago(3)), "a1", "rm notes/draft-1.md", summary = "Delete an old draft", created = ago(3)),
        row(chat("c2", "Seed order", "personal", "needs_you", "failed", since = ago(8))), row(chat("c3", "Fence quote", "personal", "unseen", since = ago(95), preview = "Two quotes are in.")),
    ) }.list("personal").let { InboxLogic.rows(InboxParse.list(it, "personal").items, "personal", emptySet(), emptyList(), now, zone) }
    private val projects = listOf(Project("p1", "personal", "Soda tracker", state = ProjectState.Idle, lastWorkedAt = ago(60)), Project("p2", "personal", "Garden", state = ProjectState.Idle, lastWorkedAt = ago(600)))
    private val chats = listOf(ChatSummary("n1", "A bike that fits", lastAt = ago(20), unread = true), ChatSummary("n2", "Bulbs for the north bed and what to plant beside them", lastAt = ago(1500)), ChatSummary("n3", "Paint colors", lastAt = ago(4000), running = true), ChatSummary("n4", "Soup", lastAt = ago(9000)))
    private fun ui(s: LayoutState, chats: List<ChatSummary> = this.chats) = HomeUi(s, inbox, 2, projects, chats, now, LocalDate.of(2027, 1, 5))

    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var big by mutableStateOf(1f)
    private var up = 10_000L
    private fun show(content: @Composable () -> Unit) = rule.setContent {
        val d = LocalDensity.current
        HearthTheme(theme, AccentChoice.Gold) { CompositionLocalProvider(LocalDensity provides Density(d.density, big), LocalTapClock provides TapClock({ up }, { up })) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    }
    private fun shoot(name: String) {
        for ((t, n) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/layout/$name-$n.png", RoborazziOptions()) }
        theme = ThemeChoice.Dark; big = 1.6f; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/layout/$name-large.png", RoborazziOptions()); big = 1f; rule.waitForIdle()
    }
    private fun act(got: MutableList<String>) = HomeActions({ got += "prompt $it" }, { got += "inbox ${it.item.chat.id}" }, { got += "all inbox" }, { got += "project ${it.id}" }, { got += "all projects" }, { got += "chat ${it.id}" }, { got += "reset" })

    @Test fun `every part is there in the layout's order, and a tap opens what it names`() {
        val got = ArrayList<String>()
        show { HomeContent(ui(state(7, actions, water, lists)), act(got)) }
        up += 1000
        for (t in listOf("Plan my day", "Shed plans", "Open Inbox", "Soda tracker", "All projects", "A bike that fits")) rule.onNodeWithText(t).performScrollTo().assertHeightIsAtLeast(0.dp).performClick()
        assertEquals(listOf("prompt Plan my day from my calendar", "inbox c1", "all inbox", "project p1", "all projects", "chat n1"), got)
        val tops = listOf("Plan my day", "Plants", "Shed plans", "Soda tracker", "A bike that fits").map { rule.onNodeWithText(it).fetchSemanticsNode().positionInRoot.y }
        assertEquals(tops.sorted(), tops)
        rule.onNodeWithText("Soup").assertDoesNotExist()   // the limit is 3
    }
    @Test fun `pictures of it`() { show { HomeContent(ui(state(7, actions, water, lists)), HomeActions()) }; shoot("home") }

    @Test fun `an approval on Home only opens, nothing on Home answers it`() {
        show { HomeContent(ui(state(7, lists)), HomeActions()) }
        for (t in listOf("Allow", "Deny", "Always allow")) rule.onNodeWithText(t).assertDoesNotExist()
    }

    @Test fun `a card is marked and nothing in it can be tapped`() {
        val table = """{"type":"card","id":"t","title":"Runs","ui":{"type":"stack","children":[{"type":"table","columns":["Day","Miles"],"rows":[["Mon",3],["Tue",null]]},{"type":"chart","kind":"bar","labels":["Mon","Tue"],"series":[{"name":"Miles","values":[3,5]}]}]}}"""
        show { HomeContent(ui(state(7, water, table)), HomeActions()) }
        rule.onAllNodes(hasText(LayoutLogic.BY_HEARTH)).fetchSemanticsNodes().let { assertEquals(2, it.size) }
        for (id in listOf("water", "t")) assertEquals(id, 0, rule.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag("home-card-$id")), useUnmergedTree = true).fetchSemanticsNodes().size)
        rule.onNodeWithText("Water the basil today. See https://example.com").assertExists()
        rule.onNodeWithText("\u2013").assertExists()   // Tuesday's empty cell
        shoot("home-cards")
    }

    @Test fun `gaps in a chart are gaps, not a crash`() {
        fun chart(id: String, kind: String, vararg series: String) = """{"type":"card","id":"$id","title":"$id","ui":{"type":"chart","kind":"$kind","unit":"mi","labels":["Mon","Tue","Wed"],"series":[${series.joinToString(",") { """{"name":"s$it","values":$it}""" }}]}}"""
        show { HomeContent(ui(state(7, chart("bar", "bar", "[3,null,5]"), chart("grouped", "bar", "[3,null,5]", "[null,null,null]"), chart("line", "line", "[3,null,5]"), chart("empty", "line", "[null,null,null]"))), HomeActions()) }
        rule.onNodeWithText("\u2013").assertExists()
        shoot("home-gaps")
        rule.runOnIdle { }
    }
    @Test fun `bars with nothing in them at all`() {
        show { HomeContent(ui(state(7, """{"type":"card","id":"a","title":"A","ui":{"type":"chart","kind":"bar","labels":["Mon"],"series":[{"name":"x","values":[null]},{"name":"y","values":[null]}]}}""", """{"type":"card","id":"b","title":"B","ui":{"type":"chart","kind":"bar","labels":["Mon"],"series":[{"name":"x","values":[null]}]}}""")), HomeActions()) }
        rule.onRoot().captureRoboImage("../docs/screenshots/layout/home-empty-bars.png", RoborazziOptions())
        rule.onNodeWithText("B").assertExists()
    }

    @Test fun `a layout that could not be shown says so, with the way back beside it`() {
        var s by mutableStateOf(state(8, """{"type":"chats","limit":1}""", broken = true)); val got = ArrayList<String>()
        show { HomeContent(ui(s), act(got)) }
        rule.onNodeWithText(LayoutLogic.BROKEN_NEW).assertIsDisplayed(); rule.onNodeWithText("A bike that fits").assertIsDisplayed()
        s = state(8, """{"type":"chats","limit":1}""", blocked = true); rule.waitForIdle(); up += 1000
        rule.onNodeWithText(LayoutLogic.BROKEN).assertIsDisplayed(); rule.onNodeWithText("A bike that fits").assertDoesNotExist()
        rule.onNodeWithText("Reset").performClick(); assertEquals(listOf("reset"), got)
        shoot("home-broken")
    }

    // ---- under a finger

    @Test fun `nothing moves while a finger is on Home, and the tap opens what it went down on`() {
        var u by mutableStateOf(ui(state(7, """{"type":"chats","limit":3}"""))); val got = ArrayList<String>()
        show { HomeContent(u, act(got)) }
        up += 1000
        val before = rule.onNodeWithText("A bike that fits").fetchSemanticsNode().positionInRoot
        rule.onNodeWithText("A bike that fits").performTouchInput { down(center) }
        u = ui(state(8, actions, lists), listOf(ChatSummary("n9", "Just now", lastAt = now)) + chats); rule.waitForIdle()
        assertEquals(before, rule.onNodeWithText("A bike that fits").fetchSemanticsNode().positionInRoot); rule.onNodeWithText("Just now").assertDoesNotExist()
        rule.onNodeWithText("A bike that fits").performTouchInput { up() }; rule.waitForIdle()
        assertEquals(listOf("chat n1"), got)
        rule.onNodeWithText("Just now").assertExists(); rule.onNodeWithText("Plan my day").assertExists()
    }

    @Test fun `a tap right after a change does nothing, a moment later it does`() {
        var u by mutableStateOf(ui(state(7, """{"type":"chats","limit":3}"""))); val got = ArrayList<String>()
        show { HomeContent(u, act(got)) }
        up += 1000
        u = ui(state(8, actions, """{"type":"chats","limit":3}""")); rule.waitForIdle(); up += 100
        rule.onNodeWithText("Plan my day").performClick(); rule.onNodeWithText("A bike that fits").performClick(); assertEquals(emptyList<String>(), got)
        up += 400; rule.onNodeWithText("A bike that fits").performClick(); assertEquals(listOf("chat n1"), got)
        // The clock of the rows goes on: that moves nothing.
        u = u.copy(now = now + 60_000); rule.waitForIdle(); rule.onNodeWithText("A bike that fits").performClick(); assertEquals(2, got.size)
    }

    @Test fun `another profile's Home never waits for a finger`() {
        val t = HomeTouch(); val a = ui(state(7, actions)); t.hold(a); t.press(5000)
        val same = ui(state(8, lists)); val other = same.copy(state = same.state.copy(profile = "work"))
        assertTrue(t.hold(same) === a); assertTrue(t.hold(other) === other)
        t.lift(); assertTrue(t.hold(same) === same)
    }

    @Test fun `each layout is written down before it is drawn and taken away after`() {
        var u by mutableStateOf(ui(state(7, actions))); val log = ArrayList<String>()
        show { HomeContent(u, HomeActions(onDrawing = { log += "drawing ${it.rev}" }, onDrawn = { log += "drawn ${it.rev}" })) }
        rule.waitForIdle(); assertEquals("drawing 7", log.first()); assertTrue("drawn 7" in log); log.clear()
        u = ui(state(8, lists)); rule.waitForIdle()
        assertTrue(log.toString(), log.indexOf("drawing 8") in 0 until log.lastIndexOf("drawn 8"))
    }

    // ---- in the chat and in Settings

    @Test fun `the card in the chat offers Undo only while its layout is in use`() {
        var undo by mutableStateOf(true); var undone = 0
        show { Column(Modifier.padding(16.dp)) { HomeChangedCard(LayoutChange("personal", 7, 6, "Shortcuts first, then the Inbox"), if (undo) ({ undone++ }) else null) } }
        rule.onNodeWithText("Undo").assertHeightIsAtLeast(48.dp).performClick(); assertEquals(1, undone)
        shoot("home-changed")
        undo = false; rule.waitForIdle(); rule.onNodeWithText("Undo").assertDoesNotExist(); rule.onNodeWithText(LayoutLogic.CHANGED).assertIsDisplayed()
    }

    private fun settings(custom: Boolean?) = SettingsUi(null, null, SttConfig(), TtsConfig(), NotifyPrefs(), Appearance(), customHome = custom)
    @Test fun `the way back is in Settings, grey when there is nothing to go back from, absent without the feature`() {
        var ui by mutableStateOf(settings(true)); var resets = 0
        show { SettingsContent(ui, SettingsActions(onStandardHome = { resets++ })) }
        rule.onNodeWithText(LayoutLogic.HIDDEN).assertDoesNotExist()
        ui = ui.copy(hiddenInMenu = "Files, Brain"); rule.waitForIdle()
        rule.onNodeWithText(LayoutLogic.RESET).performScrollTo(); shoot("settings"); rule.onNodeWithText("Files, Brain").assertExists()
        rule.onNodeWithText(LayoutLogic.RESET).performScrollTo().assertIsEnabled().performClick(); assertEquals(1, resets)
        ui = settings(false); rule.waitForIdle(); rule.onNodeWithText(LayoutLogic.RESET).assertIsNotEnabled()
        ui = settings(null); rule.waitForIdle(); rule.onNodeWithText(LayoutLogic.RESET).assertDoesNotExist()
        assertFalse(rule.onAllNodes(SemanticsMatcher("click") { it.config.getOrNull(SemanticsActions.OnClick) != null }).fetchSemanticsNodes().isEmpty())
    }
}
