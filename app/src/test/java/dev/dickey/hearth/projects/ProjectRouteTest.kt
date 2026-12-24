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
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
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

/** The project page with the app's own wiring, over the in-process fake server. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1000dp-xxhdpi", application = Application::class)
class ProjectRouteTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val host = FakePiHost()
    private val fake = host.projects.also { it.enabled = true }
    private lateinit var container: AppContainer
    private val opened = ArrayList<String>()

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
        host.start()
        host.acceptNext(3)
        host.session("c1", "One-page layout")
        fake.chats += buildJsonObject { put("id", "c1"); put("title", "One-page layout"); put("profile", "personal"); put("projectId", "p1"); put("updatedAt", 1_798_003_600_000) }
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
        container.client.connect(ServerConfig(host.address, host.token))
        val end = System.currentTimeMillis() + 30_000
        while (!container.client.isConnected) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for the socket"); Thread.sleep(20) }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun open() = rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ProjectRoute(container, "p1", {}, { opened += it }, {}, {}) } }
    private fun until(cond: () -> Boolean) = rule.waitUntil(30_000) { rule.waitForIdle(); cond() }
    private fun onScreen(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    @Test fun `Fix the checks is sent once, however often it is tapped before the chat is there`() {
        fake.project("p1", "Soda tracker", state = "needs_you", files = 5, checks = "failed"); fake.checksOf("p1", status = "failed", summary = "2 of 44 tests failed")
        // The files themselves too: a server that says "nothing changed" here takes the button away as soon as the page has read it.
        fake.changesOf("p1", fake.file("notes.txt", 3, 0), total = 5)
        open()
        // The project's own read, the changes and the checks each move what is below them: the row stands still when all three are in.
        until { onScreen("Fix the checks") && onScreen("WHERE IT LIVES") && !container.projectWork("p1").state.value.loading }; rule.waitForIdle()
        rule.onNodeWithText("Fix the checks").performScrollTo().performClick()
        assertEquals("c1", container.chatAsk.value?.chatId)
        // The chat took it; the page is still sliding away.
        container.chatAsk.value = null
        rule.onNodeWithText("Fix the checks").performClick()
        assertNull(container.chatAsk.value)
        assertEquals(listOf("c1"), opened)
    }

    /** The project page of p1 with one chat in it, its options open. */
    private fun options(state: String = "idle"): () -> Boolean {
        fake.features["projectToChats"] = 1
        fake.project("p1", "Soda tracker", state = state, chatCount = 1)
        runBlocking { container.projects.refresh(); container.chatIndex.refresh() }
        var back = false
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { ProjectRoute(container, "p1", { back = true }, { opened += it }, {}, {}) } }
        until { onScreen("One-page layout") }
        rule.onNodeWithContentDescription("Project options").performClick()
        return { back }
    }
    private fun snacks(): List<String> { val l = java.util.concurrent.CopyOnWriteArrayList<String>(); container.scope.launch(kotlinx.coroutines.Dispatchers.Unconfined) { container.snacks.collect { l += it.text } }; return l }

    @Test fun `turned back into chats - asked first, then the chat is a plain one and the project is gone`() {
        val said = snacks(); val back = options()
        rule.onNodeWithText("Turn back into chats…").performClick()
        rule.onNodeWithText("Its chat moves to Chats with everything in it. The files stay on the server. The project goes to the archive.").assertExists()
        assertEquals("nothing happened yet", 0, fake.requests.count { it.contains("to-chats") })
        rule.onNodeWithText("Turn back").performClick()
        until { back() }
        assertNull(container.chatIndex.chats.value.first { it.id == "c1" }.projectId)
        assertNull(container.projects.state.value.projects.firstOrNull { it.id == "p1" })
        until { said.toList() == listOf("1 chat moved to Chats") }
    }

    @Test fun `turned back into chats - Cancel does nothing`() {
        val back = options()
        rule.onNodeWithText("Turn back into chats…").performClick()
        rule.onNodeWithText("Cancel").performClick(); rule.waitForIdle()
        assertEquals(false, back()); assertEquals(0, fake.requests.count { it.contains("to-chats") })
    }

    @Test fun `turned back into chats - a refusal is the server's sentence and nothing changes`() {
        val said = snacks(); val back = options()
        fake.failNext("POST /api/projects/p1/to-chats", 409, "busy", "A chat in this project is waiting for your answer.")
        rule.onNodeWithText("Turn back into chats…").performClick(); rule.onNodeWithText("Turn back").performClick()
        until { said.toList() == listOf("A chat in this project is waiting for your answer.") }
        assertEquals(false, back()); assertEquals("p1", container.chatIndex.chats.value.first { it.id == "c1" }.projectId)
        assertNotNull(container.projects.state.value.projects.firstOrNull { it.id == "p1" })
    }

    @Test fun `a new chat whose project was just turned into chats is a plain chat in the app`() {
        fake.project("p1", "Soda tracker", chatCount = 1); runBlocking { container.chatIndex.refresh() }
        assertEquals("p1", container.chatIndex.chats.value.first { it.id == "c1" }.projectId)
        container.chatIndex.accept(dev.dickey.hearth.net.ChatParse.chat(fake.chat("c1", "One-page layout", project = null, updatedAt = 1_798_003_700_000))!!)
        assertNull(container.chatIndex.chats.value.first { it.id == "c1" }.projectId)
    }

    @Test fun `opening the page again reads the changes and the checks again`() {
        fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 5, checks = "passed"); fake.checksOf("p1")
        // Known and read before: only opening the page can ask now.
        runBlocking { container.projects.reread("p1"); container.projectWork("p1").load() }
        Thread.sleep(500)
        fun asked(what: String) = fake.requests.count { it.startsWith("GET /api/projects/p1/$what") }
        val changes = asked("changes"); val checks = asked("checks")
        open()
        until { asked("changes") > changes && asked("checks") > checks }
    }

    @Test fun `a failed ship is said in the chat until the project page was opened`() {
        fun ship(status: String, state: String, detail: String?) = fake.project("p1", "Soda tracker", state = state, detail = detail, files = 5, checks = "passed", ship = fake.shipRun("s1", "1.4.0", status, "Build the release" to status))
        ship("failed", "needs_you", "ship_failed")
        val project = runBlocking { container.projects.reread("p1") }!!
        var page by mutableStateOf(false)
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { if (page) ProjectRoute(container, "p1", {}, {}, {}, {}) else ProjectChatLine(container, project) { page = true } } }
        rule.onNodeWithText("Shipping failed").performClick()
        until { onScreen("Ship again") }
        until { container.projectWork("p1").state.value.shipSeen == "s1" }
        page = false
        rule.waitForIdle()
        assertEquals(false, onScreen("Shipping failed"))
    }

    @Test fun `from a chat the project page is two taps away, with changes that are not named in the chat`() {
        fake.project("p1", "Soda tracker", state = "ready_to_ship", files = 5, checks = "passed"); fake.checksOf("p1")
        runBlocking {
            container.profiles.refresh(); container.reloadProfileScope(); container.projects.reread("p1")
            container.sessions.openChat("c1")
        }
        rule.setContent { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { HearthNav(container, mutableStateOf(null)) } }
        until { container.sessions.current.value == "c1" && onScreen("Soda tracker") }
        assertEquals(false, rule.onAllNodes(hasText("5 files changed", substring = true)).fetchSemanticsNodes().isNotEmpty())
        rule.onNode(SemanticsMatcher("the chat's title") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Chat actions" }).performClick()
        until { onScreen("Project page") }
        rule.onNodeWithText("Project page").performClick()
        until { onScreen("5 files changed") }
    }

    @Test fun `the steps of a ship are on the page, and still there after the project changed`() {
        val p = fake.project("p1", "Soda tracker", state = "working", files = 5, ship = fake.shipRun("s1", "1.4.0", "running", "Merge the changed files" to "done", "Build the release" to "running", "Publish it" to "pending"))
        runBlocking { container.projects.refresh() }
        var theme by mutableStateOf(ThemeChoice.Dark)
        rule.setContent { HearthTheme(theme, AccentChoice.Gold) { ProjectRoute(container, "p1", {}, {}, {}, {}) } }
        fun step() = rule.onAllNodes(androidx.compose.ui.test.hasContentDescription("Step 2 of 3: Build the release", substring = true)).fetchSemanticsNodes().isNotEmpty()
        until { step() }
        // What the server pushes when a file changes: the project, with its ship in the short form.
        val change = kotlinx.serialization.json.JsonObject(fake.brief(p) + mapOf("chatCount" to kotlinx.serialization.json.JsonPrimitive(7), "updatedAt" to kotlinx.serialization.json.JsonPrimitive(1_798_003_900_000)))
        container.projects.apply(dev.dickey.hearth.model.ProjectParse.project(change)!!)
        rule.waitForIdle(); assertEquals(7, container.projects.state.value.byId("p1")!!.chatCount)
        assertEquals("the steps are gone", true, step())
        for ((t, n) in listOf(ThemeChoice.Light to "light", ThemeChoice.Dark to "dark")) {
            theme = t; rule.waitForIdle()
            rule.onRoot().captureRoboImage("../docs/screenshots/1.37.3/ship-steps-after-change-$n.png", com.github.takahirom.roborazzi.RoborazziOptions())
        }
    }

    @Test fun `a stop that did not work says so on the page`() {
        fake.project("p1", "Soda tracker", state = "working", files = 5, ship = fake.shipRun("s1", "1.4.0", "running", "Build the release" to "running"))
        fake.failNext("POST /api/projects/p1/ship/stop", 500, "failed", "The server could not stop it.")
        open()
        val stop = "Stop shipping after the current step."
        until { rule.onAllNodes(androidx.compose.ui.test.hasContentDescription(stop)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription(stop).performScrollTo().performClick()
        until { onScreen("The server could not stop it.") }
        rule.onNodeWithContentDescription(stop).assertIsEnabled()
    }
}
