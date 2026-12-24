package dev.dickey.hearth.voice

import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

/** What the server's live speech-to-text says (WS /api/voice/stt, docs/backend/PROTOCOL.md, "Live speech-to-text"). */
sealed interface SttEvent {
    /** The whole unsettled hypothesis for the current segment: replaces the last one. */
    data class Partial(val text: String) : SttEvent
    /** A settled segment: appended. */
    data class Final(val text: String) : SttEvent
    /** After stop: the full settled transcript. */
    data class Done(val text: String) : SttEvent
    /** [fallback]: the live model is down; the server keeps the audio and transcribes it in one go on stop. Keep streaming. */
    data class Error(val message: String, val fallback: Boolean, val code: String? = null) : SttEvent
    /** How the words will come now: the chosen model is still connecting, words are live, or they come after the person stops. */
    data class Phase(val phase: DictPhase) : SttEvent
    /** The recording ended by itself; what was said is on its way. [line] says why. */
    data class Ended(val line: String) : SttEvent
    /** The socket ended (after done, or a failure). */
    data object Closed : SttEvent
}

enum class DictPhase { Live, Connecting, AfterStop, Working }

interface SttLink {
    val events: kotlinx.coroutines.flow.Flow<SttEvent>
    /** 16 kHz mono PCM16 little-endian. */
    fun audio(pcm: ByteArray, len: Int = pcm.size)
    fun stop()
    fun close()
    /** Close, and what was recorded is not wanted. */
    fun cancel() = close()
    /** How long the words may take after [stop]; null: as long as the dictation always waits. */
    val waitMs: Long? get() = null
}

interface SttConnector { suspend fun open(): SttLink }

/** Live STT over the agent server's own socket and token. [model]: a live model of the server's list; null = the server chooses. */
class WsSttConnector(private val http: OkHttpClient, private val model: String? = null, private val server: suspend () -> ServerConfig?) : SttConnector {
    override suspend fun open(): SttLink {
        val cfg = server() ?: throw IllegalStateException("No server set")
        val url = cfg.address.trimEnd('/') + "/api/voice/stt"
        val events = Channel<SttEvent>(Channel.UNLIMITED)
        val ws = http.newWebSocket(Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}").build(), object : WebSocketListener() {
            @Volatile private var opened = false
            override fun onOpen(webSocket: WebSocket, response: Response) { opened = true }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val o = parseObject(text) ?: return
                when (o.str("type")) {
                    "ready" -> events.trySend(SttEvent.Phase(DictPhase.Live))
                    "partial" -> events.trySend(SttEvent.Partial(o.str("text").orEmpty()))
                    "final" -> events.trySend(SttEvent.Final(o.str("text").orEmpty()))
                    "done" -> events.trySend(SttEvent.Done(o.str("text").orEmpty()))
                    "error" -> events.trySend(SttEvent.Error(SttModelLogic.errorLine(o.str("code"), o.str("message")), o.bool("fallback") == true, o.str("code")))
                }
            }
            // The server is done talking. OkHttp reports only this until the app closes its side too.
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { events.trySend(SttEvent.Closed); events.close(); webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { events.trySend(SttEvent.Closed); events.close() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val refused = response?.code == 401 || response?.code == 403
                // Lost in the middle: that is not "can't reach", and what was heard stays.
                if (!opened) events.trySend(SttEvent.Error(if (refused) "The server refused the token" else "Can't reach the speech service", false))
                events.trySend(SttEvent.Closed); events.close()
            }
        })
        ws.send(buildJsonObject { put("type", "start"); put("sample_rate", 16000); model?.let { put("model", it) } }.toString())          // queued first: audio sent before the socket is open must come after it
        return object : SttLink {
            override val events = events.receiveAsFlow()
            override fun audio(pcm: ByteArray, len: Int) { ws.send(pcm.toByteString(0, len)) }
            override fun stop() { ws.send("""{"type":"stop"}""") }
            override fun close() { ws.close(1000, "bye") }
        }
    }
}

/**
 * Records everything and has [stt] write it down in one go when [SttLink.stop] is called. The recording is let go only when its text has
 * come; one that could not be sent stays in [clip]. After [maxBytes] the recording ends by itself and is sent.
 */
class BatchSttConnector(
    private val scope: CoroutineScope, private val stt: SpeechToText, private val maxBytes: Int = Int.MAX_VALUE, private val clip: () -> Clip = { MemoryClip() },
) : SttConnector {
    override suspend fun open(): SttLink {
        val events = Channel<SttEvent>(Channel.UNLIMITED)
        val rec = clip()
        return object : SttLink {
            private var stopped = false
            override val events = events.receiveAsFlow()
            override val waitMs = ServerStt.WAIT_S * 1000 + 5_000
            @Synchronized override fun audio(chunk: ByteArray, len: Int) {
                if (stopped) return
                // On the microphone's thread: the phone may have no room left.
                try { rec.write(chunk, len) } catch (_: java.io.IOException) { full(); return }
                if (rec.size >= maxBytes) { events.trySend(SttEvent.Ended(LIMIT)); stop() }
            }
            /** It ends here. What was recorded so far is written down like any other; with nothing recorded there is only the reason. */
            private fun full() {
                if (rec.size > 0) { events.trySend(SttEvent.Ended(FULL)); stop(); return }
                stopped = true; rec.sent()
                events.trySend(SttEvent.Error(NO_ROOM, false)); events.trySend(SttEvent.Closed); events.close()
            }
            @Synchronized override fun stop() {
                if (stopped) return
                stopped = true
                scope.launch {
                    try {
                        val text = stt.transcribe(rec)
                        rec.sent()
                        events.trySend(SttEvent.Final(text)); events.trySend(SttEvent.Done(text))
                    } catch (e: Exception) {
                        val line = if (e is kotlinx.coroutines.CancellationException || e is java.io.IOException) "Can't reach the speech service" else e.message ?: "Couldn't transcribe"
                        rec.failed(line)
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        events.trySend(SttEvent.Error(line, false))
                    }
                    events.trySend(SttEvent.Closed); events.close()
                }
            }
            // Ended without a stop (the microphone failed): what was recorded is still worth its text.
            @Synchronized override fun close() { if (!stopped) { stopped = true; rec.failed("Couldn't transcribe") }; events.close() }
            @Synchronized override fun cancel() { if (!stopped) { stopped = true; rec.sent() }; events.close() }
        }
    }
    companion object {
        const val LIMIT = "A recording can be 10 minutes long. It ended there."
        const val FULL = "Your phone is out of storage. The recording ended there."
        const val NO_ROOM = "Your phone is out of storage."
    }
}

/** The words so far: settled segments plus the one hypothesis still changing (drawn grey). */
data class DictState(val settled: String = "", val partial: String = "", val fallback: Boolean = false, val done: Boolean = false, val error: String? = null, val phase: DictPhase = DictPhase.Live,
    /** Something to say beside the words ("Recording stops at 10 minutes"). */ val note: String? = null) {
    val spoken get() = joinWords(settled, partial)
}

fun joinWords(a: String, b: String): String = if (a.isBlank()) b.trim() else if (b.isBlank()) a.trim() else a.trim() + " " + b.trim()

object DictReducer {
    const val DROPPED = "The connection dropped. What was heard so far is kept."
    const val DROPPED_EMPTY = "The connection dropped. Try again."
    /** After these the server still sends its `done`; the others end the dictation themselves. */
    private val DONE_FOLLOWS = setOf("model_unavailable", "model_dropped")

    fun apply(s: DictState, e: SttEvent): DictState = when (e) {
        is SttEvent.Phase -> s.copy(phase = e.phase)
        is SttEvent.Ended -> s.copy(note = e.line, phase = DictPhase.Working)
        is SttEvent.Partial -> if (s.fallback) s else s.copy(partial = e.text.trim(), phase = DictPhase.Live)
        is SttEvent.Final -> s.copy(settled = joinWords(s.settled, e.text), partial = "", phase = if (s.fallback) s.phase else DictPhase.Live)
        is SttEvent.Done -> s.copy(settled = e.text.trim().ifEmpty { joinWords(s.settled, s.partial) }, partial = "", done = true)
        // The words on screen stay: with [SttEvent.Error.fallback] until the server's own version of them comes, else for good.
        is SttEvent.Error -> if (e.fallback) s.copy(fallback = true, phase = DictPhase.AfterStop)
            else s.copy(error = e.message, done = e.code !in DONE_FOLLOWS, settled = joinWords(s.settled, s.partial), partial = "")
        SttEvent.Closed -> joinWords(s.settled, s.partial).let { t -> s.copy(done = true, settled = t, partial = "", error = s.error ?: if (s.done) null else if (t.isEmpty()) DROPPED_EMPTY else DROPPED) }
    }
}

data class DictationUi(val active: Boolean = false, val state: DictState = DictState(), val level: Float = 0f)

/**
 * Inline dictation: mic frames go to the server as they are heard, the words come back into [ui]. It never sends a message.
 * [stop] ends the recording and waits for the server's last words; [cancel] throws them away.
 */
class Dictation(
    private val scope: CoroutineScope,
    private val mic: MicInput,
    private val connector: SttConnector,
    private val doneWaitMs: Long = 10_000,
    /** How long the server's `done` may take after it said the model failed. */
    private val endWaitMs: Long = 3_000,
) {
    /** One recording. The jobs belong to it, so a late one never touches the next recording. */
    private class Run {
        @Volatile var link: SttLink? = null
        @Volatile var mic: Job? = null
        @Volatile var events: Job? = null
        @Volatile var stopAsked = false
        val opened = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
    }

    private val _ui = MutableStateFlow(DictationUi())
    val ui: StateFlow<DictationUi> = _ui.asStateFlow()
    @Volatile private var run: Run? = null

    val active get() = _ui.value.active

    fun start() {
        if (_ui.value.active) return
        val r = Run(); run = r
        _ui.value = DictationUi(active = true)
        scope.launch {
            val l = try { connector.open() } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (run === r) fail(r, "Can't reach the speech service"); r.opened.complete(Unit); return@launch
            }
            if (run !== r) { l.close(); r.opened.complete(Unit); return@launch }
            r.link = l
            r.events = scope.launch { listen(r, l) }
            // Stopped before the socket was there: nothing is recorded, the socket only says goodbye.
            if (!r.stopAsked) r.mic = scope.launch {
                try { mic.stream({ pcm, n -> l.audio(pcm, n) }, { lv -> if (run === r) _ui.update { it.copy(level = lv) } }) }
                catch (e: Exception) { if (e is CancellationException) throw e; if (run === r) fail(r, "Couldn't hear you") }
            }
            r.opened.complete(Unit)
            if (run !== r) { r.mic?.cancel(); r.events?.cancel(); l.close() }
            // It ended before the mic was even open.
            else if (r.finished.isCompleted) r.mic?.cancel()
        }
    }

    private suspend fun listen(r: Run, l: SttLink) {
        l.events.collect { e ->
            if (run !== r) return@collect
            _ui.update { it.copy(state = DictReducer.apply(it.state, e)) }
            if (e is SttEvent.Ended) { r.mic?.cancel(); _ui.update { it.copy(level = 0f) } }
            val s = _ui.value.state
            if (s.done) end(r)
            else if (s.error != null && r.mic?.isCancelled != true) {
                // The model failed; its last words and `done` are on the way. Nothing more is recorded.
                r.mic?.cancel(); _ui.update { it.copy(level = 0f) }
                scope.launch { delay(endWaitMs); if (run === r && !_ui.value.state.done) { _ui.update { it.copy(state = it.state.copy(done = true)) }; end(r) } }
            }
        }
        r.finished.complete(Unit)
    }

    private fun end(r: Run) { r.mic?.cancel(); _ui.update { it.copy(active = false, level = 0f) }; r.finished.complete(Unit) }
    private fun fail(r: Run, line: String) {
        _ui.update { it.copy(active = false, level = 0f, state = it.state.copy(settled = it.state.spoken, partial = "", error = line, done = true)) }
        r.finished.complete(Unit)
    }

    /** Stop listening and wait for the last words. Returns the final state. */
    suspend fun stop(): DictState {
        val r = run ?: return _ui.value.state
        r.stopAsked = true
        withTimeoutOrNull(OPEN_WAIT_MS) { r.opened.await() }
        // The last sound the mic took goes out before the server is told to stop.
        r.mic?.let { it.cancel(); withTimeoutOrNull(MIC_WAIT_MS) { it.join() } }
        _ui.update { it.copy(level = 0f) }
        val before = _ui.value.state
        if (!before.done && before.error == null) r.link?.stop()
        val ended = withTimeoutOrNull(maxOf(doneWaitMs, r.link?.waitMs ?: 0L)) { r.finished.await() } != null
        r.events?.cancel(); r.link?.close(); run = null
        val s = _ui.value.state.let { it.copy(settled = it.spoken, partial = "", error = it.error ?: if (ended) null else if (it.spoken.isEmpty()) NO_ANSWER else NO_LAST) }
        _ui.value = DictationUi(active = false, state = s)
        return s
    }

    fun cancel() { val r = run; run = null; r?.mic?.cancel(); r?.events?.cancel(); r?.link?.cancel(); _ui.value = DictationUi() }

    companion object {
        const val NO_LAST = "The last words didn't arrive. What was heard so far is kept."
        const val NO_ANSWER = "The speech service didn't answer. Try again."
        private const val OPEN_WAIT_MS = 10_000L
        private const val MIC_WAIT_MS = 1_000L
    }
}
