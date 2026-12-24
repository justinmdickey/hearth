package dev.dickey.hearth.voice

import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.VoiceException
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A finished recording to a provider's [model], through the server, which keeps the address and the key (PROTOCOL.md "Speech to text models"). */
class ServerStt(http: OkHttpClient, private val profile: String, private val model: String, private val server: suspend () -> ServerConfig?, private val onUnknown: suspend () -> Unit = {}) : SpeechToText {
    private val http = http.newBuilder().callTimeout(WAIT_S, TimeUnit.SECONDS).build()
    override suspend fun transcribe(wav: ByteArray): String = send(wav.toRequestBody(WAV))
    override suspend fun transcribe(clip: Clip): String = send(clip.body())

    private suspend fun send(audio: RequestBody): String {
        val cfg = server() ?: throw VoiceException("No server set")
        val url = try { cfg.address.trimEnd('/').toHttpUrl() } catch (_: IllegalArgumentException) { throw VoiceException("Bad server address") }
            .newBuilder().addPathSegments("api/voice/transcriptions").addQueryParameter("profile", profile).build()
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("model", model).addFormDataPart("response_format", "json").addFormDataPart("file", "speech.wav", audio).build()
        try {
            return withContext(Dispatchers.IO) {
                try {
                    http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}").post(body).build()).execute().use { r ->
                        val o = parseObject(r.body.string())
                        if (!r.isSuccessful) throw VoiceException(o?.str("message")?.trim()?.takeIf { it.isNotEmpty() } ?: if (r.code == 401) "The server refused the token" else "Couldn't transcribe", r.code, o?.str("reason"))
                        o?.str("text")?.trim() ?: throw VoiceException("Couldn't transcribe", r.code)
                    }
                } catch (e: IOException) { throw VoiceException("Can't reach the speech service") }
            }
        } catch (e: VoiceException) { if (e.code in GONE) onUnknown(); throw e }
    }

    companion object {
        /** The server gives the provider 90 seconds. */
        const val WAIT_S = 100L
        /** Ten minutes, less a little: the server counts too. */
        const val MAX_BYTES = 16_000 * 2 * 598
        private val GONE = setOf("unknown_model", "model_is_live", "model_not_allowed")
    }
}

/** A finished recording to a model that listens live: it is told at [SPEED] times the pace of speech. */
class SocketStt(private val connector: SttConnector) : SpeechToText {
    override suspend fun transcribe(wav: ByteArray): String = transcribe(MemoryClip().also { it.write(wav.copyOfRange(minOf(44, wav.size), wav.size), (wav.size - 44).coerceAtLeast(0)) })
    override suspend fun transcribe(clip: Clip): String = coroutineScope {
        val link = connector.open()
        try {
            var st = DictState()
            val talk = launch(Dispatchers.IO) {
                val pieces = ArrayList<ByteArray>(); clip.read { b, n -> pieces += b.copyOf(n) }
                for (p in pieces) { link.audio(p, p.size); delay(100L * p.size / BYTES_100MS / SPEED) }
                link.stop()
            }
            val ended = withTimeoutOrNull(ServerStt.WAIT_S * 1000 + clip.size / 32L / SPEED) { link.events.takeWhile { e -> st = DictReducer.apply(st, e); !st.done }.collect {} }
            talk.cancel()
            // Half of what was said is not its text: the recording stays.
            if (ended == null) throw VoiceException(Dictation.NO_ANSWER)
            st.error?.let { throw VoiceException(it) }
            st.settled
        } finally { link.close() }
    }
    private companion object { const val SPEED = 8; const val BYTES_100MS = 3_200 }
}

/** Whatever this chat dictates with, asked anew for each recording. */
class ChosenStt(private val pick: suspend () -> SpeechToText) : SpeechToText {
    override suspend fun transcribe(wav: ByteArray) = pick().transcribe(wav)
    override suspend fun transcribe(clip: Clip) = pick().transcribe(clip)
}
