package dev.dickey.hearth.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.net.parseObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.resume

/** The seams live chat is built on, so tests run it with fakes and never with a real mic, server or speaker. */
interface MicInput {
    /** Records until [stopWhen] says stop or the coroutine is cancelled. Returns WAV bytes, or null if nothing was recorded. */
    suspend fun record(onLevel: (Float) -> Unit, stopWhen: (level: Float, nowMs: Long, startMs: Long) -> Boolean): ByteArray?

    /** Streams 16 kHz mono PCM16 chunks as they are heard, until the coroutine is cancelled (dictation). */
    suspend fun stream(onPcm: (ByteArray, Int) -> Unit, onLevel: (Float) -> Unit) {}
}

interface SpeechToText {
    suspend fun transcribe(wav: ByteArray): String
    suspend fun transcribe(clip: Clip): String = transcribe(clip.wav())
}

interface SpeechOut {
    /** Speaks and returns when done. Cancelling the coroutine stops it at once (barge-in). */
    suspend fun speak(text: String)
    /** Same, and says how far along it is (0..1) as each piece starts, so the screen can brighten what has been said. */
    suspend fun speak(text: String, onProgress: (Float) -> Unit) = speak(text)
}

class Recorder : MicInput {
    @SuppressLint("MissingPermission")
    override suspend fun stream(onPcm: (ByteArray, Int) -> Unit, onLevel: (Float) -> Unit): Unit = withContext(Dispatchers.IO) {
        val rate = 16_000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw IllegalStateException("No microphone")
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate))
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); throw IllegalStateException("No microphone") }
        val buf = ByteArray(rate / 10 * 2)          // 100 ms
        try {
            rec.startRecording()
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) break
                onPcm(buf, n); onLevel(VoiceLogic.level(buf, n))
            }
        } finally { runCatching { rec.stop() }; rec.release() }
    }

    /** 16 kHz mono from the "communication" source, which asks the phone to cancel echo of its own speaker. */
    @SuppressLint("MissingPermission")
    override suspend fun record(onLevel: (Float) -> Unit, stopWhen: (Float, Long, Long) -> Boolean): ByteArray? = withContext(Dispatchers.IO) {
        val rate = 16_000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return@withContext null
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 2))
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return@withContext null }
        val aec = if (AcousticEchoCanceler.isAvailable()) runCatching { AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true } }.getOrNull() else null
        val out = ByteArrayOutputStream(); val buf = ByteArray(rate / 5)
        val start = System.currentTimeMillis()
        try {
            rec.startRecording()
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) break
                out.write(buf, 0, n)
                val lv = VoiceLogic.level(buf, n)
                onLevel(lv)
                if (stopWhen(lv, System.currentTimeMillis(), start)) break
            }
        } finally { runCatching { rec.stop() }; aec?.release(); rec.release() }
        if (out.size() < rate / 2) null else VoiceLogic.wav(out.toByteArray(), rate)
    }
}

/** POST to an OpenAI-compatible /v1/audio/transcriptions. Throws with a one-line reason. */
class RemoteStt(private val http: OkHttpClient, private val config: suspend () -> SttConfig) : SpeechToText {
    private val patient = http.newBuilder().callTimeout(ServerStt.WAIT_S, java.util.concurrent.TimeUnit.SECONDS).build()
    override suspend fun transcribe(wav: ByteArray): String = send(wav.toRequestBody(WAV))
    override suspend fun transcribe(clip: Clip): String = send(clip.body())
    private suspend fun send(audio: okhttp3.RequestBody): String = withContext(Dispatchers.IO) {
        val cfg = config()
        val url = VoiceLogic.endpoint(cfg.address, "audio/transcriptions") ?: throw IllegalStateException("Speech to text isn't set up")
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", cfg.model).addFormDataPart("response_format", "json")
            .addFormDataPart("file", "speech.wav", audio).build()
        val req = Request.Builder().url(url).post(body).apply { if (cfg.apiKey.isNotBlank()) header("Authorization", "Bearer ${cfg.apiKey}") }.build()
        patient.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException(if (r.code == 401 || r.code == 403) "The speech key was refused" else "Couldn't transcribe")
            ((parseObject(r.body.string())?.get("text")) as? JsonPrimitive)?.content?.trim().orEmpty()
        }
    }
}

/** POST to an OpenAI-compatible /v1/audio/speech, then play the audio. Sentences are fetched one ahead of the one playing. */
class RemoteSpeech(
    private val http: OkHttpClient, private val dir: File, private val config: suspend () -> TtsConfig,
    private val play: suspend (ByteArray, File) -> Unit = { bytes, dir -> MediaPlay.play(bytes, dir) },
) : SpeechOut {
    suspend fun fetch(piece: String, cfg: TtsConfig): ByteArray = withContext(Dispatchers.IO) {
        val url = VoiceLogic.endpoint(cfg.address, "audio/speech") ?: throw IllegalStateException("Text to speech isn't set up")
        val json = buildJsonObject { put("model", cfg.model); put("input", piece); put("voice", cfg.voice); put("response_format", "mp3") }
        val req = Request.Builder().url(url).post(json.toString().toRequestBody("application/json".toMediaType()))
            .apply { if (cfg.apiKey.isNotBlank()) header("Authorization", "Bearer ${cfg.apiKey}") }.build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException(if (r.code == 401 || r.code == 403) "The voice key was refused" else "Couldn't speak")
            r.body.bytes()
        }
    }

    override suspend fun speak(text: String) = speak(text) { }

    override suspend fun speak(text: String, onProgress: (Float) -> Unit) {
        val cfg = config()
        val pieces = VoiceLogic.chunks(VoiceLogic.speakable(text))
        if (pieces.isEmpty()) return
        val total = pieces.sumOf { it.length + 1 }.toFloat()
        var before = 0
        kotlinx.coroutines.coroutineScope {
            var next = async { fetch(pieces[0], cfg) }
            for (i in pieces.indices) {
                val audio = next.await()
                if (i + 1 < pieces.size) next = async { fetch(pieces[i + 1], cfg) }
                before += pieces[i].length + 1
                onProgress(before / total)
                play(audio, dir)
            }
        }
    }
}

object MediaPlay {
    /** Plays one clip; returns when it ends. Cancelling the coroutine stops and releases the player. */
    suspend fun play(bytes: ByteArray, dir: File) {
        val f = File.createTempFile("say", ".mp3", dir).also { it.writeBytes(bytes) }
        val mp = MediaPlayer()
        try {
            suspendCancellableCoroutine { cont ->
                mp.setDataSource(f.path)
                mp.setOnCompletionListener { if (cont.isActive) cont.resume(Unit) }
                mp.setOnErrorListener { _, _, _ -> if (cont.isActive) cont.resume(Unit); true }
                mp.setOnPreparedListener { it.start() }
                mp.prepareAsync()
                cont.invokeOnCancellation { runCatching { mp.stop() } }
            }
        } finally { runCatching { mp.release() }; f.delete() }
    }
}
