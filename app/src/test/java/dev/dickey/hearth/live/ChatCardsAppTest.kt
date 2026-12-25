package dev.dickey.hearth.live

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.HearthNav
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.feature.live.ChatCardsLogic
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import dev.dickey.hearth.picks.patient
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

/** Live cards of a chat inside the whole app, over a real socket to the in-process server. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi", application = Application::class)
class ChatCardsAppTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val fake = FakeInbox()
    private val host = FakePiHost()
    private lateinit var container: AppContainer
    private val asked = CopyOnWriteArrayList<String>()
    @Volatile private var asks = false

    private fun json(o: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(o).build()
    /** The fixture's cards, read now. */
    private fun fresh(o: Any?) = o.toString().replace("\"at\":1798226380000", "\"at\":${System.currentTimeMillis()}").replace("\"chatId\":\"42\"", "\"chatId\":\"c1\"")
    private fun event(k: String) = JsonObject(parseObject(fresh(chatCards.obj("events")!!.obj(k)))!! + ("v" to JsonPrimitive(1)))
    private fun entry(id: String, role: String, words: String) = parseObject("""{"type":"message","id":"$id","message":{"role":"$role","timestamp":1798225500000${if (role == "assistant") ",\"stopReason\":\"stop\"" else ""},"content":[{"type":"text","text":${JsonPrimitive(words)}}]}}""")!!

    private fun start(cards: Boolean = true) {
        host.rest = { r ->
            val p = r.url.encodedPath
            when {
                r.headers["Upgrade"] != null -> null
                "/cards" in p || "/widgets" in p || "/layout" in p -> {
                    asked += "${r.method} $p"
                    when {
                        p.endsWith("/look") -> json("""{"ok":true,"forMs":120000}""")
                        p.endsWith("/keep") -> if (asks) json(chatCards["asking"].toString(), 202) else json(chatCards["kept"].toString())
                        p.endsWith("/cards") -> json(fresh(chatCards["cards"]))
                        p.endsWith("/restore") -> json("""{"layout":null,"rev":4,"previous":5}""")
                        "/layout" in p -> json("""{"layout":null,"rev":0,"previous":0}""")
                        else -> json("""{"widgets":[],"widget":{}}""")
                    }
                }
                p == "/api/server-info" -> json("""{"version":"0.44.0","profiles":{"count":2},"engines":[],"errors":[],"features":{"inbox":1,"layout":2,"widgets":1${if (cards) ",\"chatCards\":1" else ""}}}""")
                fake.owns(r) -> fake.handle(r)
                else -> null
            }
        }
        host.start(); host.acceptNext(5)
        host.session("c1", "Disk"); host.session("c2", "Seed order")
        val one = chatCards.obj("answers")!!.str("one")!!
        host.entries["c1"] = arrayListOf(entry("e1", "user", "Show me my disk"), entry("e2", "assistant", one))
        host.entries["c2"] = arrayListOf(entry("e3", "user", "Which seeds?"), entry("e4", "assistant", "Beans first."))
        fake.items["personal"] = listOf(row(chat("c1", "Disk", "personal", "unseen")), row(chat("c2", "Seed order", "personal", "unseen")))
        fake.items["work"] = emptyList()
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)); container.settings.setCurrentSession(null); container.profiles.refresh(); container.reloadProfileScope() }
        container.client.connect(ServerConfig(host.address, host.token))
        rule.setContent { CompositionLocalProvider(LocalTapClock provides patient()) { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { HearthNav(container, mutableStateOf(null)) } } }
        until("the socket") { container.client.isConnected }
    }
    @After fun tearDown() { container.client.disconnect(); container.scope.cancel(); host.stop() }

    private fun until(what: String, cond: () -> Boolean) = rule.waitUntil(what, 30_000) { cond() }
    private fun there(text: String) = rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun open(id: String, words: String) { runBlocking { container.sessions.openChat(id) }; until("$id is open") { container.sessions.current.value == id && there(words) } }
    private fun looks() = asked.count { it == "POST /api/chats/c1/cards/look" || it == "GET /api/chats/c1/cards" }
    private fun menu(item: String) { rule.onNodeWithTag("live-line").performClick(); until("the sheet") { there(item) }; rule.onNodeWithText(item).performClick(); until("the sheet is gone") { !there(LiveLogic.REFRESH) } }

    @Test fun `the answer has the values of now, only while somebody looks, and new ones come in place`() {
        start(); open("c2", "Beans first"); rule.waitForIdle()
        assertTrue("a chat without a live card asks for none", asked.none { "/cards" in it })
        // Opened behind another app nobody looks; in front somebody does.
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        runBlocking { container.sessions.openChat("c1") }; rule.mainClock.advanceTimeBy(200_000); Thread.sleep(300); assertEquals("in the background", 0, looks())
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED); until("the values of now") { there("Updated just now") && !there("As of Dec 25, 2026") }
        assertTrue(looks() in 1..2)
        val gone = JsonObject(event("card").let { e -> e + ("card" to JsonObject(e.obj("card")!! + ("live" to parseObject("""{"id":"$DISK","state":"removed"}""")!!))) })
        host.push(gone); until("the block as it was written") { there("As of Dec 25, 2026") }
        host.push(event("card")); until("and the card again") { there("Updated just now") }
        open("c2", "Beans first"); rule.waitForIdle(); val left = looks()
        rule.mainClock.advanceTimeBy(200_000); Thread.sleep(300); assertEquals("another chat is open", left, looks())
    }

    @Test fun `kept on Home with Undo, and asked for first`() {
        start(); open("c1", "Here is your disk"); until("the card") { there("Updated just now") }
        menu(ChatCardsLogic.KEEP_HOME); until("kept") { there(ChatCardsLogic.KEPT_HOME) && there("Undo") }
        assertTrue("POST /api/chats/c1/cards/$DISK/keep" in asked)
        rule.onNodeWithText("Undo").performClick(); until("taken back") { "POST /api/profiles/personal/layout/restore" in asked }
        until("the words are gone") { !there(ChatCardsLogic.KEPT_HOME) }
        // Nobody asked for this one here.
        host.push(event("not_kept")); Thread.sleep(300); rule.waitForIdle(); assertFalse(there("because it was not approved"))
        // The question comes in sight at the end of the chat: no words over its buttons.
        fun keeps() = asked.count { it.endsWith("/keep") }
        asks = true; menu(ChatCardsLogic.KEEP_HOME); until("it asks") { keeps() == 2 }; Thread.sleep(300); rule.waitForIdle(); assertFalse(there(ChatCardsLogic.ASKING))
        host.push(event("not_kept")); until("it was not allowed") { there("The card was not kept, because it was not approved") }
        menu(ChatCardsLogic.KEEP_HOME); until("it asks") { keeps() == 3 }
        host.push(event("kept")); until("it was allowed") { there(ChatCardsLogic.KEPT_HOME) && there("Undo") }
    }

    @Test fun `an older server is asked for nothing and the block stands as it was written`() {
        start(cards = false); open("c1", "Here is your disk"); until("the block") { there("As of Dec 25, 2026") }
        Thread.sleep(300); rule.waitForIdle()
        assertTrue(asked.none { "/cards" in it }); assertTrue(rule.onAllNodes(hasTestTag("live-line")).fetchSemanticsNodes().isEmpty())
    }
}
