package dev.dickey.hearth.picks

import android.app.Application
import dev.dickey.hearth.feature.chat.Again
import dev.dickey.hearth.feature.chat.AgainLogic
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.Rewind
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.model.ApprovalStatus
import dev.dickey.hearth.model.ChatCan
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** Changing a message and trying it again: what the marks in the transcript mean, and that one request is sent once. Invented data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgainTest {
    // ---- the transcript ----
    private fun o(s: String): JsonObject = parseObject(s)!!
    private fun user(id: String, text: String, at: Int) = o("""{"type":"message","id":"$id","message":{"role":"user","timestamp":$at,"content":"$text"}}""")
    private fun says(id: String, text: String, at: Int) = o("""{"type":"message","id":"$id","message":{"role":"assistant","timestamp":$at,"stopReason":"stop","content":[{"type":"text","text":"$text"}]}}""")
    private fun mark(id: String, from: String, version: Int) = o("""{"type":"custom","customType":"hearth-rewind","id":"$id","data":{"from":"$from","version":$version,"retry":false}}""")
    private fun undone(id: String, of: String) = o("""{"type":"custom","customType":"hearth-rewind-undone","id":"$id","data":{"of":"$of"}}""")
    private fun texts(t: Transcript) = t.items.map { (it as? UserItem)?.text ?: (it as AssistantItem).text }
    private val start = listOf(user("m1", "Plan a bed", 1), says("a1", "Sure", 2), user("m2", "Three feet wide", 3), says("a2", "Then nine plants", 4))
    private val second = start + mark("M", "m2", 2) + user("m3", "Four feet wide", 5) + says("a3", "Then twelve", 6)

    @Test fun `the old version leaves the chat and the new one is 2 of 2`() {
        val t = TranscriptReducer.fromEntries(second)
        assertEquals(listOf("Plan a bed", "Sure", "Four feet wide", "Then twelve"), texts(t))
        val m = t.items[2] as UserItem
        assertEquals(2, m.version); assertEquals(1, (t.items[0] as UserItem).version)
        assertEquals(listOf(listOf("Three feet wide", "Then nine plants")), AgainLogic.older(m, t.rewinds).map { texts(Transcript(items = it)) })
        assertEquals("the next attach goes on from the end", "a3", t.lastEntryId)
    }

    @Test fun `a change of the change keeps every version, oldest first`() {
        val t = TranscriptReducer.fromEntries(second + mark("N", "m3", 3) + user("m4", "Five feet wide", 7))
        val m = t.items.last() as UserItem
        assertEquals(3, m.version)
        assertEquals(listOf("Three feet wide", "Four feet wide"), AgainLogic.older(m, t.rewinds).map { (it.first() as UserItem).text })
    }

    @Test fun `an earlier message changed takes everything after it along`() {
        val t = TranscriptReducer.fromEntries(second + mark("N", "m1", 2) + user("m4", "Plan a path", 7))
        assertEquals(listOf("Plan a path"), texts(t))
        val was = AgainLogic.older(t.items.last() as UserItem, t.rewinds).single()
        assertEquals(listOf("Plan a bed", "Sure", "Four feet wide", "Then twelve"), texts(Transcript(items = was)))
    }

    @Test fun `a mark for a message that is not here changes nothing`() {
        val t = TranscriptReducer.fromEntries(start + mark("M", "gone", 2) + user("m3", "Go on", 5))
        assertEquals(5, t.items.size); assertEquals(1, (t.items.last() as UserItem).version); assertTrue(t.rewinds.isEmpty())
    }

    @Test fun `a mark that was taken back does not count, wherever that stands`() {
        for (all in listOf(second + undone("U", "M"), start + mark("M", "m2", 2) + undone("U", "M") + user("m3", "Four feet wide", 5) + says("a3", "Then twelve", 6), listOf(undone("U", "M")) + second)) {
            val t = TranscriptReducer.fromEntries(all)
            assertEquals(listOf("Plan a bed", "Sure", "Three feet wide", "Then nine plants", "Four feet wide", "Then twelve"), texts(t))
            assertTrue(t.items.filterIsInstance<UserItem>().all { it.version == 1 && it.before == null })
        }
    }

    @Test fun `live - the message comes before its entry, and stays version 2`() {
        var t = TranscriptReducer.fromEntries(start)
        t = TranscriptReducer.applyEvent(t, JsonObject(mapOf("type" to kotlinx.serialization.json.JsonPrimitive("entry_appended"), "entry" to mark("M", "m2", 2))))
        t = TranscriptReducer.applyEvent(t, o("""{"type":"message_end","message":{"role":"user","timestamp":5,"content":"Four feet wide"}}"""))
        assertNull("its id is not known yet", (t.items.last() as UserItem).entryId)
        t = TranscriptReducer.applyEvent(t, JsonObject(mapOf("type" to kotlinx.serialization.json.JsonPrimitive("entry_appended"), "entry" to user("m3", "Four feet wide", 5))))
        val m = t.items.last() as UserItem
        assertEquals(3, t.items.size); assertEquals(2, m.version); assertEquals("M", m.before); assertEquals("m3", m.entryId)
        // The message after it is an ordinary one.
        assertEquals(1, (TranscriptReducer.applyEntry(t, user("m4", "Thanks", 8)).items.last() as UserItem).version)
    }

    @Test fun `what was typed and not stored yet is in no version`() {
        val t = TranscriptReducer.applyEntry(TranscriptReducer.fromEntries(start).withLocalUser(1, "One more thing", emptyList()), mark("M", "m2", 2))
        assertEquals(listOf("Plan a bed", "Sure", "One more thing"), texts(t)); assertEquals(2, t.rewinds["M"]!!.items.size)
    }

    @Test fun `an answered request goes with its version, one that waits stays`() {
        val gone = mapOf("M" to Rewind(listOf(UserItem("u:3", "x"), AssistantItem("a:4", "y")), 2))
        val cards = listOf(ApprovalCard("1", "a", status = ApprovalStatus.Allowed, after = "a:4"), ApprovalCard("2", "b", after = "a:4"), ApprovalCard("3", "c", status = ApprovalStatus.Allowed, after = "a:2"))
        assertEquals(listOf("2", "3"), AgainLogic.approvals(cards, gone).map { it.id })
    }

    @Test fun `it shows only where the server says this chat can, on one's own stored message, while nothing runs`() {
        val yes = ChatCan(again = ChatCan.Can(true)); val m = UserItem("u:1", "x", entryId = "m1")
        assertTrue(AgainLogic.can(m, yes, connected = true, busy = false))
        assertFalse(AgainLogic.can(m, yes, connected = true, busy = true)); assertFalse(AgainLogic.can(m, yes, connected = false, busy = false))
        assertFalse(AgainLogic.can(m, null, connected = true, busy = false)); assertFalse(AgainLogic.can(m, ChatCan(), connected = true, busy = false))
        assertFalse(AgainLogic.can(m, ChatCan(again = ChatCan.Can(false)), connected = true, busy = false))
        assertFalse(AgainLogic.can(m.copy(entryId = null), yes, connected = true, busy = false)); assertFalse(AgainLogic.can(m.copy(automation = "News"), yes, connected = true, busy = false))
        assertTrue(ServerFeatures.of(o("""{"again":1}""")).again); assertFalse(ServerFeatures.of(o("""{"inbox":1}""")).again)
    }

    // ---- the request ----
    private val calls = CopyOnWriteArrayList<String>()
    private val posts = CopyOnWriteArrayList<JsonObject>()
    private val sent = CopyOnWriteArrayList<String>()
    private val byRequest = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var changed = false
    @Volatile private var lose = 0
    @Volatile private var refuse: String? = null
    @Volatile private var cannot: String? = null
    private fun json(code: Int, body: String) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
    private val server = MockWebServer().also { s ->
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls += "${request.method} ${request.url.encodedPath}?${request.url.encodedQuery}"
                if (request.method == "GET") return json(200, cannot?.let { """{"ok":false,"reason":"no_way_back","message":"$it"}""" } ?: """{"ok":true,"messageId":"m2","version":2,"text":"Three feet wide","mayHaveChanged":$changed,"tools":[]}""")
                val b = parseObject(request.body?.utf8().orEmpty())!!; posts += b
                refuse?.let { return json(409, """{"error":"conflict","reason":"busy","message":"$it"}""") }
                val words = b.str("text") ?: "same"
                if (byRequest.putIfAbsent(b.str("requestId")!!, words) == null) sent += words
                if (lose > 0) { lose--; return MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build() }
                return json(200, """{"sent":true,"again":false,"version":2}""")
            }
        }
        s.start()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val said = CopyOnWriteArrayList<String>()
    private val again = Again(scope, { "work" }, ChatsApi(OkHttpClient.Builder().retryOnConnectionFailure(false).build()) { ServerConfig(server.url("/").toString().trimEnd('/'), "test-token") }, "c1") { said += it }
    @After fun tearDown() { scope.cancel(); runCatching { server.close() } }
    private fun until(what: String, ok: () -> Boolean) { val end = System.currentTimeMillis() + 10_000; while (!ok()) { if (System.currentTimeMillis() > end) throw AssertionError("never: $what"); Thread.sleep(10) } }

    @Test fun `try again goes at once where nothing was changed`() {
        again.open("m2", change = false); until("sent") { sent.size == 1 && again.ui.value == null }
        assertEquals(listOf("GET /api/chats/c1/again?profile=work&message=m2", "POST /api/chats/c1/again?profile=work"), calls.toList())
        assertEquals("m2", posts.single().str("messageId")); assertNull("the same message, as the server has it", posts.single().str("text"))
    }

    @Test fun `where files may have changed nothing goes out before the person said so`() {
        changed = true
        again.open("m2", change = false); until("asked") { again.ui.value?.ask != null }; Thread.sleep(150)
        assertTrue(posts.isEmpty())
        again.send(); until("sent") { sent.size == 1 && again.ui.value == null }
    }

    @Test fun `a change sends the new words, unchanged words go as the same message`() {
        again.open("m2", change = true); until("asked") { again.ui.value?.ask != null }; Thread.sleep(100)
        assertTrue("a change waits for its words", posts.isEmpty()); assertEquals("Three feet wide", again.ui.value!!.text)
        again.text("Four feet wide"); again.send(); until("sent") { again.ui.value == null }
        assertEquals("Four feet wide", posts.single().str("text"))
        again.open("m2", change = true); until("asked") { again.ui.value?.ask != null }; again.send(); until("sent") { posts.size == 2 }
        assertNull(posts[1].str("text"))
    }

    @Test fun `without an answer the words stay, and trying again sends them once`() {
        lose = 1
        again.open("m2", change = true); until("asked") { again.ui.value?.ask != null }
        again.text("Four feet wide"); again.send(); until("said") { again.ui.value?.problem != null }
        assertEquals(AgainLogic.LOST, again.ui.value!!.problem); assertEquals("Four feet wide", again.ui.value!!.text)
        again.send(); until("sent") { again.ui.value == null }
        assertEquals(1, posts.map { it.str("requestId") }.distinct().size); assertEquals(listOf("Four feet wide"), sent.toList())
    }

    @Test fun `other words are another request`() {
        refuse = "Stop the chat first."
        again.open("m2", change = true); until("asked") { again.ui.value?.ask != null }
        again.text("Four"); again.send(); until("refused") { again.ui.value?.problem != null }
        assertEquals("Stop the chat first.", again.ui.value!!.problem)
        again.text("Five"); assertNull(again.ui.value!!.problem); refuse = null; again.send(); until("sent") { again.ui.value == null }
        assertNotEquals(posts[0].str("requestId"), posts[1].str("requestId")); assertEquals(listOf("Five"), sent.toList())
    }

    @Test fun `the new version in the chat closes what waited for an answer`() {
        lose = 1; again.open("m2", change = false); until("said") { again.ui.value?.problem != null }
        again.arrived(listOf(Rewind(listOf(UserItem("u:9", "other", entryId = "m9")), 0))); assertTrue(again.ui.value != null)
        again.arrived(listOf(Rewind(listOf(UserItem("u:3", "x", entryId = "m2")), 0))); assertNull(again.ui.value)
    }

    @Test fun `the server's no is said in its words and nothing opens`() {
        cannot = "This message can\u2019t be changed any more."
        again.open("m2", change = true); until("said") { said.isNotEmpty() }
        assertEquals(cannot, said.single()); assertNull(again.ui.value); assertTrue(posts.isEmpty())
    }

    @Test fun `words of a sheet that was swiped away come back, Cancel lets go of them`() {
        again.open("m2", change = true); until("asked") { again.ui.value?.ask != null }; again.text("Four"); again.close()
        again.open("m2", change = true); until("asked") { again.ui.value?.ask != null }; assertEquals("Four", again.ui.value!!.text); again.cancel()
        again.open("m2", change = true); until("asked") { again.ui.value?.ask != null }; assertEquals("Three feet wide", again.ui.value!!.text)
    }
}
