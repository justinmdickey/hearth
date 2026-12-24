package dev.dickey.hearth.picks

import dev.dickey.hearth.feature.chat.Side
import dev.dickey.hearth.feature.chat.SideLogic
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.model.SideQuestion
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Questions on the side of a chat, against the server's side as its documents describe it. Invented data. */
class SideTest {
    private class Q(val id: String, val question: String, val at: Long, @Volatile var status: String = "running", @Volatile var answer: String = "", @Volatile var became: String? = null) {
        fun json() = buildJsonObject { put("id", id); put("chatId", "c1"); put("question", question); put("status", status); put("answer", answer); put("cut", false); if (status == "failed") put("error", "The model was too busy."); put("at", at); became?.let { put("becameChat", it) } }
    }
    private val qs = CopyOnWriteArrayList<Q>()
    private val byRequest = ConcurrentHashMap<String, Q>()
    private val calls = CopyOnWriteArrayList<String>()
    @Volatile private var lose = 0
    @Volatile private var refuse: String? = null
    @Volatile private var holdList: CountDownLatch? = null
    private fun json(code: Int, o: JsonObject) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(o.toString()).build()
    private fun one(code: Int, q: Q) = json(code, buildJsonObject { put("sideQuestion", q.json()) })
    private fun missing() = json(404, buildJsonObject { put("error", "not_found"); put("message", "No such question") })
    private val server = MockWebServer().also { s ->
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.url.encodedPath; calls += "${request.method} $p"
                if (request.url.queryParameter("profile") != "work") return missing()
                if (p == "/api/chats/c1/side-questions" && request.method == "GET") {
                    val answer = json(200, buildJsonObject { put("sideQuestions", JsonArray(qs.sortedByDescending { it.at }.map { it.json() })) })
                    holdList?.let { holdList = null; it.await(20, TimeUnit.SECONDS) }
                    return answer
                }
                if (p == "/api/chats/c1/side-questions") {
                    val b = parseObject(request.body?.utf8().orEmpty())!!
                    refuse?.let { return json(409, buildJsonObject { put("error", "conflict"); put("reason", "busy"); put("message", it) }) }
                    val q = byRequest.getOrPut(b.str("requestId")!!) { Q("q${qs.size + 1}", b.str("text")!!, 100L + qs.size).also { qs += it } }
                    if (lose > 0) { lose--; return MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build() }
                    return one(202, q)
                }
                val parts = p.removePrefix("/api/side-questions/").split('/'); val q = qs.firstOrNull { it.id == parts[0] } ?: return missing()
                return when {
                    request.method == "DELETE" -> { qs -= q; json(200, buildJsonObject { put("ok", true) }) }
                    parts.getOrNull(1) == "chat" -> { q.became = q.became ?: "n-${q.id}"; json(201, buildJsonObject { put("chat", buildJsonObject { put("id", q.became); put("title", "Beds") }) }) }
                    else -> one(200, q)
                }
            }
        }
        s.start()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opened = CopyOnWriteArrayList<String>()
    private val side = Side(scope, { "work" }, ChatsApi(OkHttpClient.Builder().retryOnConnectionFailure(false).build()) { ServerConfig(server.url("/").toString().trimEnd('/'), "test-token") }, "c1") { opened += it }
    private val ui get() = side.ui.value
    @After fun tearDown() { scope.cancel(); runCatching { server.close() } }
    private fun until(what: String, ok: () -> Boolean) { val end = System.currentTimeMillis() + 10_000; while (!ok()) { if (System.currentTimeMillis() > end) throw AssertionError("never: $what; $ui"); Thread.sleep(10) } }
    private fun hear(id: String, status: String, chat: String = "c1", profile: String = "work") = side.onFrame(Frame("side.changed", null, null, buildJsonObject { put("type", "side.changed"); put("profile", profile); put("chatId", chat); put("id", id); put("status", status) }))
    private fun ask(words: String): String { side.open(); side.text(words); side.ask(); until("asked") { !ui.sending && ui.shown != null }; return ui.shown!! }
    private fun answer(id: String, words: String) { qs.first { it.id == id }.let { it.answer = words; it.status = "done" }; hear(id, "done"); until("answered") { ui.list.first { it.id == id }.done } }

    @Test fun `asked, answered, looked at`() {
        val took = CopyOnWriteArrayList<String>()
        side.open("How deep?"); assertEquals("what stands in the box is the question", "How deep?", ui.text); side.ask { took += it }
        until("asked") { ui.shown != null }; assertEquals(listOf("How deep?"), took.toList()); assertTrue(ui.one!!.running); assertEquals("", ui.text)
        side.close(); assertEquals("Answering on the side\u2026", SideLogic.line(ui.waiting!!))
        answer("q1", "A foot."); assertEquals("Answered on the side", SideLogic.line(ui.waiting!!))
        side.show("q1"); assertEquals("A foot.", ui.one!!.answer); side.close(); assertNull("looked at", ui.waiting)
    }

    @Test fun `without an answer the words stay, and asking again asks once`() {
        lose = 1; val took = CopyOnWriteArrayList<String>(); side.open(); side.text("How deep?"); side.ask { took += it }
        until("the line") { ui.problem == SideLogic.LOST }; assertEquals("How deep?", ui.text); assertTrue(took.isEmpty())
        side.ask(); until("asked") { ui.shown == "q1" }; assertEquals(1, qs.size)
        side.show(null); side.text("How deep?"); side.ask(); until("a second one, asked on purpose") { qs.size == 2 }
    }

    @Test fun `the server's no is said in its words`() {
        refuse = "One is being answered."; side.open(); side.text("How deep?"); side.ask(); until("the line") { ui.problem == "One is being answered." }
        assertEquals("How deep?", ui.text); assertTrue(ui.open); refuse = null; side.ask(); until("asked") { ui.shown != null }
    }

    @Test fun `discarded it is gone, here or on another device, and no older look brings it back`() {
        val a = ask("How deep?"); side.discard(a); until("gone") { ui.list.isEmpty() }; assertTrue(qs.isEmpty()); assertFalse(ui.open)
        val b = ask("How wide?"); val hold = CountDownLatch(1); holdList = hold
        val reading = Thread { runBlocking { side.load() } }.also { it.start() }; until("read") { holdList == null }
        hear(b, "discarded"); assertTrue(ui.list.isEmpty()); hold.countDown(); reading.join(10_000); assertTrue(ui.list.toString(), ui.list.isEmpty())
    }

    @Test fun `after a connection the list is read, and what came meanwhile is newer than it`() {
        qs += Q("q8", "Before", 1, "done", "Yes."); val a = ask("How deep?"); val hold = CountDownLatch(1); holdList = hold
        val reading = Thread { runBlocking { side.load() } }.also { it.start() }; until("read") { holdList == null }
        answer(a, "A foot."); hold.countDown(); reading.join(10_000)
        assertEquals(listOf(a to true, "q8" to true), ui.list.map { it.id to it.done })
        assertEquals("a late \"running\" does not take the answer back", ui.list, SideLogic.merge(ui.list, ui.list[0].copy(status = "running", answer = "")))
    }

    @Test fun `another chat or profile is not this one's business`() {
        ask("How deep?"); val before = calls.size; hear("q1", "discarded", chat = "c2"); hear("q1", "discarded", profile = "personal"); hear("q1", "done", chat = "c2"); Thread.sleep(150)
        assertEquals(1, ui.list.size); assertEquals(before, calls.size)
    }

    @Test fun `it becomes a chat, which opens, and the same one the next time`() {
        val a = ask("How deep?"); answer(a, "A foot."); side.toChat(a); until("open") { opened.size == 1 }; assertFalse(ui.open); assertEquals("n-q1", ui.list.single().becameChat)
        side.show(a); side.toChat(a); until("again") { opened.size == 2 }; assertEquals(listOf("n-q1", "n-q1"), opened.toList())
    }

    @Test fun `read as the server says it`() {
        assertTrue(ServerFeatures.of(parseObject("""{"sideQuestions":1}""")).sideQuestions); assertFalse(ServerFeatures.of(parseObject("""{"inbox":1}""")).sideQuestions)
        val q = SideQuestion.of(parseObject("""{"id":"q1","chatId":"c1","question":"How?","status":"failed","answer":null,"error":"Too busy.","becameChat":null}"""))!!
        assertEquals("Too busy.", q.error); assertEquals("", q.answer); assertNull(q.becameChat); assertEquals("failed", SideQuestion.of(parseObject("""{"id":"q1","status":"later"}"""))!!.status); assertNull(SideQuestion.of(parseObject("{}")))
    }
}
