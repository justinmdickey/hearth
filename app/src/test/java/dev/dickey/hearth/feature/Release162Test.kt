package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.eventually
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.SessionInfo
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 1.6.2: an update never switches conversations; earlier conversations stay reachable. */
class Release162Test {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var settings: SettingsStore

    @Before fun setUp() {
        host.start()
        host.session("other", "Other chat", modified = "2026-12-03T09:00:00.000Z", count = 6)
        settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        host.acceptNext(2)
    }
    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun open() { client.connect(ServerConfig(host.address, host.token)) }

    @Test fun `a saved conversation missing from the list is kept when the server still has it`() = runBlocking {
        settings.setCurrentSession("mine")                      // reaped idle and not in the list the server sent
        open()
        val sessions = SessionsRepository(client, settings, scope)
        eventually(what = "resolved") { sessions.resolve.value == dev.dickey.hearth.data.Resolve.Ready }
        assertEquals("mine", sessions.ensureCurrent())
        assertEquals("mine", settings.currentSession.first())
        assertEquals(0, host.requestsOfType("sessions.create").size)
    }

    @Test fun `only a clear not_found replaces it, and the old one stays in the earlier list`() = runBlocking {
        settings.setCurrentSession("mine"); host.goneSessions.add("mine")
        open()
        val sessions = SessionsRepository(client, settings, scope)
        eventually(what = "replaced") { host.requestsOfType("sessions.create").isNotEmpty() }
        assertTrue("mine" in sessions.archived())
    }

    @Test fun `a server that does not answer keeps the saved conversation`() = runBlocking {
        settings.setCurrentSession("mine")
        host.goneSessions.clear()
        open()
        val sessions = SessionsRepository(client, settings, scope)
        eventually(what = "resolved") { sessions.resolve.value == dev.dickey.hearth.data.Resolve.Ready }
        assertEquals(0, host.requestsOfType("sessions.create").size)
    }

    @Test fun `the probe never detaches the saved conversation, and a prompt is accepted afterwards`() = runBlocking {
        host.strictAttach = true
        host.session("mine", "Mine")
        settings.setCurrentSession("mine")
        open()
        val sessions = SessionsRepository(client, settings, scope)
        eventually(what = "resolved") { sessions.resolve.value == dev.dickey.hearth.data.Resolve.Ready }
        assertEquals(0, host.requestsOfType("sessions.detach").size)
        val c = dev.dickey.hearth.feature.chat.ChatController("mine", client, sessions, dev.dickey.hearth.data.TranscriptCache(tmp.newFolder("tc")), scope)
        c.start(); eventually(what = "attached") { c.state.value.attached }
        assertTrue(c.send("hello")); assertEquals(null, c.state.value.error)
        c.stop()
    }

    @Test fun `if the server says attach first, the app attaches and sends again`() = runBlocking {
        host.strictAttach = true
        host.session("mine", "Mine")
        settings.setCurrentSession("mine")
        open()
        val sessions = SessionsRepository(client, settings, scope)
        val c = dev.dickey.hearth.feature.chat.ChatController("mine", client, sessions, dev.dickey.hearth.data.TranscriptCache(tmp.newFolder("tc2")), scope)
        c.start(); eventually(what = "attached") { c.state.value.attached }
        host.attached.clear()                                    // the connection lost its attachment
        val before = host.requestsOfType("sessions.attach").size
        assertTrue(c.send("again")); assertEquals(null, c.state.value.error)
        assertTrue(host.requestsOfType("sessions.attach").size > before)
        c.stop()
    }

    @Test fun `compact retries after a not-attached error`() = runBlocking {
        host.strictAttach = true
        host.session("mine", "Mine")
        settings.setCurrentSession("mine")
        open()
        val sessions = SessionsRepository(client, settings, scope)
        val c = dev.dickey.hearth.feature.chat.ChatController("mine", client, sessions, dev.dickey.hearth.data.TranscriptCache(tmp.newFolder("tc3")), scope)
        c.start(); eventually(what = "attached") { c.state.value.attached }
        host.attached.clear()                                    // the connection lost its attachment
        val before = host.requestsOfType("sessions.attach").size
        val msg = c.compact()
        assertTrue("compact should not report the attach error, got $msg", msg?.contains("attach", ignoreCase = true) != true)
        assertTrue(host.requestsOfType("sessions.attach").size > before)
        assertTrue(host.requestsOfType("pi.command").any { it.obj("command")?.str("type") == "compact" })
        c.stop()
    }

    /** 1.7.2: the probe attaches the saved conversation and the chat attaches it again on the same connection; a daemon that adds a subscription per attach
     *  then sent every streamed chunk twice, and the reply came out doubled and interleaved. One subscription per connection and session, always. */
    @Test fun `a reply streams once even though the probe and the chat both attached`() = runBlocking {
        host.session("mine", "Mine")
        settings.setCurrentSession("mine")
        open()
        val sessions = SessionsRepository(client, settings, scope)
        eventually(what = "resolved") { sessions.resolve.value == dev.dickey.hearth.data.Resolve.Ready }
        val c = dev.dickey.hearth.feature.chat.ChatController("mine", client, sessions, dev.dickey.hearth.data.TranscriptCache(tmp.newFolder("tc")), scope)
        // At connect the probe, the run watcher and the chat (twice) all attach at once; the daemon opens the session before it subscribes.
        val early = (1..2).map { kotlinx.coroutines.GlobalScope.launch { runCatching { client.request("sessions.attach", "mine") } } }
        c.start(); eventually(what = "attached") { c.state.value.attached }
        early.forEach { it.join() }; delay(200)
        assertEquals(1, host.subscriptions["mine"])
        fun ev(o: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = host.pushEvent("mine", kotlinx.serialization.json.buildJsonObject { put("type", "message_update"); put("assistantMessageEvent", kotlinx.serialization.json.buildJsonObject(o)) })
        ev { put("type", "text_start"); put("contentIndex", 0) }
        listOf("A focus timer ", "built as a fire.").forEach { d -> ev { put("type", "text_delta"); put("contentIndex", 0); put("delta", d) } }
        eventually(what = "text") { (c.state.value.transcript.items.lastOrNull() as? dev.dickey.hearth.feature.chat.AssistantItem)?.text?.length ?: 0 >= 30 }
        delay(300)
        assertEquals("A focus timer built as a fire.", (c.state.value.transcript.items.last() as dev.dickey.hearth.feature.chat.AssistantItem).text)
    }
}
