package dev.dickey.hearth.picks

import dev.dickey.hearth.inbox.FakeInbox
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** The server's side of questions, in memory, as its documents describe it. Two profiles. Invented data only. */
class FakePicks {
    class Q(val id: String, val profile: String, val chat: String, val question: String, val answers: List<String>, val at: Long) {
        @Volatile var status = "pending"; @Volatile var answer: String? = null; @Volatile var request: String? = null
        fun json() = buildJsonObject {
            put("id", id); put("chatId", chat); put("question", question); put("answers", JsonArray(answers.map(::JsonPrimitive))); put("createdAt", at); put("status", status)
            if (answer != null) put("answer", answer) else put("answer", JsonNull); put("settledAt", JsonNull)
        }
    }
    val features = ConcurrentHashMap<String, Int>(mapOf("questions" to 1))
    val questions = CopyOnWriteArrayList<Q>()
    /** "METHOD path?query body" of every call but server-info. */
    val calls = CopyOnWriteArrayList<String>()
    /** This many answers are taken, but their reply never arrives. */
    @Volatile var loseReplies = 0
    /** An answer the chat cannot take now: reason to message. */
    @Volatile var refuse: Pair<String, String>? = null
    /** Messages taken over REST: "profile chat text", each once. */
    val sent = CopyOnWriteArrayList<String>()
    private val byRequest = ConcurrentHashMap<String, String>()
    /** Runs when a message arrives, before it is answered. */
    @Volatile var onMessage: () -> Unit = {}
    /** What `GET /api/chats/:id` says of a chat's Inbox state; one that is not here does not exist. */
    val chatState = ConcurrentHashMap<String, String>()
    /** The next list waits for this before it is sent, with what it held when it was asked. */
    @Volatile var holdList: java.util.concurrent.CountDownLatch? = null

    fun ask(id: String, answers: List<String> = listOf("Gravel", "Wood chips"), profile: String = "personal", chat: String = "c1", question: String = "What should the path be made of?", at: Long = FakeInbox.T0) = Q(id, profile, chat, question, answers, at).also { questions += it }
    fun posts() = calls.filter { it.startsWith("POST ") }

    fun owns(r: RecordedRequest) = r.url.encodedPath.let { it == "/api/server-info" || it.startsWith("/api/questions") || MESSAGES.matches(it) || CHAT.matches(it) }
    private fun json(code: Int, o: JsonObject) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(o.toString()).build()
    private fun conflict(reason: String, message: String, q: Q?) = json(409, buildJsonObject { put("error", "conflict"); put("reason", reason); put("message", message); if (q != null) put("question", q.json()) })
    private fun missing() = json(404, buildJsonObject { put("error", "not_found"); put("message", "No such question") })

    fun handle(r: RecordedRequest): MockResponse {
        val p = r.url.encodedPath; val body = r.body?.utf8().orEmpty()
        if (p == "/api/server-info") return json(200, buildJsonObject { put("version", "0.40.0"); put("features", buildJsonObject { features.forEach { (k, v) -> put(k, v) } }) })
        calls += listOf("${r.method} $p" + r.url.encodedQuery?.let { "?$it" }.orEmpty(), body).filter { it.isNotEmpty() }.joinToString(" ")
        CHAT.matchEntire(p)?.let { m -> val id = m.groupValues[1]; return chatState[id]?.let { s -> json(200, buildJsonObject { put("chat", FakeInbox.chat(id, "Garden path", "personal", s, if (s == "needs_you") "question" else null)) }) } ?: missing() }
        val profile = r.url.queryParameter("profile") ?: return json(400, buildJsonObject { put("error", "bad_request"); put("message", "Name a profile") })
        MESSAGES.matchEntire(p)?.let { m -> return message(m.groupValues[1], profile, body) }
        val parts = p.removePrefix("/api/questions").trim('/').split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) {
            val chat = r.url.queryParameter("chat")
            val mine = questions.filter { it.profile == profile }
            val answer = json(200, buildJsonObject { put("questions", JsonArray((if (chat == null) mine.filter { it.status == "pending" }.sortedBy { it.at } else mine.filter { it.chat == chat }.sortedByDescending { it.at }).map { it.json() })) })
            holdList?.let { holdList = null; it.await(20, java.util.concurrent.TimeUnit.SECONDS) }
            return answer
        }
        val q = questions.firstOrNull { it.id == parts[0] && it.profile == profile } ?: return missing()
        if (parts.getOrNull(1) != "answer") return json(200, buildJsonObject { put("question", q.json()) })
        val o = parseObject(body); val request = o?.str("requestId"); val answer = o?.str("answer")
        val again = q.status == "answered" && request != null && request == q.request
        if (!again) {
            if (q.status == "answered") return conflict("already_answered", "This question was already answered.", q)
            if (q.status != "pending") return conflict("already_settled", "This question is settled.", q)
            refuse?.let { (reason, message) -> return conflict(reason, message, null) }
            if (answer !in q.answers) return json(400, buildJsonObject { put("error", "bad_request"); put("message", "Not one of the answers") })
            q.status = "answered"; q.answer = answer; q.request = request
        }
        if (loseReplies > 0) { loseReplies--; return MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build() }
        return json(200, buildJsonObject { put("question", q.json()); put("again", again) })
    }

    @Synchronized private fun message(chat: String, profile: String, body: String): MockResponse {
        onMessage()
        val o = parseObject(body); val id = o?.str("requestId"); val text = o?.str("text").orEmpty()
        if (id == null || !id.matches(Regex("[A-Za-z0-9_.:-]{8,100}"))) return json(400, buildJsonObject { put("error", "bad_request"); put("message", "Bad requestId") })
        val before = byRequest[id]
        if (before != null && before != text) return conflict("request_id_used", "This id was used for another message.", null)
        if (before == null) {
            refuse?.let { (reason, message) -> return conflict(reason, message, null) }
            byRequest[id] = text; sent += "$profile $chat $text"
        }
        if (loseReplies > 0) { loseReplies--; return MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build() }
        return json(200, buildJsonObject { put("sent", true); put("again", before != null); put("queued", false) })
    }

    fun server(also: (RecordedRequest) -> MockResponse? = { null }): MockWebServer = MockWebServer().also { s ->
        s.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse = also(request) ?: if (owns(request)) handle(request) else MockResponse.Builder().code(404).build() }
        s.start()
    }

    companion object {
        private val CHAT = Regex("/api/chats/([^/]+)")
        private val MESSAGES = Regex("/api/chats/([^/]+)/messages")
        /** `chats.changed` as every connection gets it. */
        fun changed(chat: String, profile: String = "personal", state: String? = "needs_you", reason: String? = "question") = buildJsonObject {
            put("v", 1); put("type", "chats.changed"); put("change", "updated"); put("chatId", chat); put("chat", FakeInbox.chat(chat, "Garden path", profile, state, reason))
        }
        fun frame(raw: JsonObject) = Frame("chats.changed", null, null, raw)
    }
}
