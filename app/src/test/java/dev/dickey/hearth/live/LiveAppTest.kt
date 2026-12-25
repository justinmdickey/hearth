package dev.dickey.hearth.live

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.HearthNav
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.inbox.FakeInbox.Companion.approvalRow
import dev.dickey.hearth.inbox.FakeInbox.Companion.chat
import dev.dickey.hearth.inbox.FakeInbox.Companion.row
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.parseObject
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

/** Live cards inside the whole app, over a real socket to the in-process server. Invented data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi", application = Application::class)
class LiveAppTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val fake = FakeInbox()
    private val host = FakePiHost()
    private lateinit var container: AppContainer

    /** The server's layouts by rev; 0 is the standard one. */
    private val docs = java.util.concurrent.ConcurrentHashMap<Long, String>(mapOf(0L to "null"))
    @Volatile private var rev = 0L
    private val asked = CopyOnWriteArrayList<String>()

    private fun json(o: String) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o).build()
    private fun start(live: Boolean) {
        host.rest = { r ->
            val p = r.url.encodedPath
            when {
                r.headers["Upgrade"] != null -> null
                p.contains("/widgets") -> {
                    asked += "${r.method} $p"
                    if (p.endsWith("/look")) json("""{"ok":true,"forMs":120000}""") else if (p.endsWith("/widgets")) json("""{"widgets":${liveFixture["widgets"]}}""") else json("""{"widget":{}}""")
                }
                p.contains("/layout") -> {
                    asked += "${r.method} $p"
                    val was = rev
                    if (p.endsWith("/reset")) rev = 0L else if (p.endsWith("/restore")) rev = parseObject(r.body!!.utf8())!!.long("rev")!!
                    json("""{"layout":${docs[rev]},"rev":$rev,"previous":$was}""")
                }
                p == "/api/server-info" -> json("""{"version":"0.40.0","profiles":{"count":2},"engines":[],"errors":[],"features":{"inbox":1,"layout":2${if (live) ",\"widgets\":1" else ""}}}""")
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
    private fun there(text: String) = rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun home() = rule.onAllNodes(hasTestTag("home")).fetchSemanticsNodes().isNotEmpty()
    private fun set(r: Long, doc: String) { docs[r] = doc; rev = r; host.push(parseObject("""{"v":1,"type":"layout.changed","profile":"personal","rev":$r,"layout":$doc}""")!!) }
    private fun card(value: Int, at: Long) = liveHome("ok").toString().replace("\"value\":41,", "\"value\":$value,").replace("1798052700000", "$at")
    private fun looks() = asked.count { it.endsWith("/look") }

    @Test fun `it says that somebody looks, new values come in place, and the line leads to the list`() {
        docs[4] = card(41, System.currentTimeMillis() - 5 * 60_000); rev = 4; start(live = true)
        until("Home") { home() && there("Updated 5 min ago") }; until("the look") { looks() == 1 }
        container.layout.chose(theme = true, accent = true)
        set(4, card(57, System.currentTimeMillis())); until("the new value") { there("Updated just now") && !there("Updated 5 min ago") }
        assertFalse("no new layout: nothing to undo", there("Undo")); assertEquals(1, looks())
        rule.onNodeWithTag("live-line").performScrollTo().performClick(); until("the sheet") { there(LiveLogic.REFRESH) }
        rule.onNodeWithText(LiveLogic.REFRESH).performClick(); until("the reading") { asked.any { it.endsWith("/wgt_0000000000000001/refresh") } }
        until("the sheet is gone") { !there(LiveLogic.REFRESH) }
        rule.onNodeWithTag("live-line").performClick(); until("the sheet") { there(LiveLogic.TITLE) }
        rule.onNodeWithText(LiveLogic.TITLE).performClick(); until("the page") { there("Project checks") }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; until("Home again") { home() }
    }

    @Test fun `without the feature nothing of it is asked or offered`() {
        docs[4] = card(41, System.currentTimeMillis() - 5 * 60_000); rev = 4; start(live = false)
        until("Home") { home() && there("Updated 5 min ago") }; Thread.sleep(300); rule.waitForIdle()
        assertTrue(asked.none { "/widgets" in it }); assertTrue(rule.onAllNodes(hasTestTag("live-line")).fetchSemanticsNodes().isEmpty())
    }
}
