package dev.dickey.hearth.home

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.HearthNav
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.inbox.FakeInbox.Companion.approvalRow
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.picks.patient
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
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

/** A layout of Home inside the whole app, over a real socket to the in-process server. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi", application = Application::class)
class HomeAppTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val fake = FakeInbox()
    private val host = FakePiHost()
    private lateinit var container: AppContainer

    /** The server's layouts by rev; 0 is the standard one. */
    private val docs = java.util.concurrent.ConcurrentHashMap<Long, String>(mapOf(0L to "null"))
    @Volatile private var rev = 0L
    private val asked = CopyOnWriteArrayList<String>()

    private fun json(o: String) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o).build()
    private fun start(feature: Boolean) {
        host.rest = { r ->
            val p = r.url.encodedPath
            when {
                r.headers["Upgrade"] != null -> null
                p.contains("/layout") -> {
                    asked += "${r.method} $p"
                    val was = rev
                    if (p.endsWith("/reset")) rev = 0L else if (p.endsWith("/restore")) rev = parseObject(r.body!!.utf8())!!.long("rev")!!
                    json("""{"layout":${docs[rev]},"rev":$rev,"previous":$was}""")
                }
                p == "/api/server-info" -> json("""{"version":"0.40.0","profiles":{"count":2},"engines":[],"errors":[],"features":{"inbox":1${if (feature) ",\"layout\":2" else ""}}}""")
                fake.owns(r) -> fake.handle(r)
                else -> null
            }
        }
        host.start(); host.acceptNext(5)
        host.session("c2", "Seed order")
        fake.items["personal"] = listOf(approvalRow(chat("c1", "Shed plans", "personal", "needs_you", "approval"), "a1", "rm notes/old.txt"), row(chat("c2", "Seed order", "personal", "unseen")))
        fake.items["work"] = emptyList()
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)); container.settings.setCurrentSession(null); container.profiles.refresh(); container.reloadProfileScope() }
        container.client.connect(ServerConfig(host.address, host.token))
        rule.setContent { androidx.compose.runtime.CompositionLocalProvider(LocalTapClock provides patient()) { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { HearthNav(container, mutableStateOf(null)) } } }
        until("the socket") { container.client.isConnected }
        until("the profile") { container.inbox.state.value.items.size == 2 }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun until(what: String, cond: () -> Boolean) = rule.waitUntil(what, 30_000) { cond() }
    private fun there(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    private fun home() = rule.onAllNodes(hasTestTag("home")).fetchSemanticsNodes().isNotEmpty()
    private fun box() = rule.onNode(hasSetTextAction()).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text
    private fun set(r: Long, doc: String) { docs[r] = doc; rev = r; host.push(parseObject("""{"v":1,"type":"layout.changed","profile":"personal","rev":$r,"layout":$doc}""")!!) }
    private val plan = """{"v":1,"accent":"teal","home":[{"type":"actions","items":[{"label":"Plan my day","prompt":"Plan my day, please"}]},{"type":"inbox","limit":3}]}"""
    private val bare = """{"v":1,"home":[{"type":"card","id":"a","title":"Only this","ui":{"type":"text","text":"Nothing else"}}]}"""

    private fun menu() { rule.onAllNodesWithContentDescription("Menu")[0].performClick(); rule.waitForIdle() }
    /** Settings, the Inbox with its approval, and New chat: whatever Home looks like. */
    private fun allReachable() {
        assertTrue("New chat", rule.onAllNodesWithContentDescription("New chat").fetchSemanticsNodes().isNotEmpty())
        rule.onNode(hasSetTextAction()).assertIsDisplayed()
        menu(); rule.onNodeWithTag("drawer-inbox").assertIsDisplayed()
        rule.onAllNodesWithContentDescription("Settings")[0].assertIsDisplayed()
        rule.onNodeWithTag("drawer-inbox").performClick(); until("the Inbox") { rule.onAllNodes(hasTestTag("inbox")).fetchSemanticsNodes().isNotEmpty() }
        until("the approval") { there("Allow") && there("Deny") }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle()
    }

    @Test fun `on a server without layouts nothing is asked and nothing is new`() {
        start(feature = false)
        docs[7] = plan; set(7, plan); Thread.sleep(300); rule.waitForIdle()
        assertFalse(home()); assertEquals(emptyList<String>(), asked.toList())
        allReachable(); menu(); rule.onAllNodesWithContentDescription("Settings")[0].performClick()
        until("Settings") { there("Theme") }; assertFalse(there(LayoutLogic.RESET))
    }

    @Test fun `a new layout is there at once, and what was typed stays`() {
        start(feature = true); until("the question to the server") { asked.isNotEmpty() }
        assertFalse(home())
        rule.onNode(hasSetTextAction()).performTextInput("Buy milk")
        set(7, plan); until("Home") { home() && there("Plan my day") }
        assertEquals("Buy milk", box())
        rule.onNodeWithText("Plan my day").performClick(); until("the prompt") { box() == "Buy milk\n\nPlan my day, please" }
        assertEquals("nothing is sent by itself", emptyList<String>(), host.ran())
        set(8, bare); until("the next") { there("Only this") }; assertFalse(there("Plan my day")); assertEquals("Buy milk\n\nPlan my day, please", box())
        allReachable()
        // One this app cannot read leaves it as it is.
        set(9, """{"v":9,"home":"?"}"""); until("the line") { there(LayoutLogic.BROKEN_NEW) }; assertTrue(there("Only this")); allReachable()
    }

    @Test fun `the menu is arranged at once, what it hides opens from Settings, and Home stays the standard one`() {
        start(feature = true); until("the question to the server") { asked.isNotEmpty() }
        menu(); rule.onNodeWithText("Files").assertIsDisplayed()
        set(7, """{"v":1,"menu":{"order":["controls"],"hidden":["files","chats"]}}""")
        until("Files is gone") { !there("Files") }; rule.onNodeWithText("Controls").assertIsDisplayed(); rule.onNodeWithText("Brain").assertIsDisplayed()
        rule.onAllNodesWithContentDescription("Settings")[0].performClick(); until("the row") { there(LayoutLogic.HIDDEN) }
        rule.onNodeWithText(LayoutLogic.HIDDEN).performScrollTo().performClick(); until("the page") { there("Files") && there("Chats") }
        rule.onNodeWithText("Chats").performClick(); until("the chats") { !there("Files") && there("Chats") }
        repeat(3) { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }
        until("the chat") { rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }; assertFalse(home())
        allReachable()
    }

    @Test fun `Settings leads back to the standard one, and Undo brings it back`() {
        docs[7] = plan; rev = 7; start(feature = true); until("Home") { home() }
        menu(); rule.onAllNodesWithContentDescription("Settings")[0].performClick(); until("the row") { there(LayoutLogic.RESET) }
        rule.onNodeWithText(LayoutLogic.RESET).performScrollTo().performClick()
        until("the server knows") { rev == 0L }; until("the line") { there(LayoutLogic.WAS_RESET) }
        assertEquals(null, container.layout.state.value.shown)
        rule.onNodeWithText("Undo").performClick(); until("it is back") { rev == 7L && container.layout.state.value.shown != null }
    }

    @Test fun `an open chat stays open, says what changed, and takes it back`() {
        docs[6] = bare; rev = 6; start(feature = true); until("Home") { home() }
        runBlocking { container.sessions.openChat("c2") }
        until("the chat") { host.requestsOfType("sessions.attach").any { it.str("sessionId") == "c2" } && !home() }
        rule.onNode(hasSetTextAction()).performTextInput("half a thou")
        set(7, plan); until("the new one") { container.layout.state.value.rev == 7L }
        host.pushEvent("c2", parseObject("""{"type":"tool_execution_start","toolCallId":"1","toolName":"hearth_layout","args":{}}""")!!)
        host.pushEvent("c2", parseObject("""{"type":"tool_execution_end","toolCallId":"1","toolName":"hearth_layout","isError":false,"result":{"content":[{"type":"text","text":"ok"}],"details":{"kind":"layout","action":"set","profile":"personal","rev":7,"previous":6,"note":"Shortcuts first"}}}""")!!)
        until("the card") { there("Shortcuts first") }
        assertEquals("c2", container.sessions.current.value); assertEquals("half a thou", box()); assertFalse(home())
        rule.onNodeWithText("Undo").performClick(); until("taken back") { rev == 6L && container.layout.state.value.rev == 6L }
        until("Undo is gone from the card") { !rule.onAllNodes(hasTestTag("home-changed")).fetchSemanticsNodes().isEmpty() && !there("Undo") }
        assertEquals("half a thou", box())
    }
}
