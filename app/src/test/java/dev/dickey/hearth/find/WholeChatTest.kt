package dev.dickey.hearth.find

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.data.PlainSecretBox
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.eventually
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatController
import dev.dickey.hearth.feature.chat.ChatState
import dev.dickey.hearth.feature.chat.FindLogic
import dev.dickey.hearth.feature.chat.LiveMark
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.chat.WholeChat
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.Backoff
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A long chat opens with the messages the phone kept; a search gets the ones before them. */
class WholeChatTest {
    @get:Rule val tmp = TemporaryFolder()
    private val host = FakePiHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: PiHostClient
    private lateinit var sessions: SessionsRepository
    private lateinit var cache: TranscriptCache

    private fun entry(n: Int, role: String = if (n % 2 == 1) "user" else "assistant", text: String = "message $n"): JsonObject =
        parseObject("""{"type":"message","id":"e$n","message":{"role":"$role","timestamp":${1764600000000 + n},"content":[{"type":"text","text":"$text"}]}}""")!!

    @Before fun setUp() {
        host.start(); host.session("s1", "Garden")
        host.entries["s1"] = (1..700).map { entry(it) }.toMutableList()
        val settings = SettingsStore(PreferenceDataStoreFactory.create(scope = scope) { tmp.newFile("p.preferences_pb").also { it.delete() } }, PlainSecretBox())
        client = PiHostClient(OkHttpClient(), scope, Backoff(10, 50), sleep = { delay(20) })
        sessions = SessionsRepository(client, settings, scope); cache = TranscriptCache(tmp.newFolder("tc"))
        host.acceptNext(3); client.connect(ServerConfig(host.address, host.token))
    }
    @After fun tearDown() { client.disconnect(); scope.cancel(); host.stop() }
    private fun controller() = ChatController("s1", client, sessions, cache, scope)

    @Test fun `the messages before the kept ones come in order and once`() = runBlocking {
        cache.save("s1", (101..700).map { entry(it) })
        val c = controller(); c.start()
        eventually { c.state.value.attached }
        assertEquals(600, c.state.value.transcript.items.size)
        assertEquals(FindLogic.Older.Failed, c.state.value.older)
        c.loadOlder(); c.loadOlder()
        eventually { c.state.value.older == FindLogic.Older.Done }
        val t = c.state.value.transcript
        assertEquals((1..700).map { if (it % 2 == 1) "u:${1764600000000 + it}" else "a:${1764600000000 + it}:0" }, t.items.map { it.key })
        assertEquals("e700", t.lastEntryId)
        assertEquals(1, host.requestsOfType("pi.command").count { it.toString().contains("get_entries") })
        c.stop()
    }

    @Test fun `a chat that is here from its first message asks for nothing`() = runBlocking {
        val c = controller(); c.start()
        eventually { c.state.value.attached }
        assertEquals(FindLogic.Older.Done, c.state.value.older)
        c.loadOlder(); delay(100)
        assertEquals(0, host.requestsOfType("pi.command").count { it.toString().contains("get_entries") })
        c.stop()
    }

    @Test fun `a beginning the server does not know is not called found`() = runBlocking {
        cache.save("s1", (101..700).map { entry(it) })
        val c = controller(); c.start()
        eventually { c.state.value.attached }
        host.entries["s1"] = (300..700).map { entry(it) }.toMutableList()
        c.loadOlder(); eventually { host.requestsOfType("pi.command").any { it.toString().contains("get_entries") } }
        eventually { c.state.value.older == FindLogic.Older.Failed }
        assertEquals(600, c.state.value.transcript.items.size)
        c.stop()
    }

    @Test fun `an answer that is being written stays at the end`() {
        val kept = (5..8).map { entry(it) }
        val now = TranscriptReducer.fromEntries(kept).copy(running = true).withItem(AssistantItem("a:live:0", "so f", streaming = true)).withItem(UserItem("u:local:1", "and this"))
        val t = WholeChat.join(TranscriptReducer.fromEntries((1..4).map { entry(it) }), kept, now)
        assertEquals((1..8).map { "message $it" } + listOf("so f", "and this"), t.items.map { (it as? UserItem)?.text ?: (it as AssistantItem).text })
        assertEquals(true, t.running)
        assertEquals(listOf(LiveMark(6, 3)), WholeChat.marks(listOf(LiveMark(2, 3)), now.items, t.items))
    }

    @Test fun `an older version that only the older part knows of leaves the chat`() {
        val marker = parseObject("""{"type":"custom","customType":"hearth-rewind","id":"m1","data":{"from":"e3","version":2}}""")!!
        val kept = listOf(entry(5), entry(6), marker, entry(7), entry(8))
        val now = TranscriptReducer.fromEntries(kept)
        assertEquals(4, now.items.size)
        val t = WholeChat.join(TranscriptReducer.fromEntries((1..4).map { entry(it) }), kept, now)
        assertEquals(listOf(1, 2, 7, 8).map { "message $it" }, t.items.map { (it as? UserItem)?.text ?: (it as AssistantItem).text })
    }

    @Test fun `what may be said about the whole chat`() {
        val on = ChatState(attached = true); val off = ChatState()
        val done = FindLogic.Older.Done; val failed = FindLogic.Older.Failed; val searching = FindLogic.Older.Searching
        fun of(own: FindLogic.Older, st: ChatState, parts: Int? = null, online: Boolean = true, waited: Boolean = true) = WholeChat.older(own, st, parts, online, waited)
        assertEquals(done, of(done, on))
        assertEquals(searching, of(searching, on))
        assertEquals(failed, of(failed, on))
        assertEquals("the server has not answered yet", searching, of(done, off))
        assertEquals("only the copy on the phone", FindLogic.Older.Saved, of(done, off, online = false))
        assertEquals(failed, of(failed, off, online = false))
        assertEquals("its earlier parts are on their way", searching, of(done, on, parts = 0, waited = false))
        assertEquals(failed, of(done, on, parts = 0))
        assertEquals(done, of(done, on.copy(historyTitles = listOf("Earlier")), parts = 1))
        assertEquals(failed, of(done, on.copy(historyTitles = listOf("Earlier \u00b7 ${WholeChat.NOT_LOADED}")), parts = 1))
    }
}
