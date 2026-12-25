package dev.dickey.hearth.projects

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
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.FakeProjects
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.LayoutRepository
import dev.dickey.hearth.data.LivesRepository
import dev.dickey.hearth.data.LivesState
import dev.dickey.hearth.data.PagesRepository
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.home.HomeChangedCard
import dev.dickey.hearth.feature.home.HomeSection
import dev.dickey.hearth.feature.home.LayoutChange
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.feature.inbox.TapClock
import dev.dickey.hearth.feature.live.LiveList
import dev.dickey.hearth.feature.live.LiveListActions
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.feature.live.LiveState
import dev.dickey.hearth.feature.projects.ProjectPage
import dev.dickey.hearth.feature.projects.ProjectPageActions
import dev.dickey.hearth.feature.projects.ProjectPageUi
import dev.dickey.hearth.live.liveHome
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate

/** docs/fixtures/project-pages.json: made up, from the contract's cases. The desktop app is tested against the same file. */
internal val pageFixture: JsonObject by lazy { parseObject((File("../docs/fixtures/project-pages.json").takeIf { it.exists() } ?: File("docs/fixtures/project-pages.json")).readText())!! }
internal const val SHED = "prj_7f3a2c"

/** The cards on a project's page: what is read, whose change it is, and the way back. */
class PageCardsTest {
    private val f = pageFixture
    private fun JsonObject.each(k: String) = arr(k)!!.map { it as JsonObject }
    private fun text(e: Any?) = (e as JsonPrimitive).content
    private fun cards(k: String) = LayoutLogic.cards(f.obj(k)!!.obj("page"))

    @Test fun `the cards are the ones of Home, and as many as there are`() {
        assertEquals(f.arr("drawn")!!.map { r -> (r as JsonArray).map(::text) }, cards("page").map { listOf(it.id, it.title, "${it.live != null}") })
        for (n in f.each("none")) assertEquals(emptyList<HomeSection.Card>(), LayoutLogic.cards(n.obj("page")))
        val many = (1..9).joinToString(",") { """{"type":"card","id":"c$it","title":"","ui":{"type":"text","text":"$it"}}""" }
        assertEquals(9, LayoutLogic.cards(parseObject("""{"v":1,"cards":[$many,{"type":"card","id":"c1","ui":{"type":"text","text":"again"}},{"type":"inbox"},7,{"type":"card","id":"x"}]}""")).size)
        assertEquals(0, LayoutLogic.cards(parseObject("""{"v":2,"cards":[$many]}""")).size)
    }

    @Test fun `an archived project's card is at rest and says so, connected or not`() {
        val live = cards("archived").first().live!!; val now = f.long("now")!!
        assertEquals(LiveState.Stale, live.state)
        for (on in listOf(true, false)) LiveLogic.line(live, now, on, rests = true).let { assertEquals(f.str("resting") to false, it.words to it.warns) }
        assertEquals("Switched off", LiveLogic.line(live.copy(state = LiveState.Off), now, true, rests = true).words)
    }

    @Test fun `the list names the project of a card`() {
        val all = LiveLogic.list(f); val now = f.long("now")!!
        assertEquals(f.each("rows").map { listOf(it.str("title"), it.str("about"), it.str("line"), it.bool("rests")) }, all.map { listOf(it.name, it.about, LiveLogic.line(it.live, now, true, it.rests).words, it.rests) })
        assertEquals("a server that archived it meanwhile", "This project is archived", LiveLogic.refused(ProjectsException(f.obj("conflict")!!.str("message")!!, 409, "conflict")))
    }

    @Test fun `the tool's result is a change of that page and never of Home`() {
        assertEquals(LayoutChange("personal", 4, 3, "Disk and checks", SHED), LayoutLogic.change(f.obj("set")))
        assertNull(LayoutLogic.change(f.obj("card_set"))); assertNull("whose page?", LayoutLogic.change(JsonObject(f.obj("set")!! - "projectId")))
    }

    @Test fun `the server says that it has them`() {
        assertTrue(ServerFeatures.of(f.obj("features")).projectCards); assertFalse(ServerFeatures.of(parseObject("""{"layout":2,"widgets":1}""")).projectCards)
    }

    // ---- the calls

    private class Server : ProjectsApi(OkHttpClient(), { null }) {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var now = pageFixture.obj("page")!!
        @Volatile var no: ProjectsException? = null
        @Volatile var hold: CompletableDeferred<Unit>? = null
        private fun call(c: String) { calls += c; no?.let { throw it } }
        override suspend fun page(project: String): JsonObject { call("get $project"); val a = now; hold?.let { hold = null; it.await() }; return a }
        override suspend fun lookAtPage(project: String) = call("look $project")
        override suspend fun look(profile: String) = call("look at Home of $profile")
        override suspend fun restorePage(project: String, rev: Long): JsonObject { call("restore $project $rev"); now = pageFixture.obj("undo")!!; return now }
        override suspend fun restoreLayout(profile: String, rev: Long): JsonObject = throw AssertionError("Home is not touched")
    }
    private val server = Server()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val frames = MutableSharedFlow<Frame>(extraBufferCapacity = 16)
    private val pages = PagesRepository(server, frames, scope)
    @After fun end() = scope.cancel()
    private fun event(change: Map<String, JsonPrimitive> = emptyMap()) = JsonObject(f.obj("event")!! + change).let { runBlocking { frames.emit(Frame("page.changed", null, null, it)) } }
    private fun wait(what: String, cond: () -> Boolean) = runBlocking { eventually(what = what, cond = cond) }

    @Test fun `a page follows its own events, and what nobody opened is not kept`() = runBlocking {
        server.now = f.each("none")[0]; pages.load(SHED); assertEquals(0L, pages.state.value[SHED]!!.rev)
        event(mapOf("projectId" to JsonPrimitive("prj_other"))); event(); wait("the cards") { pages.state.value[SHED]?.cards?.size == 2 }
        assertEquals(setOf(SHED), pages.state.value.keys)
    }

    @Test fun `an answer that was overtaken by an event is asked for again`() = runBlocking {
        server.now = f.each("none")[1]; val gate = CompletableDeferred<Unit>(); server.hold = gate
        val load = async(Dispatchers.Default) { pages.load(SHED) }; wait("the call") { server.calls.size == 1 }
        server.now = f.obj("page")!!; event(); kotlinx.coroutines.delay(100); gate.complete(Unit); load.await()
        assertEquals(2, server.calls.size); assertEquals(4L, pages.state.value[SHED]!!.rev)
    }

    @Test fun `without an answer the page stays, and without the feature it goes`() = runBlocking {
        pages.load(SHED); server.no = ProjectsException("no"); pages.load(SHED); assertEquals(2, pages.state.value[SHED]!!.cards.size)
        server.no = ProjectsException("off", 404, "not_found"); pages.load(SHED); assertTrue(pages.state.value.isEmpty())
    }

    @Test fun `Undo restores the page, and says why it could not`() = runBlocking {
        val change = LayoutLogic.change(f.obj("set"))!!; val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        assertFalse("not known yet", pages.inUse(change)); pages.load(SHED); assertTrue(pages.inUse(change))
        fun back() = runBlocking { pages.back(change, { said += "done" }) { said += it }.join() }
        back(); assertEquals("restore $SHED 3", server.calls.last()); assertEquals(0L, pages.state.value[SHED]!!.rev); assertFalse(pages.inUse(change))
        for (e in listOf(ProjectsException(f.obj("conflict")!!.str("message")!!, 409, "conflict"), ProjectsException("that one is no longer kept", 409, "conflict"), ProjectsException("no"), ProjectsException("?", 500))) { server.no = e; back() }
        assertEquals(listOf("done", "This project is archived", PagesRepository.GONE, LayoutRepository.OFFLINE, LayoutRepository.FAILED), said.toList())
    }

    @Test fun `somebody looks at a page - it is read again only after nobody did`() = runBlocking {
        var time = 5_000L; var again = 0
        val lives = LivesRepository(server, { throw AssertionError("not Home") }, { assertEquals(SHED, it); again++ }) { time }
        assertEquals(60_000L, lives.lookAtPage(SHED)); assertEquals("opening it read it", 0, again)
        time += 20_000; assertEquals(40_000L, lives.lookAtPage(SHED)); time += 40_000; lives.lookAtPage(SHED); assertEquals(0, again)
        time += 130_000; lives.lookAtPage(SHED); assertEquals(1, again)
        assertEquals(List(3) { "look $SHED" }, server.calls.toList())
    }
}

/** The page with its cards, the list and the change card: what a tap does, and pictures. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1100dp-xxhdpi")
class PageCardsScreenTest {
    @get:Rule val rule = createComposeRule()
    private val now = pageFixture.long("now")!!
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var big by mutableStateOf(1f)
    private var up = 10_000L
    private fun show(content: @Composable () -> Unit) = rule.setContent {
        val d = LocalDensity.current
        HearthTheme(theme, AccentChoice.Gold) { CompositionLocalProvider(LocalDensity provides Density(d.density, big), LocalTapClock provides TapClock({ up }, { up })) { Box(Modifier.fillMaxSize().background(Hearth.colors.background)) { content() } } }
    }
    private fun save(name: String) = rule.onRoot().captureRoboImage("../docs/screenshots/project-cards/$name.png", RoborazziOptions())
    private fun shoot(name: String) {
        theme = ThemeChoice.Dark; rule.waitForIdle(); save("$name-dark"); theme = ThemeChoice.Light; rule.waitForIdle(); save("$name-light")
        theme = ThemeChoice.Dark; big = 1.6f; rule.waitForIdle(); save("$name-large"); big = 1f; rule.waitForIdle()
    }
    private fun cards(k: String) = LayoutLogic.cards(pageFixture.obj(k)!!.obj("page"))
    private fun project(archived: Boolean = false) = ProjectParse.project(FakeProjects().project(SHED, "Shed", files = 3, additions = 21, deletions = 4, checks = "passed", checksSummary = "42 tests", chatCount = 2, agentsLines = 12, archived = archived, updatedAt = now, stateSince = now))!!
    private val chats = listOf(ChatSummary("c1", "What the roof needs", lastAt = now - 3_600_000), ChatSummary("c2", "Paint for the door", lastAt = now - 90_000_000))
    private fun ui(cards: List<HomeSection.Card>?, archived: Boolean = false) = ProjectPageUi(project(archived), chats, now = now, today = LocalDate.of(2026, 12, 23), agentsPreview = "# Shed\nWood, paint and a roof.", cards = cards)
    private fun top(text: String) = rule.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y

    @Test fun `the cards stand under New chat and over the chats`() {
        show { ProjectPage(ui(cards("page")), ProjectPageActions(onRefreshCard = {})) }
        val tops = listOf("New chat", "Paint first, then the roof.", "What the roof needs").map(::top); assertEquals(tops.sorted(), tops)
        rule.onNodeWithText("Updated 5 min ago", substring = true).assertExists(); assertEquals(1, rule.onAllNodes(hasTestTag("live-line")).fetchSemanticsNodes().size)
        shoot("page")
    }
    @Test @Config(qualifiers = "w411dp-h1500dp-xxhdpi") fun `with every kind of card, on a larger phone`() {
        show { ProjectPage(ui((LayoutLogic.read(liveHome("ok", "stale", "graph", "off"))!!.sections.filterIsInstance<HomeSection.Card>() + cards("page"))), ProjectPageActions(onRefreshCard = {})) }
        shoot("page-many")
    }

    @Test fun `without the feature the page is as it was, and an empty one says how to ask`() {
        var u by mutableStateOf(ui(null)); show { ProjectPage(u, ProjectPageActions()) }
        rule.onNodeWithText(LayoutLogic.ASK_FOR_CARD).assertDoesNotExist(); rule.onNodeWithText(LayoutLogic.BY_HEARTH).assertDoesNotExist(); val was = top("What the roof needs")
        u = ui(emptyList()); rule.waitForIdle(); rule.onNodeWithText(LayoutLogic.ASK_FOR_CARD).assertExists(); assertTrue(top("What the roof needs") > was)
        shoot("page-empty")
        u = ui(emptyList(), archived = true); rule.waitForIdle(); rule.onNodeWithText(LayoutLogic.ASK_FOR_CARD).assertDoesNotExist()
    }

    @Test fun `the line offers to refresh and the way to the switch, and at rest only the switch`() {
        val got = ArrayList<String>(); var u by mutableStateOf(ui(cards("page")))
        show { ProjectPage(u, ProjectPageActions(onRefreshCard = { got += it }, onLiveCards = { got += "list" })) }
        rule.onNodeWithTag("live-line").assertHeightIsAtLeast(48.dp).performClick(); rule.onNodeWithText(LiveLogic.REFRESH).performClick(); rule.waitForIdle()
        u = ui(cards("archived"), archived = true); rule.waitForIdle(); up += 1000
        rule.onNodeWithText(pageFixture.str("resting")!!, substring = true).assertExists(); shoot("page-archived")
        rule.onNodeWithTag("live-line").performClick(); rule.onNodeWithText(LiveLogic.REFRESH).assertDoesNotExist(); rule.onNodeWithText(LiveLogic.TITLE).performClick()
        assertEquals(listOf("wgt_0000000000000001", "list"), got)
    }

    @Test fun `a tap right after the cards came does not open what moved under it`() {
        val got = ArrayList<String>(); var u by mutableStateOf(ui(null)); show { ProjectPage(u, ProjectPageActions(onOpenChat = { got += it })) }
        rule.onNodeWithText("What the roof needs").performClick(); assertEquals(1, got.size)
        u = ui(cards("page")); rule.waitForIdle(); up += 100; rule.onNodeWithText("What the roof needs").performClick(); assertEquals("too early", 1, got.size)
        up += 400; rule.onNodeWithText("What the roof needs").performClick(); assertEquals(2, got.size)
    }

    @Test fun `the list, and the card in the chat`() {
        val st = LivesState(mapOf("personal" to LiveLogic.list(pageFixture)))
        show { Column { AppHeader(LiveLogic.TITLE, onBack = {}); LiveList(st, "personal", now, true, LiveListActions()) } }
        rule.onNodeWithText("Shed \u00b7 Project checks \u00b7 Every 15 min").assertExists()
        rule.onNodeWithText("Wind").performClick(); rule.onNodeWithText("Delete\u2026").assertExists(); rule.onNodeWithText(LiveLogic.REFRESH).assertDoesNotExist()
        shoot("list")
    }
    @Test @Config(qualifiers = "w360dp-h160dp-xxhdpi") fun `the card in the chat`() {
        show { Box(Modifier.padding(16.dp)) { HomeChangedCard(LayoutLogic.change(pageFixture.obj("set"))!!, {}) } }
        assertEquals(1, rule.onAllNodes(hasText(LayoutLogic.PAGE_CHANGED)).fetchSemanticsNodes().size); shoot("changed")
    }
}
