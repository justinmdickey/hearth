package dev.dickey.hearth.projects

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.HearthNav
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.feature.live.LookWhileSeen
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.picks.patient
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.HearthTheme
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

/** The cards on a project's page inside the whole app, over a real socket to the in-process server. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h1400dp-xxhdpi", application = Application::class)
class PageAppTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val host = FakePiHost()
    private val fake = host.projects.also { it.enabled = true }
    private lateinit var container: AppContainer
    private val asked = CopyOnWriteArrayList<String>()
    @Volatile private var now: JsonObject = pageFixture.obj("page")!!

    private fun json(o: String) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o).build()
    private fun start(cards: Boolean = true, chat: String = "k1") {
        fake.features["layout"] = 2; fake.features["widgets"] = 1; if (cards) fake.features["projectCards"] = 1
        host.rest = { r ->
            val p = r.url.encodedPath
            when {
                r.headers["Upgrade"] != null -> null
                "/page" in p || "/widgets" in p || "/layout" in p -> {
                    asked += "${r.method} ${p.removePrefix("/api/")}"
                    when {
                        p.endsWith("/look") -> json("""{"ok":true,"forMs":120000}""")
                        p.endsWith("/page/restore") -> { now = pageFixture.obj("undo")!!; json(now.toString()) }
                        p.endsWith("/page") -> json(now.toString())
                        p.endsWith("/widgets") -> json("""{"widgets":${pageFixture["widgets"]}}""")
                        "/widgets" in p -> json("""{"widget":{}}""")
                        else -> json("""{"layout":null,"rev":0,"previous":0}""")
                    }
                }
                p == "/api/chats" && r.method == "GET" -> json(buildJsonObject { put("chats", JsonArray(fake.chats)); put("unreadCount", 0) }.toString())
                fake.owns(r) || p.startsWith("/api/brain") || host.library.owns(r) -> null
                else -> MockResponse.Builder().code(404).build()
            }
        }
        host.start(); host.acceptNext(5)
        fake.project(SHED, "Shed", files = 3, chatCount = 1, lastChatId = "c1"); fake.chat("c1", "What the roof needs", project = SHED); host.session("c1", "What the roof needs"); fake.chat("k1", "Dinner ideas"); host.session("k1", "Dinner ideas")
        container = AppContainer(ApplicationProvider.getApplicationContext(), PlainSecretBox())
        runBlocking { container.settings.saveServer(ServerConfig(host.address, host.token)) }
        container.client.connect(ServerConfig(host.address, host.token))
        val end = System.currentTimeMillis() + 30_000
        while (!container.client.isConnected) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for the socket"); Thread.sleep(20) }
        runBlocking { container.profiles.refresh(); container.reloadProfileScope(); container.projects.refresh(); container.chatIndex.refresh(); container.sessions.openChat(chat) }
        rule.setContent { androidx.compose.runtime.CompositionLocalProvider(LocalTapClock provides patient()) { HearthTheme(ThemeChoice.Dark, AccentChoice.Gold) { HearthNav(container, mutableStateOf(null)) } } }
        until("the chat") { container.sessions.current.value == chat }
    }
    @After fun tearDown() { if (::container.isInitialized) { container.client.disconnect(); container.scope.cancel() }; host.stop() }

    private fun until(what: String, cond: () -> Boolean) = rule.waitUntil(what, 30_000) { rule.waitForIdle(); cond() }
    private fun on(m: SemanticsMatcher) = rule.onAllNodes(m).fetchSemanticsNodes().isNotEmpty()
    private fun there(text: String) = on(hasText(text, substring = true))
    private fun tap(text: String) { val m = hasText(text) and hasClickAction(); until("\"$text\"") { on(m) }; rule.onAllNodes(m)[0].performClick(); rule.waitForIdle() }
    private fun open() { rule.onAllNodes(hasContentDescription("Menu", substring = true))[0].performClick(); rule.waitForIdle(); tap("Shed"); until("the page") { on(hasContentDescription("Project options")) } }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }
    private fun looks() = asked.count { it.endsWith("/page/look") }
    private fun reads() = asked.count { it == "GET projects/$SHED/page" }
    private fun event(project: String = SHED, title: String? = null) {
        val e = JsonObject(pageFixture.obj("event")!! + mapOf("v" to JsonPrimitive(1), "type" to JsonPrimitive("page.changed"), "projectId" to JsonPrimitive(project)))
        host.push(if (title == null) e else parseObject(e.toString().replace("Paint first, then the roof.", title))!!)
    }

    @Test fun `the page says that somebody looks, follows its events, reads itself again after a reconnect, and leads to the list`() {
        start(); assertEquals("nothing before it is open", emptyList<String>(), asked.filter { "/page" in it })
        open(); until("the cards") { there("Paint first, then the roof.") && there(LiveLogic.TITLE).not() }; until("the look") { looks() == 1 }
        event("prj_other", "Not this one"); event(title = "Roof first now."); until("the change") { there("Roof first now.") }; assertFalse(there("Not this one"))
        val before = reads(); host.closeAll(); until("it is read again") { container.client.isConnected && reads() > before && there("Paint first, then the roof.") }
        rule.onNodeWithTag("live-line").performScrollTo().performClick(); until("the sheet") { there(LiveLogic.REFRESH) }
        rule.onNodeWithText(LiveLogic.REFRESH).performClick(); until("the reading") { asked.any { it.endsWith("/wgt_0000000000000001/refresh") } }; until("the sheet is gone") { !there(LiveLogic.REFRESH) }
        rule.onNodeWithTag("live-line").performClick(); until("the sheet") { there(LiveLogic.TITLE) }; rule.onNodeWithText(LiveLogic.TITLE).performClick()
        until("the list") { there("Shed \u00b7 Project checks") }; back(); until("the page again") { there("Paint first, then the roof.") }
    }

    @Test fun `archived, the cards come to rest and nobody looks any more`() {
        start(); open(); until("the look") { looks() == 1 }
        now = pageFixture.obj("archived")!!; fake.project(SHED, "Shed", files = 3, chatCount = 1, lastChatId = "c1", archived = true)
        runBlocking { container.projects.refresh(); container.projects.loadArchived() }
        until("at rest") { there("Archived \u00b7 Updated") }; rule.mainClock.advanceTimeBy(130_000); rule.waitForIdle(); assertEquals(1, looks())
        rule.onNodeWithTag("live-line").performScrollTo().performClick(); until("the sheet") { there(LiveLogic.TITLE) }; assertFalse(there(LiveLogic.REFRESH))
    }

    @Test fun `without the feature nothing is asked and nothing is new`() {
        start(cards = false); open(); until("the page") { there("What the roof needs") }; event(); Thread.sleep(300); rule.waitForIdle()
        assertTrue(asked.none { "/page" in it }); assertFalse(there(LayoutLogic.BY_HEARTH)); assertFalse(there(LayoutLogic.ASK_FOR_CARD))
    }

    @Test fun `Undo in the chat brings back the page and never Home`() {
        start(chat = "c1"); val set = pageFixture.obj("set")
        host.pushEvent("c1", parseObject("""{"type":"tool_execution_start","toolCallId":"1","toolName":"hearth_layout","args":{}}""")!!)
        host.pushEvent("c1", parseObject("""{"type":"tool_execution_end","toolCallId":"1","toolName":"hearth_layout","isError":false,"result":{"content":[{"type":"text","text":"ok"}],"details":$set}}""")!!)
        until("the card") { there(LayoutLogic.PAGE_CHANGED) && there("Undo") }
        rule.onNodeWithText("Undo").performClick(); until("the way back") { "POST projects/$SHED/page/restore" in asked && there(LayoutLogic.PAGE_AS_BEFORE) }
        until("Undo is gone") { !there("Undo") }; assertTrue(there(LayoutLogic.PAGE_CHANGED)); assertTrue("Home was touched", asked.none { it.startsWith("POST") && "/layout" in it })
    }

    /** What Home and a project's page both look with: from the background nobody does, and back in front it goes on. */
    @Test fun `nobody looks from the background`() {
        var looks = 0
        rule.setContent { LookWhileSeen("here") { assertEquals("here", it); looks++; 60_000L } }
        rule.waitForIdle(); assertEquals(1, looks); rule.mainClock.advanceTimeBy(61_000); rule.waitForIdle(); assertEquals(2, looks)
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED); rule.mainClock.advanceTimeBy(300_000); rule.waitForIdle(); assertEquals("in the background", 2, looks)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED); rule.mainClock.advanceTimeBy(1_000); rule.waitForIdle(); assertEquals("in front again", 3, looks)
    }
}
