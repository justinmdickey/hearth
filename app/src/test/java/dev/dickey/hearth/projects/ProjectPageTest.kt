package dev.dickey.hearth.projects

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.HearthNav
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.projects.ProjectChatLine
import dev.dickey.hearth.feature.projects.ProjectRoute
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.InboxMark
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.projects.ProjectPage
import dev.dickey.hearth.feature.projects.ProjectPageActions
import dev.dickey.hearth.feature.projects.ProjectPageUi
import dev.dickey.hearth.feature.projects.ShipOffer
import dev.dickey.hearth.ui.theme.Hearth
import org.junit.Assert.assertTrue

/** A tap on a project opens its page; the page starts with New chat and the chats; Back from a chat leads to the page and from there to where the menu was opened. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi", application = Application::class)
class ProjectPageTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val host = FakePiHost()
    private val fake = host.projects.also { it.enabled = true }
    private lateinit var container: AppContainer

    @Before fun setUp() {
        host.rest = { r ->
            val path = r.url.encodedPath
            when {
                r.headers["Upgrade"] != null -> null
                path == "/api/chats" && r.method == "GET" -> MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(buildJsonObject { put("chats", JsonArray(fake.chats)); put("unreadCount", 0) }.toString()).build()
                fake.owns(r) || path.startsWith("/api/brain") || host.library.owns(r) -> null
                else -> MockResponse.Builder().code(404).build()
            }
        }
        host.start(); host.acceptNext(3)
        fake.project("p1", "Soda tracker", files = 5, chatCount = 2, lastChatId = "c1"); fake.project("p2", "Garden cam", chatCount = 0)
        fake.chat("c1", "One-page layout", project = "p1"); fake.chat("k1", "Dinner ideas"); host.session("c1", "One-page layout"); host.session("k1", "Dinner ideas")
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
        container.client.connect(ServerConfig(host.address, host.token))
        val end = System.currentTimeMillis() + 30_000
        while (!container.client.isConnected) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for the socket"); Thread.sleep(20) }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    /** What the app does after a tap goes on in the main looper, and only idling runs that here: a condition that asks no node would wait for nothing. */
    private fun until(what: String, cond: () -> Boolean) = rule.waitUntil(what, 30_000) { rule.waitForIdle(); cond() }
    private fun onScreen(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().isNotEmpty()
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }
    private val options = androidx.compose.ui.test.hasContentDescription("Project options")
    private fun page() = until("the project's page") { onScreen(options) }
    private fun chat(id: String?) = try { until("the chat $id") { container.sessions.current.value == id && !onScreen(options) } } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
        throw AssertionError("not the chat $id: on screen is ${container.sessions.current.value}, the page ${onScreen(options)}, way back ${container.projectReturn.value}, draft ${container.draftProjectNow()}, texts ${read()}", e)
    }
    private fun menu() { rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Menu", substring = true))[0].performClick(); rule.waitForIdle() }
    private fun tap(text: String) { val m = hasText(text) and hasClickAction(); until("\"$text\"") { onScreen(m) }; rule.onAllNodes(m)[0].performClick(); rule.waitForIdle() }
    private fun app(chat: String?) {
        runBlocking { container.profiles.refresh(); container.reloadProfileScope(); container.projects.refresh(); container.chatIndex.refresh(); if (chat != null) container.sessions.openChat(chat) else container.sessions.blank() }
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { HearthNav(container, mutableStateOf(null)) } }
        until("the start") { container.sessions.current.value == chat }; rule.waitForIdle()
    }

    @Test fun `side menu - the project's page, not its last chat, and Back goes page, then where the menu was opened`() {
        app("k1"); menu(); tap("Soda tracker"); page()
        assertEquals("no chat was opened", "k1", container.sessions.current.value)
        tap("One-page layout"); chat("c1")
        back(); page()
        until("what lay under the page") { container.sessions.current.value == "k1" }
        back(); chat("k1"); assertNull(container.projectReturn.value)
    }

    @Test fun `New chat on the page - Back returns to the page and then to the chat from before`() {
        app("k1"); menu(); tap("Soda tracker"); page(); tap("New chat"); chat(null)
        assertEquals("p1", container.draftProjectNow())
        back(); page(); until("what lay under the page") { container.sessions.current.value == "k1" }
        back(); chat("k1")
    }

    @Test fun `a project without chats opens its page too`() {
        app(null); menu(); tap("Garden cam"); page(); until("no chats") { onScreen(hasText("No chats yet")) }
        back(); chat(null); assertNull("and no project is picked", container.draftProjectNow())
    }

    @Test fun `another chat opened in between ends the way back to the page`() {
        app("k1"); menu(); tap("Soda tracker"); page(); tap("One-page layout"); chat("c1")
        menu(); tap("Dinner ideas"); chat("k1"); assertNull(container.projectReturn.value)
    }

    @Test fun `All projects - Back goes chat, page, All projects, then the chat from before`() {
        (3..7).forEach { fake.project("p$it", "Idea $it", lastWorkedAt = at + it) }
        app("k1"); menu(); tap("All projects · 7"); until("all of them") { onScreen(hasText("Archived")) }
        tap("Soda tracker"); page(); tap("One-page layout"); chat("c1")
        back(); page(); until("what lay under it") { container.sessions.current.value == "k1" }
        back(); until("All projects again") { onScreen(hasText("Archived")) && !onScreen(options) }
        back(); chat("k1")
    }

    // ---- the page

    private val at = 1_798_003_600_000L
    private fun p(state: String = "ready_to_ship", files: Int = 5, ship: kotlinx.serialization.json.JsonObject? = null) = dev.dickey.hearth.model.ProjectParse.project(fake.project("p1", "Soda tracker", state = state, files = files, additions = 212, deletions = 40, checks = if (files > 0) "passed" else "unknown", checksSummary = "42 tests · 2 min".takeIf { files > 0 }, agentsLines = 64, repo = "sam/soda-tracker", ship = ship))!!
    private fun rows(n: Int) = (1..n).map { ChatSummary("c$it", "Chat number $it", lastAt = at - it * 60_000L, projectId = "p1", running = it == 4, inbox = if (it == 6) InboxMark(InboxMark.NEEDS) else null) }
    private var theme by mutableStateOf(ThemeChoice.Dark)
    private var ui by mutableStateOf(ProjectPageUi(null))
    private fun show() = rule.setContent { HearthTheme(theme, AccentChoice.Gold) { Box(Modifier.size(390.dp, 844.dp).background(Hearth.colors.background)) { ProjectPage(ui, ProjectPageActions()) } } }
    private fun state(project: dev.dickey.hearth.model.Project, chats: List<ChatSummary>) = ProjectPageUi(project, chats, agentsPreview = "# Soda tracker\nCounts cans. One page, no build step.", now = at, today = java.time.LocalDate.of(2026, 12, 23),
        offer = dev.dickey.hearth.feature.projects.ChangesLogic.offer(project, null, dev.dickey.hearth.model.ProjectParse.checks(fake.checksOf("p1")), false), fixIn = null)
    /** What TalkBack comes to, in its order. */
    private fun read(): List<String> { val out = ArrayList<String>()
        fun walk(n: androidx.compose.ui.semantics.SemanticsNode) { n.config.getOrNull(SemanticsProperties.Text)?.let { t -> out += t.joinToString(" ") { it.text } }; n.children.forEach(::walk) }
        walk(rule.onRoot().fetchSemanticsNode()); return out }

    @Test fun `the page reads New chat, the chats by need, Changes, AGENTS, where it lives`() {
        ui = state(p(), rows(9)); show()
        val all = read(); fun at(t: String) = all.indexOfFirst { it.contains(t, ignoreCase = true) }.also { assertTrue("$t in $all", it >= 0) }
        val order = listOf("New chat", "Chats", "Chat number 6", "Chat number 4", "Chat number 1", "Chat number 9", "5 files changed", "Read and edit", "Where it lives")
        assertEquals(order, order.sortedBy { at(it) })
        val ys = order.map { t -> rule.onAllNodes(hasText(t, substring = true, ignoreCase = true))[0].getUnclippedBoundsInRoot().top.value }
        assertEquals("on screen as it is read", ys.sorted(), ys)
        assertTrue("nine are not folded", all.none { it.startsWith("All chats") })
    }

    @Test fun `a long list shows eight and the rest on a tap`() {
        ui = state(p(), rows(12)); show()
        assertEquals(8, read().count { it.startsWith("Chat number") }); assertTrue("what needs you is never folded", onScreen(hasText("Needs you", substring = true)))
        rule.onNodeWithText("All chats · 12").performScrollTo().performClick(); rule.waitForIdle()
        assertEquals(12, read().count { it.startsWith("Chat number") }); assertEquals(false, onScreen(hasText("All chats · 12")))
    }

    @Test fun `pictures`() {
        show()
        val run = fake.shipRun("s1", "0.9.0", "running", "Check it" to "done", "Name it" to "running", "Send it" to "pending")
        for ((n, s) in listOf("ready" to state(p(), rows(4)), "shipping" to state(p("working", ship = run), rows(4)), "empty" to state(p("idle", 0), emptyList()), "long" to state(p(), rows(12))))
            for ((t, d) in listOf(ThemeChoice.Dark to "dark", ThemeChoice.Light to "light")) { ui = s; theme = t; rule.waitForIdle(); rule.onRoot().captureRoboImage("../docs/screenshots/1.36.2/page-$n-$d.png", RoborazziOptions()) }
    }
}
