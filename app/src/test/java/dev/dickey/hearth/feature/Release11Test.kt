package dev.dickey.hearth.feature

import kotlinx.serialization.json.put
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.brain.BrainTime
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** 1.1: automation target, explicit thinking level, the automation marker on live events. */
class Release11Test {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var settings: SettingsStore
    private val targets = CopyOnWriteArrayList<String>()

    @Before fun setUp() {
        host.start()
        settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        host.acceptNext(2)
        client.connect(ServerConfig(host.address, host.token))
    }

    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    // 1.13: automations post into their own chats; the app no longer points them anywhere, and makes no session on connect.
    @Test fun `connecting sets no target and creates no conversation`() = runBlocking {
        val sessions = SessionsRepository(client, settings, scope) { targets.add(it) }
        eventually(what = "connected") { client.isConnected }
        assertEquals(null, sessions.ensureCurrent())
        assertTrue(targets.isEmpty()); assertEquals(0, host.requestsOfType("sessions.create").size)
    }

    @Test fun `racing calls with nothing open make no conversation`() = runBlocking {
        val sessions = SessionsRepository(client, settings, scope) { targets.add(it) }
        eventually(what = "connected") { client.isConnected }
        val ids = kotlinx.coroutines.coroutineScope { (1..4).map { async(Dispatchers.Default) { sessions.ensureCurrent() } }.map { it.await() } }
        assertEquals(setOf<String?>(null), ids.toSet())
        assertEquals(0, host.requestsOfType("sessions.create").size)
    }

    @Test fun `sessions are created with thinking level high`() = runBlocking {
        val sessions = SessionsRepository(client, settings, scope)
        eventually(what = "connected") { client.isConnected }
        sessions.startNew()
        assertEquals("high", host.requestsOfType("sessions.create").last().str("thinkingLevel"))
        sessions.startNew()
        assertEquals("high", host.requestsOfType("sessions.create").last().str("thinkingLevel"))
    }

    @Test fun `the first prompt sets thinking high before it is sent, once`() = runBlocking {
        host.session("s1", "Chat")
        // 1.15: high is set only on a confirmed Hearth chat; the stats say which model (and so which engine) runs it.
        host.statsExtra = kotlinx.serialization.json.buildJsonObject { put("model", kotlinx.serialization.json.buildJsonObject { put("provider", "llm-collective"); put("modelId", "qwen4-35b-a3b"); put("name", "Qwen4") }) }
        val sessions = SessionsRepository(client, settings, scope)
        val c = ChatController("s1", client, sessions, TranscriptCache(tmp.newFolder("tc")), scope)
        c.start(); eventually { c.state.value.attached }
        assertTrue(c.send("one")); assertTrue(c.send("two"))
        val cmds = host.requestsOfType("pi.command").mapNotNull { it.obj("command") }.filter { it.str("type") != "get_session_stats" }
        assertEquals(listOf("set_thinking_level", "prompt", "prompt"), cmds.map { it.str("type") })
        assertEquals("high", cmds.first().str("level"))
        c.stop()
    }

    @Test fun `a raw automation marker on a live message becomes the label`() {
        val live = parseObject("""{"type":"entry_appended","entry":{"type":"message","id":"e1","message":{"role":"user","timestamp":5,"content":"[[automation:Morning check-in]]\nGood morning, what is on today?"}}}""")!!
        val t = TranscriptReducer.applyEvent(Transcript(), live)
        val u = t.items.single() as UserItem
        assertEquals("Morning check-in", u.automation); assertEquals("Good morning, what is on today?", u.text)
        val end = parseObject("""{"type":"message_end","message":{"role":"user","timestamp":6,"content":[{"type":"text","text":"[[automation:Backup]] Check it"}]}}""")!!
        assertEquals("Backup", (TranscriptReducer.applyEvent(Transcript(), end).items.single() as UserItem).automation)
    }

    @Test fun `history that is already stripped still works and a normal message is untouched`() {
        val t = TranscriptReducer.applyEvent(Transcript(), parseObject("""{"type":"message_end","message":{"role":"user","timestamp":7,"automation":"Morning","content":"Hi"}}""")!!)
        assertEquals("Morning", (t.items.single() as UserItem).automation)
        assertEquals("a [[automation:x]] b", TranscriptReducer.stripMarker("a [[automation:x]] b").first)
        assertNull(TranscriptReducer.stripMarker("plain").second)
    }

    @Test fun `change times read as short phrases`() {
        val now = Instant.parse("2026-12-18T12:00:00Z")
        assertEquals("5 min ago", BrainTime.ago("2026-12-18T11:55:00.000Z", now))
        assertEquals("3 h ago", BrainTime.ago("2026-12-18T09:00:00Z", now))
        assertEquals("2 d ago", BrainTime.ago("2026-12-16T12:00:00Z", now))
        assertEquals("not a time", BrainTime.ago("not a time", now))
    }
}
