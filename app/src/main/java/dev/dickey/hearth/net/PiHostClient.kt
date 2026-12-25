package dev.dickey.hearth.net

import dev.dickey.hearth.model.HelloInfo
import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** A frame from the daemon. `raw` is the whole envelope. */
data class Frame(val type: String, val id: String?, val sessionId: String?, val raw: JsonObject)

sealed interface LinkState {
    data object Idle : LinkState
    data object Connecting : LinkState
    data object Connected : LinkState
    data class Reconnecting(val attempt: Int) : LinkState
    /** 401/403: the token is wrong. We stop retrying. */
    data object Refused : LinkState
    /** The server speaks another protocol version, or is not a Hearth server. */
    data class Incompatible(val reason: String) : LinkState
}

class ProtocolException(val code: String, message: String) : Exception(message)
class LinkClosedException : Exception("The connection closed")

/**
 * One WebSocket to pi-host with automatic reconnect. It owns the envelope (v, seq, id) and request/result matching.
 * It knows nothing about sessions: see [dev.dickey.hearth.data.SessionsRepository].
 */
class PiHostClient(
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    private val backoff: Backoff = Backoff(),
    private val clientVersion: String = "1.2.0",
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val _state = MutableStateFlow<LinkState>(LinkState.Idle)
    val state: StateFlow<LinkState> = _state.asStateFlow()
    private val _hello = MutableStateFlow<HelloInfo?>(null)
    val hello: StateFlow<HelloInfo?> = _hello.asStateFlow()

    private val _frames = MutableSharedFlow<Frame>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.SUSPEND)
    /**
     * Everything the socket thread reads waits here, in order, until the readers have taken it. The socket thread cannot wait,
     * and a frame dropped because a reader was busy is a hole in an answer: so nothing is dropped, however far behind a reader is.
     */
    private val inbox = kotlinx.coroutines.channels.Channel<Frame>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    /** Pushes (pi.event, sessions.status, sessions.changed, …). Results are consumed by [request]. */
    val frames: SharedFlow<Frame> = _frames.asSharedFlow()
    /** Emits once per successful (re)connection, after hello. Session code re-attaches on it. */
    private val _connected = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    val connected: SharedFlow<Int> = _connected.asSharedFlow()

    @Volatile var lastError: Throwable? = null
        private set
    @Volatile private var config: ServerConfig? = null
    /** The address of the server this client connects to (also while the link is down); null before the first connect. */
    val address: String? get() = config?.address
    private var job: Job? = null
    @Volatile private var socket: WebSocket? = null
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Frame>>()
    private val ids = AtomicInteger()
    private val seq = AtomicInteger()
    @Volatile private var generation = 0

    init { scope.launch { for (f in inbox) _frames.emit(f) } }

    /** Start (or restart with new settings) and keep the link up until [disconnect]. */
    fun connect(config: ServerConfig) {
        if (job?.isActive == true && this.config == config) return
        disconnect()
        this.config = config
        backoff.reset()
        val gen = ++generation
        job = scope.launch { loop(config, gen) }
    }

    /** Try again now: drop the link and connect with the same settings (the offline bar's button). */
    fun reconnectNow() { val c = config ?: return; disconnect(); connect(c) }

    fun disconnect() {
        generation++
        job?.cancel(); job = null
        socket?.close(1000, "bye"); socket = null
        failPending(LinkClosedException())
        _state.value = LinkState.Idle
        _hello.value = null
    }

    val isConnected get() = _state.value == LinkState.Connected

    private suspend fun loop(config: ServerConfig, gen: Int) {
        var connectedCount = 0
        while (gen == generation) {
            _state.value = if (backoff.attempts == 0) LinkState.Connecting else LinkState.Reconnecting(backoff.attempts)
            val end = runOnce(config, gen) { connectedCount++; _connected.tryEmit(connectedCount) }
            if (gen != generation) return
            when (end) {
                is End.Fatal -> { _state.value = end.state; return }
                is End.Retry -> { _state.value = LinkState.Reconnecting(backoff.attempts.coerceAtLeast(1)); nap(backoff.next()) }
            }
        }
    }

    /** Wait before the next try, unless [networkBack] says there is no reason to. */
    private suspend fun nap(ms: Long) {
        while (wake.tryReceive().isSuccess) Unit
        kotlinx.coroutines.coroutineScope {
            val timer = launch { sleep(ms) }
            val waker = launch { wake.receive() }
            kotlinx.coroutines.selects.select<Unit> { timer.onJoin {}; waker.onJoin {} }
            timer.cancel(); waker.cancel()
        }
    }

    /**
     * The phone has a network again. A link that is waiting out its backoff (up to 30 s) tries now instead:
     * coming out of a tunnel should not leave the chat offline for half a minute.
     */
    fun networkBack() {
        if (_state.value !is LinkState.Reconnecting) return
        backoff.reset()
        wake.trySend(Unit)
    }

    private sealed interface End {
        data class Fatal(val state: LinkState) : End
        data object Retry : End
    }

    private suspend fun runOnce(config: ServerConfig, gen: Int, onReady: () -> Unit): End = suspendCancellableCoroutine { cont ->
        seq.set(0)
        val request = Request.Builder().url(ServerUrl.wsUrl(config.address)).header("Authorization", "Bearer ${config.token}").build()
        var opened = false
        val ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened = true
                send(webSocket, "hello-id", "hello") {
                    put("clientVersion", clientVersion)
                    put("capabilities", buildJsonObject {
                        put("protocolVersions", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive(1)) })
                        put("reducedData", false)
                        put("wantsThinkingDeltas", false)
                        // What this app can draw beyond the first ui block (formulas, drawings, lanes, marks, timers): a server may only send those to an app that says so.
                        put("features", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive(dev.dickey.hearth.feature.chat.UiTrim.FEATURE)) })
                    })
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val o = parseObject(text) ?: return
                val type = o.str("type") ?: return
                val frame = Frame(type, o.str("id"), o.str("sessionId"), o)
                when (type) {
                    "hello.ok" -> if (gen == generation) {
                        _hello.value = HelloInfo(
                            daemonVersion = o.str("daemonVersion").orEmpty(),
                            durableSessions = o.obj("features")?.bool("durableSessions") == true,
                            images = o.obj("features")?.bool("images") != false,
                            workspaces = o.arr("workspaces")?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList(),
                            assistantDir = o.str("assistantDir"),
                        )
                        backoff.reset()
                        _state.value = LinkState.Connected
                        onReady()
                    }
                    "result" -> frame.id?.let { pending.remove(it)?.complete(frame) }
                    else -> if (gen == generation) inbox.trySend(frame)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // An old link that closes late must not fail what was asked on the new one.
                if (gen == generation) failPending(LinkClosedException())
                if (cont.isActive) cont.resume(endFor(code, reason))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (gen == generation) { failPending(LinkClosedException()); lastError = t }
                val http = response?.code
                val end = when {
                    http == 401 || http == 403 -> End.Fatal(LinkState.Refused)
                    http != null && http != 101 && !opened && http in 400..499 -> End.Fatal(LinkState.Incompatible("That address isn't a Hearth server."))
                    else -> End.Retry
                }
                if (cont.isActive) cont.resume(end)
            }
        })
        socket = ws
        cont.invokeOnCancellation { ws.cancel() }
    }

    private fun endFor(code: Int, reason: String): End = when (code) {
        4401, 4403 -> End.Fatal(LinkState.Refused)
        4426 -> End.Fatal(LinkState.Incompatible("This server needs a newer Hearth."))
        else -> End.Retry
    }

    private fun failPending(e: Throwable) {
        // The socket thread may remove and complete the same entry while we drain (a result landing at the
        // same moment as a disconnect). Iterate and remove conditionally: both are safe against that race,
        // and whoever gets the entry first completes it exactly once.
        pending.forEach { (id, d) -> if (pending.remove(id, d)) d.completeExceptionally(e) }
    }

    private fun send(ws: WebSocket, id: String, type: String, sessionId: String? = null, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): Boolean {
        val body = buildJsonObject {
            put("v", 1); put("seq", seq.incrementAndGet()); put("id", id); put("type", type)
            if (sessionId != null) put("sessionId", sessionId)
            build()
        }
        return ws.send(body.toString())
    }

    /** Send a request and wait for its `result`. Throws [ProtocolException] for `ok:false`, [LinkClosedException] when the link drops. */
    /** Attach and detach for one session run one at a time: two attaches in flight at once made the daemon subscribe twice. A second attach is a resync on the server, so no detach first. */
    private val attachLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    suspend fun request(type: String, sessionId: String? = null, timeoutMs: Long = 20_000, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject {
        if (sessionId == null || (type != "sessions.attach" && type != "sessions.detach")) return rawRequest(type, sessionId, timeoutMs, build)
        return attachLocks.getOrPut(sessionId) { kotlinx.coroutines.sync.Mutex() }.withLock { rawRequest(type, sessionId, timeoutMs, build) }
    }

    /**
     * Detach [sessionId] unless [keep] says a screen holds it. The question is asked under the session's attach lock, so a chat
     * opened a moment ago (its attach waiting on this same lock, or just answered) is never detached underneath itself.
     */
    suspend fun detachUnless(sessionId: String, keep: () -> Boolean): Boolean =
        attachLocks.getOrPut(sessionId) { kotlinx.coroutines.sync.Mutex() }.withLock { if (keep()) false else { rawRequest("sessions.detach", sessionId); true } }

    private suspend fun rawRequest(type: String, sessionId: String? = null, timeoutMs: Long = 20_000, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject {
        val ws = socket ?: throw LinkClosedException()
        if (_state.value != LinkState.Connected) throw LinkClosedException()
        val id = "r${ids.incrementAndGet()}"
        val d = CompletableDeferred<Frame>()
        pending[id] = d
        if (!send(ws, id, type, sessionId, build)) { pending.remove(id); throw LinkClosedException() }
        val frame = try { withTimeout(timeoutMs) { d.await() } } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            pending.remove(id); throw ProtocolException("timeout", "The server didn't answer")
        }
        val o = frame.raw
        if (o.bool("ok") != true) {
            val err = o.obj("error")
            throw ProtocolException(err?.str("code") ?: "internal", err?.str("message") ?: "Request failed")
        }
        return o.obj("data") ?: JsonObject(emptyMap())
    }
}
