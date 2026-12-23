package dev.dickey.hearth.feature

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Reconnect and catch-up must not lose, reorder or double anything. Against the in-process fake server; invented data. */
class ReconnectTruthTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var sessions: SessionsRepository
    private lateinit var cache: TranscriptCache

    @Before fun setUp() {
        host.start()
        host.session("s1", "Shed list")
        host.entries["s1"] = host.fixture("entries-search.json").toMutableList()
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope)
        cache = TranscriptCache(tmp.newFolder("tc"))
        host.acceptNext(4)
    }

    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }

    private fun connect() = client.connect(ServerConfig(host.address, host.token))
    private fun controller() = ChatController("s1", client, sessions, cache, scope)
    private fun ev(json: String): JsonObject = parseObject(json)!!
    private fun userEntry(id: String, ts: Long, text: String) = ev("""{"type":"message","id":"$id","message":{"role":"user","timestamp":$ts,"content":[{"type":"text","text":"$text"}]}}""")
    private fun prompts(text: String) = host.requestsOfType("pi.command").count { it.obj("command")?.str("type") == "prompt" && it.obj("command")?.str("message") == text }

    @Test fun `sending the same text again after no answer does not send it twice when the server has the first`() = runBlocking {
        connect()
        val c = controller(); c.sendTimeoutMs = 300; c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.silentPrompts = true
        assertFalse("no answer in time", c.send("feed the cat"))
        // The server took it after all, and says so only when asked (no live event reached this phone).
        host.entries["s1"]!!.add(userEntry("e9", 1764579950000, "feed the cat"))
        host.silentPrompts = false
        assertTrue("the second tap counts as sent", c.send("feed the cat"))
        assertEquals("one prompt went out, not two", 1, prompts("feed the cat"))
        assertEquals("and it shows once", 1, c.state.value.transcript.items.count { it is UserItem && it.text == "feed the cat" })
        c.stop()
    }

    @Test fun `sending again after no answer does send when the server never got the first`() = runBlocking {
        connect()
        val c = controller(); c.sendTimeoutMs = 300; c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.silentPrompts = true
        assertFalse(c.send("water the ferns"))
        host.silentPrompts = false
        assertTrue(c.send("water the ferns"))
        assertEquals("the retry really goes out", 2, prompts("water the ferns"))
        c.stop()
    }

    @Test fun `a message found while catching up after a reconnect is reported as sent`() = runBlocking {
        connect()
        val c = controller(); c.sendTimeoutMs = 300; c.start()
        eventually(what = "attached") { c.state.value.attached }
        host.silentPrompts = true
        val late = async { withTimeout(30_000) { c.lateSent.first() } }
        delay(50)
        assertFalse(c.send("lock the shed"))
        host.entries["s1"]!!.add(userEntry("e9", 1764579950000, "lock the shed"))
        host.closeAll()
        assertEquals("the composer can let go of its copy", "lock the shed", late.await())
        eventually(what = "shown once") { c.state.value.attached && c.state.value.transcript.items.count { it is UserItem && it.text == "lock the shed" } == 1 }
        c.stop()
    }

    @Test fun `what the server sends right after its attach answer is applied after it, complete and in order`() = runBlocking {
        // A long chat makes the answer slow to apply; the live text follows it on the wire at once.
        val many = (1..1500).map { userEntry("m$it", 1764579000000 + it, "note $it") }
        host.entries["s1"] = many.toMutableList()
        host.attachStatus = "streaming"
        val words = (1..300).map { "w$it " }
        host.afterAttach = { sid ->
            host.afterAttach = null
            host.pushEvent(sid, ev("""{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
            host.pushEvent(sid, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_start","contentIndex":0}}"""))
            words.forEach { w -> host.pushEvent(sid, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"$w"}}""")) }
            host.pushEvent(sid, ev("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":"END"}}"""))
        }
        connect()
        val c = controller(); c.start()
        fun live() = (c.state.value.transcript.items.lastOrNull { it is AssistantItem } as? AssistantItem)?.text.orEmpty()
        eventually(what = "the last word") { c.state.value.attached && live().endsWith("END") }
        assertEquals("every word, once, in order", words.joinToString("") + "END", live())
        assertEquals("the history is all there", 1500, c.state.value.transcript.items.count { it is UserItem })
        c.stop()
    }

    @Test fun `a chat opened in the middle of a run shows what the server holds in its queue`() = runBlocking {
        host.attachStatus = "streaming"
        host.attachQueue = ev("""{"steering":["prune the hedge"],"followUp":["then the lawn"]}""")
        connect()
        val c = controller(); c.start()
        eventually(what = "attached") { c.state.value.attached }
        assertEquals(listOf("prune the hedge", "then the lawn"), c.state.value.transcript.queueTexts())
        c.stop()
    }
}
