package dev.dickey.hearth

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.QueueDispatcher
import mockwebserver3.RecordedRequest
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A small local WebSocket server that speaks the pi-host protocol (hello, sessions.*, pi.command, pi.event) with recorded
 * fixtures. Tests never touch a real server or model.
 */
class FakePiHost(val token: String = "test-token") {
    val server = MockWebServer()
    val received = CopyOnWriteArrayList<JsonObject>()
    val sockets = CopyOnWriteArrayList<WebSocket>()
    val sessions = CopyOnWriteArrayList<JsonObject>()
    val entries = HashMap<String, MutableList<JsonObject>>()
    val connections = AtomicInteger()
    @Volatile var replaceHistory = false
    @Volatile var assistantDir: String? = "/workspace/assistant"
    /** Unanswered dialogs by session, as pi's extension_ui_request objects. Shown in attach's pendingUi. */
    val pendingUi = HashMap<String, MutableList<JsonObject>>()
    /** `id -> confirmed` for every answer the fake accepted over the socket. */
    val answers = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    @Volatile var promptStatus = "streaming"

    val address: String get() = "http://${server.hostName}:${server.port}"

    val brain = FakeBrain(token)
    val library = FakeLibrary(token)
    /** 1.29: the projects routes. Off by default: this fake is then a server from before projects, as every older test expects. */
    val projects = FakeProjects(token).also { it.enabled = false }
    fun libraryChanged(kind: String, change: String, idOrPath: String, from: String? = null) = push(buildJsonObject {
        put("v", 1); put("type", "library.changed"); put("kind", kind); put(if (kind == "artifact") "id" else "path", idOrPath); put("change", change); if (from != null) put("from", from)
    })
/** What get_session_stats answers (percent is 0–100; any field may be null). */
    @Volatile var contextUsage: JsonObject = buildJsonObject { put("tokens", 42000); put("maxTokens", 200000); put("percent", 21.0) }
    /** 1.15: more get_session_stats fields (model, rateLimit, thinkingLevel, cost), merged into the answer as given. */
    @Volatile var statsExtra: JsonObject = JsonObject(emptyMap())
    /** The connection breaks when the queue is cleared, before the answer. */
    @Volatile var cutOnClear = false
    /** What `clear_queue` answers as its data: the cleared queue (null = no data, like an older server). */
    @Volatile var clearData: JsonObject? = null
    /** What `abort` answers as its data (a server that sends waiting messages on after Stop says `{"queueKept":n}`; null = an older server, which dropped them). */
    @Volatile var abortData: JsonObject? = null
    /** `abort` is answered this much later (a server that stops the run before it answers). */
    @Volatile var abortDelayMs: Long = 0
    /** True: prompts are taken but never answered, like a server that is too busy to say so. */
    @Volatile var silentPrompts = false
    /** The next this-many prompts are refused (the server did not take them). */
    val refusePrompts = java.util.concurrent.atomic.AtomicInteger(0)
    /** How long a refusal takes to arrive: long enough and the screen has drawn the emptied box first, as on a phone. */
    @Volatile var refuseDelayMs = 0L
    /** True: prompts never arrive (the connection ate them): not taken, not answered. */
    @Volatile var dropPrompts = false
    /** A prompt's answer is this much later; the server has taken it at once. */
    @Volatile var promptDelayMs = 0L
    /** Like the 1.29 server: while a run is live a prompt must say how it joins (`streamingBehavior`), or it is refused. A run starts with a taken prompt and ends with [endRun]. */
    @Volatile var strictBusy = false
    /** A taken prompt becomes a stored user message (pushed as `entry_appended`), or waits in the queue while a run is live. */
    @Volatile var storePrompts = false
    /** Every prompt the server took and ran, once each: a repeated command id is answered as done and not run again, like the real server. */
    val promptsRun = CopyOnWriteArrayList<JsonObject>()
    private val promptIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val busy: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val queued = java.util.concurrent.ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
    private val stored = AtomicInteger()
    /** The daemon restarted: it no longer knows which command ids it ran. */
    fun forgetPromptIds() = promptIds.clear()
    fun ran(sessionId: String? = null): List<String> = promptsRun.filter { sessionId == null || it.str("sessionId") == sessionId }.mapNotNull { it.obj("command")?.str("message") }
    private fun store(sid: String, text: String) {
        val e = buildJsonObject { put("type", "message"); put("id", "p-${stored.incrementAndGet()}"); put("message", buildJsonObject { put("role", "user"); put("timestamp", 1798003000000 + stored.get()); put("content", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) }) }) }
        synchronized(entries) { entries.getOrPut(sid) { ArrayList() }.add(e) }
        pushEvent(sid, buildJsonObject { put("type", "entry_appended"); put("entry", e) })
    }
    private fun queueOf(sid: String?) = buildJsonObject { put("steering", JsonArray(sid?.let { queued[it] }.orEmpty().map { JsonPrimitive(it) })); put("followUp", JsonArray(emptyList())) }
    /** The run ends; what waited behind it is stored. */
    fun endRun(sid: String) {
        busy.remove(sid)
        pushEvent(sid, buildJsonObject { put("type", "agent_settled") })
        val waited = queued.remove(sid).orEmpty()
        if (waited.isNotEmpty()) pushEvent(sid, buildJsonObject { put("type", "queue_update"); put("steering", JsonArray(emptyList())); put("followUp", JsonArray(emptyList())) })
        waited.forEach { store(sid, it) }
    }
    /** True when the prompt was taken (now, or earlier under the same id); false when it is refused. */
    private fun take(m: JsonObject): Boolean {
        val sid = m.str("sessionId") ?: return true
        val cmd = m.obj("command") ?: return true
        val id = cmd.str("id")
        if (id != null && id in promptIds) return true
        val joins = cmd.str("streamingBehavior") != null
        if (strictBusy && sid in busy && !joins) return false
        if (id != null) promptIds.add(id)
        promptsRun.add(m)
        val text = cmd.str("message").orEmpty()
        if (sid in busy && (strictBusy || storePrompts)) {
            queued.getOrPut(sid) { CopyOnWriteArrayList() }.add(text)
            pushEvent(sid, buildJsonObject { put("type", "queue_update"); put("steering", JsonArray(queued[sid].orEmpty().map { JsonPrimitive(it) })); put("followUp", JsonArray(emptyList())) })
        } else {
            if (strictBusy) busy.add(sid)
            if (storePrompts) store(sid, text)
        }
        return true
    }
    /** The status the attach answer carries ("streaming" = a run is live). */
    @Volatile var attachStatus = "idle"
    /** 1.15: what `compact` answers as its data (null = no data, like before). */
    @Volatile var compactData: JsonObject? = null
    /** 1.15: hold get_session_stats answers this long (on another thread), so a later command can overtake them. */
    @Volatile var statsDelayMs: Long = 0

    /** Sessions the server answers not_found for (deleted), even if listed. */
    val goneSessions: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** With [strictAttach], pi.command on a session this server has not seen attached answers "sessions.attach first" (like the real one). */
    @Volatile var strictAttach = false
    val attached: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** How many times each session was attached without a detach between: like a daemon that adds a subscription per attach, every event is then sent that many times. */
    val subscriptions = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val tracked = HashSet<String>()
    var attachDelayMs = 60L
    /** The queue the attach answer carries (null = empty, as before). */
    @Volatile var attachQueue: JsonObject? = null
    /** Runs right after an attach answer went out, on the same thread: what it pushes follows the answer on the wire with nothing between. */
    @Volatile var afterAttach: ((sessionId: String) -> Unit)? = null

    /** Another fake's REST routes on this server, asked first (null = not one of its own). */
    @Volatile var rest: (RecordedRequest) -> MockResponse? = { null }

    fun start() {
        server.dispatcher = object : QueueDispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                rest(request) ?: when {
                    request.url.encodedPath.startsWith("/api/brain") -> brain.handle(request)
                    library.owns(request) -> library.handle(request)
                    projects.enabled && projects.owns(request) -> projects.handle(request)
                    request.url.encodedPath.startsWith("/api/files/") -> serveFile(request)
                    request.url.encodedPath == "/api/voice/stt" -> sttUpgrade(request)
                    request.url.encodedPath == "/api/voice/models" -> voiceList(request)
                    request.url.encodedPath == "/api/voice/transcriptions" -> transcribed(request)
                    else -> super.dispatch(request)
                }
        }
        server.start()
    }
    fun stop() { runCatching { server.close() } }

    /** Files the assistant "wrote": path under files/ -> bytes. */
    val files = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    val fileRequests = CopyOnWriteArrayList<String>()
    private fun serveFile(r: RecordedRequest): MockResponse {
        fileRequests.add(r.url.encodedPath)
        if (r.headers["Authorization"] != "Bearer $token") return MockResponse.Builder().code(401).build()
        val bytes = files[r.url.encodedPath.removePrefix("/api/files/")] ?: return MockResponse.Builder().code(404).build()
        return MockResponse.Builder().code(200).body(okio.Buffer().write(bytes)).build()
    }

    /** What the live speech socket does. Each audio frame number n (1-based) sends `script[n]`; `stop` sends `done`. */
    class SttScript(
        val script: Map<Int, String> = emptyMap(), val done: String = """{"type":"done","text":""}""",
        /** Sent right after `start`. */
        val onStart: String? = null, val failUpgrade: Int? = null,
        /** Everything sent right after [onStart], then the socket closes with this code, `done` or not. */
        val then: List<String> = emptyList(), val closeWith: Int? = null,
        /** The connection breaks, without a goodbye, when this audio frame arrives. */
        val breakAt: Int? = null,
        /** `stop` gets no answer until [sttAnswer] sends it. */
        val holdDone: Boolean = false,
    )
    @Volatile var sttScript = SttScript()
    /** What a dictation with this model meets (null = no model named); [sttScript] when null. */
    @Volatile var sttFor: ((model: String?) -> SttScript)? = null
    val sttFrames = CopyOnWriteArrayList<String>()           // "start", "audio:<bytes>", "stop"
    /** The `start` messages as they came, and the audio bytes that followed each. */
    val sttStarts = CopyOnWriteArrayList<JsonObject>()
    val sttAudio = CopyOnWriteArrayList<java.io.ByteArrayOutputStream>()
    @Volatile private var sttSocket: WebSocket? = null
    fun sttAnswer(vararg messages: String) { val ws = sttSocket!!; messages.forEach { ws.send(it) }; ws.close(1000, "done") }
    /** `GET /api/voice/models`: null = a server without it. */
    @Volatile var voiceModels: JsonObject? = null
    val voiceAsked = CopyOnWriteArrayList<String?>()
    /** Finished recordings that were sent: profile, model and the size of the WAV. [transcribe] answers each: a text, or status, reason and message. */
    data class SentRecording(val profile: String?, val model: String?, val wav: Int)
    val recordingsSent = CopyOnWriteArrayList<SentRecording>()
    @Volatile var transcribe: (SentRecording) -> Any = { "Buy oat milk." }
    private fun transcribed(r: RecordedRequest): MockResponse {
        val body = r.body!!.toByteArray().toString(Charsets.ISO_8859_1)
        fun part(name: String) = Regex("name=\"$name\"[^\r]*\r\n(?:[^\r]+\r\n)*\r\n(.*?)\r\n--", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)
        val s = SentRecording(r.url.queryParameter("profile"), part("model"), part("file")?.length ?: 0).also { recordingsSent += it }
        if (r.headers["Authorization"] != "Bearer $token") return MockResponse.Builder().code(401).build()
        return when (val a = transcribe(s)) {
            is Triple<*, *, *> -> MockResponse.Builder().code(a.first as Int).body("""{"error":"x","reason":"${a.second}","message":"${a.third}"}""").build()
            else -> MockResponse.Builder().code(200).body("""{"text":"$a"}""").build()
        }
    }
    val voiceRefreshed = CopyOnWriteArrayList<Boolean>()
    private fun voiceList(r: RecordedRequest): MockResponse {
        voiceAsked.add(r.url.queryParameter("profile")); voiceRefreshed.add(r.url.queryParameter("refresh") == "1")
        val o = voiceModels ?: return MockResponse.Builder().code(404).build()
        return MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o.toString()).build()
    }
    @Volatile var sttAuth: String? = null
    private fun sttUpgrade(r: RecordedRequest): MockResponse {
        sttAuth = r.headers["Authorization"]
        if (r.headers["Authorization"] != "Bearer $token") return MockResponse.Builder().code(401).build()
        sttScript.failUpgrade?.let { return MockResponse.Builder().code(it).build() }
        var sc = sttScript
        return MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
            var n = 0
            val heard = java.io.ByteArrayOutputStream()
            override fun onMessage(webSocket: WebSocket, text: String) {
                val o = parseObject(text); val t = o?.str("type")
                if (t == "start") {
                    sttSocket = webSocket; sttFor?.let { sc = it(o.str("model")) }
                    sttAudio.add(heard); sttStarts.add(o)
                }
                sttFrames.add(t ?: "?")
                if (t == "start") {
                    sc.onStart?.let { webSocket.send(it) }; sc.then.forEach { webSocket.send(it) }
                    sc.closeWith?.let { webSocket.close(it, "bye") }
                }
                if (t == "stop" && !sc.holdDone) { webSocket.send(sc.done); webSocket.close(1000, "done") }
            }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                n++; synchronized(heard) { heard.write(bytes.toByteArray()) }; sttFrames.add("audio:${bytes.size}"); sc.script[n]?.let { webSocket.send(it) }
                if (n == sc.breakAt) webSocket.cancel()
            }
            // Hangs up when the phone does, as the server does; an open side makes stop() wait 5 s.
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        }).build()
    }

    /** Accept the next websocket upgrade. */
    fun acceptNext(times: Int = 1) = repeat(times) {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(Listener()).build())
    }

    fun rejectNext(code: Int = 401) = server.enqueue(MockResponse.Builder().code(code).build())

    fun session(id: String, name: String? = null, modified: String = "2026-12-01T09:00:00.000Z", count: Int = 2, first: String = "hello", status: String = "idle") {
        sessions.removeAll { it.str("id") == id }
        sessions.add(buildJsonObject { put("id", id); if (name != null) put("name", name); put("modified", modified); put("messageCount", count); put("firstMessage", first); put("status", status); put("running", false) })
    }

    fun fixture(name: String): List<JsonObject> =
        (dev.dickey.hearth.net.HJson.parseToJsonElement((File("../docs/fixtures/$name").takeIf { it.exists() } ?: File("docs/fixtures/$name")).readText()) as JsonArray).map { it as JsonObject }

    fun push(frame: JsonObject) { val s = sockets.lastOrNull() ?: return; s.send(frame.toString()) }
    fun pushEvent(sessionId: String, event: JsonObject) = repeat(maxOf(1, subscriptions[sessionId] ?: 1)) { push1(sessionId, event) }
    private fun push1(sessionId: String, event: JsonObject) = push(buildJsonObject { put("v", 1); put("type", "pi.event"); put("sessionId", sessionId); put("event", event) })
    /** The server asks for approval: pi.ui_request, then pending_ui with the full set. */
    fun requestApproval(sessionId: String, id: String, title: String, message: String, truncated: Boolean? = null, detailLength: Int? = null, extra: JsonObject? = null) {
        val req = buildJsonObject {
            put("type", "extension_ui_request"); put("id", id); put("method", "confirm"); put("title", title); put("message", message); put("timeout", 300000)
            if (truncated != null) put("truncated", truncated)   // a server from before the field sends neither
            if (detailLength != null) put("detailLength", detailLength)
            extra?.forEach { (k, v) -> put(k, v) }
        }
        synchronized(pendingUi) { pendingUi.getOrPut(sessionId) { ArrayList() }.add(req) }
        push(buildJsonObject { put("v", 1); put("type", "pi.ui_request"); put("sessionId", sessionId); put("request", req) })
        pushPending(sessionId, id, "added")
    }
    /** The request leaves without anyone answering (timeout, restart). */
    fun dropApproval(sessionId: String, id: String, reason: String = "timeout") {
        synchronized(pendingUi) { pendingUi[sessionId]?.removeAll { it.str("id") == id } }
        pushPending(sessionId, id, reason)
    }
    private fun pushPending(sessionId: String, id: String, reason: String) =
        push(buildJsonObject { put("v", 1); put("type", "pending_ui"); put("sessionId", sessionId); put("pending", JsonArray(pendingUi[sessionId].orEmpty().toList())); put("changedId", id); put("reason", reason) })

    fun closeAll(code: Int = 1012) { sockets.toList().forEach { it.close(code, "restart") }; sockets.clear() }

    fun requestsOfType(type: String) = received.filter { it.str("type") == type }

    private inner class Listener : WebSocketListener() {
        private val seq = AtomicInteger()
        override fun onOpen(webSocket: WebSocket, response: Response) { sockets.add(webSocket); connections.incrementAndGet() }

        private fun reply(ws: WebSocket, id: String?, data: JsonObject) =
            ws.send(buildJsonObject { put("v", 1); put("seq", seq.incrementAndGet()); put("type", "result"); put("id", id); put("ok", true); put("data", data) }.toString())

        private fun fail(ws: WebSocket, id: String?, code: String, msg: String) =
            ws.send(buildJsonObject { put("v", 1); put("seq", seq.incrementAndGet()); put("type", "result"); put("id", id); put("ok", false); put("error", buildJsonObject { put("code", code); put("message", msg) }) }.toString())

        override fun onMessage(webSocket: WebSocket, text: String) {
            val m = parseObject(text) ?: return
            received.add(m)
            val id = m.str("id")
            val sid = m.str("sessionId")
            when (m.str("type")) {
                "hello" -> webSocket.send(buildJsonObject {
                    put("v", 1); put("seq", seq.incrementAndGet()); put("id", id); put("type", "hello.ok"); put("daemonVersion", "0.26.0")
                    put("features", buildJsonObject { put("durableSessions", true); put("images", true) })
                    put("workspaces", buildJsonArray { add(JsonPrimitive("/workspace")) })
                    assistantDir?.let { put("assistantDir", it) }
                }.toString())
                "sessions.list" -> reply(webSocket, id, buildJsonObject { put("sessions", JsonArray(sessions.toList())) })
                "sessions.create" -> {
                    val s = buildJsonObject { put("id", "new-${sessions.size + 1}"); put("modified", "2026-12-02T10:00:00.000Z"); put("messageCount", 0); put("firstMessage", ""); put("status", "idle"); put("running", true) }
                    sessions.add(0, s); reply(webSocket, id, buildJsonObject { put("session", s) })
                }
                "sessions.rename" -> reply(webSocket, id, buildJsonObject { put("sessionId", sid); put("name", m.str("name")) })
                "sessions.detach" -> { attached.remove(sid); sid?.let { s0 -> synchronized(tracked) { if (tracked.remove(s0)) subscriptions.merge(s0, -1, Int::plus) } }; reply(webSocket, id, buildJsonObject { put("sessionId", sid) }) }
                "sessions.attach" -> if (sid in goneSessions) fail(webSocket, id, "not_found", "no such session") else {
                    // Like the daemon: a second attach drops the tracked subscription first, then the new one is made only after an async open, and only the last is tracked.
                    sid?.let { s0 -> synchronized(tracked) { if (tracked.remove(s0)) subscriptions.merge(s0, -1, Int::plus) } }
                    val finish: () -> Unit = {
                    sid?.let { attached.add(it); synchronized(tracked) { if (tracked.add(it)) subscriptions.merge(it, 1, Int::plus) } }
                    val all = synchronized(entries) { entries[sid].orEmpty().toList() }
                    val since = m.str("since")
                    val idx = if (since == null) -1 else all.indexOfFirst { it.str("id") == since }
                    val replaced = replaceHistory || (since != null && idx < 0)
                    val delta = if (replaced || since == null) all else all.drop(idx + 1)
                    reply(webSocket, id, buildJsonObject {
                        put("sessionId", sid); put("entries", JsonArray(delta)); put("leafId", all.lastOrNull()?.str("id")); put("status", if (sid != null && sid in busy) "streaming" else attachStatus)
                        put("replacedHistory", replaced); put("pendingUi", JsonArray(synchronized(pendingUi) { pendingUi[sid].orEmpty().toList() })); put("queue", attachQueue ?: queueOf(sid))
                    })
                    sid?.let { afterAttach?.invoke(it) }
                    }
                    Thread { Thread.sleep(attachDelayMs); finish() }.start()
                }
                "pi.command" -> if (strictAttach && sid !in attached) fail(webSocket, id, "bad_request", "sessions.attach first") else {
                    val cmd = m.obj("command")
                    if (cutOnClear && cmd?.str("type") == "clear_queue") { cutOnClear = false; webSocket.cancel(); return }
                    val answer: () -> Unit = { reply(webSocket, id, buildJsonObject { put("response", buildJsonObject { put("id", cmd?.str("id")); put("type", "response"); put("command", cmd?.str("type")); put("success", true)
                        if (cmd?.str("type") == "get_session_stats") put("data", buildJsonObject { put("contextUsage", contextUsage); statsExtra.forEach { (k, v) -> put(k, v) } })
                        if (cmd?.str("type") == "compact") compactData?.let { put("data", it) }
                        if (cmd?.str("type") == "get_entries") put("data", buildJsonObject { put("entries", JsonArray(synchronized(entries) { entries[sid].orEmpty().toList() })) })
                        if (cmd?.str("type") == "clear_queue") clearData?.let { put("data", it) }
                        if (cmd?.str("type") == "abort") abortData?.let { put("data", it) }
                    }) }) }
                    val wait = statsDelayMs
                    if (cmd?.str("type") == "get_session_stats" && wait > 0) Thread { Thread.sleep(wait); answer() }.start() else if (cmd?.str("type") == "abort" && abortDelayMs > 0) Thread { Thread.sleep(abortDelayMs); answer() }.start() else if (cmd?.str("type") == "prompt" && refusePrompts.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) { if (refuseDelayMs > 0) Thread { Thread.sleep(refuseDelayMs); fail(webSocket, id, "unavailable", "The server is busy. Try again.") }.start() else fail(webSocket, id, "unavailable", "The server is busy. Try again.") } else if (cmd?.str("type") == "prompt" && dropPrompts) Unit else if (cmd?.str("type") == "prompt" && !take(m)) fail(webSocket, id, "busy", "The assistant is still working. Say how this message joins.") else if (cmd?.str("type") == "prompt" && silentPrompts) Unit else if (cmd?.str("type") == "prompt" && promptDelayMs > 0) Thread { Thread.sleep(promptDelayMs); answer() }.start() else answer()
                }
                "pi.ui_response" -> {
                    val r = m.obj("response"); val rid = r?.str("id")
                    val known = synchronized(pendingUi) { pendingUi[sid]?.removeAll { it.str("id") == rid } == true }
                    if (!known) fail(webSocket, id, "not_found", "$rid was already answered")
                    else { answers[rid!!] = r.bool("confirmed") == true; reply(webSocket, id, buildJsonObject { put("accepted", true) }); pushPending(sid!!, rid, "answered") }
                }
                else -> fail(webSocket, id, "unsupported", "unknown type")
            }
        }
    }
}
