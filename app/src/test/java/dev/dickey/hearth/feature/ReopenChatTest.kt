package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.str
import dev.dickey.hearth.notify.RunWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A chat that somebody still follows is never cut off from the server, whoever lets go of it and in whatever order. Invented data. */
class ReopenChatTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val alerts = Recorder()
    private val visible = MutableStateFlow(true)
    private lateinit var client: PiHostClient
    private lateinit var sessions: SessionsRepository
    private lateinit var cache: TranscriptCache

    @Before fun setUp() {
        host.session("s1", "Shed list"); host.session("s2", "Roof"); host.strictAttach = true; host.storePrompts = true; host.start(); host.acceptNext(2)
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope); cache = TranscriptCache(tmp.newFolder("tc"))
        RunWatcher(null, client, sessions, settings, cache, alerts, visible, scope).start()
        client.connect(ServerConfig(host.address, host.token))
        runBlocking { eventually(what = "connected") { client.isConnected && sessions.info("s1") != null } }
    }
    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun open(id: String) = ChatController(id, client, sessions, cache, scope).also { it.start(); runBlocking { eventually(what = "$id attached") { it.state.value.attached } } }
    private fun detaches(id: String) = host.requestsOfType("sessions.detach").count { it.str("sessionId") == id }
    private fun attaches(id: String) = host.requestsOfType("sessions.attach").count { it.str("sessionId") == id }
    private suspend fun run(id: String) {
        fun status(st: String) = host.push(buildJsonObject { put("v", 1); put("type", "sessions.status"); put("sessionId", id); put("status", st); put("running", st == "streaming") })
        status("streaming"); eventually(what = "running") { sessions.isRunning(id) }; status("idle"); eventually(what = "over") { !sessions.isRunning(id) }
    }
    /** The server still counts this phone in: a message is taken at once, without a second hello. */
    private suspend fun works(c: ChatController, id: String) {
        val before = attaches(id)
        assertTrue(c.send("Buy screws")); eventually(what = "the server's news arrives") { host.ran(id).contains("Buy screws") }
        assertEquals("nobody had to say hello again", before, attaches(id))
    }

    @Test fun `opened again before the old one has ended - the old one does not cut it off`() = runBlocking {
        val old = open("s1"); val new = open("s1")
        old.stop(); delay(300)
        assertEquals(0, detaches("s1")); assertEquals("it is still the one on screen", "s1", sessions.open.value)
        works(new, "s1")
        new.stop(); eventually(what = "let go when the last one ends") { detaches("s1") == 1 }; assertEquals(null, sessions.open.value)
    }

    @Test fun `closed and opened again at once - the goodbye never comes after the hello`() = runBlocking {
        host.attachDelayMs = 20
        var c = open("s1")
        repeat(25) { n ->
            c.stop(); if (n % 3 == 1) delay(1L + n % 5)
            c = open("s1")
            val order = host.received.filter { it.str("sessionId") == "s1" && it.str("type").orEmpty().let { t -> t == "sessions.attach" || t == "sessions.detach" } }.map { it.str("type") }
            assertEquals("round $n", "sessions.attach", order.last())
        }
        delay(200); works(c, "s1"); c.stop()
    }

    @Test fun `a run ends in a chat behind the one on screen - reading its answer does not cut it off`() = runBlocking {
        val behind = open("s1"); val front = open("s2")
        assertEquals("s2", sessions.open.value)
        run("s1"); eventually(what = "its answer was read for the notification") { attaches("s1") >= 2 }; delay(300)
        assertEquals(0, detaches("s1"))
        works(behind, "s1"); behind.stop(); front.stop()
    }

    @Test fun `a chat nobody follows is let go after its answer was read`() = runBlocking {
        val front = open("s2"); run("s1")
        eventually(what = "read and let go") { attaches("s1") == 1 && detaches("s1") == 1 }; front.stop()
    }
}
