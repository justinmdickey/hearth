package dev.dickey.hearth.voice

import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import java.io.IOException

/** What is typed or chosen for one speech address. */
data class EndpointDraft(val address: String, val key: String, val model: String, val voice: String? = null)

/** What came of Connect. [found] and [voices]: what the address offers, null when it does not say. */
sealed interface Connected {
    val found: FoundModels?
    /** It works, with [draft] (a model may have been picked for the person). */
    data class Works(val draft: EndpointDraft, override val found: FoundModels?, val voices: List<String>?) : Connected
    /** It is there, and has more than one model: the person chooses. */
    data class Choose(override val found: FoundModels) : Connected
    data class Failed(val line: String, override val found: FoundModels? = null, val voices: List<String>? = null, /** It answered, so a name may have to be typed. */ val reached: Boolean = false) : Connected
}

/** Tries an endpoint with what is typed. */
object EndpointCheck {
    const val STT_MODEL = "whisper-1"
    const val TTS_MODEL = "tts-1"
    const val VOICE = "alloy"

    /** The key to send to [address]: the typed one, else the saved one, which goes to no other address than its own. */
    fun key(address: String, typed: String, saved: EndpointDraft): String = typed.ifBlank { if (address.trim() == saved.address) saved.key else "" }

    /** Asks for the models, settles on one, and tries it. */
    suspend fun connect(http: OkHttpClient, d: EndpointDraft, kind: SpeechKind): Connected {
        var found: FoundModels? = null; var voices: List<String>? = null; var reached = false
        val line = guard {
            if (VoiceLogic.endpoint(d.address) == null) return@guard "Enter an address."
            found = EndpointModels.models(http, d.address, d.key, kind); reached = true
            val model = found.let { f -> when { f == null -> d.model.ifBlank { if (kind == SpeechKind.ToText) STT_MODEL else TTS_MODEL }; d.model in f.all -> d.model; else -> f.only ?: return Connected.Choose(f) } }
            var tried = d.copy(model = model)
            if (kind == SpeechKind.ToSpeech) {
                voices = EndpointModels.voices(http, d.address, d.key, model)
                val v = d.voice.orEmpty()
                tried = tried.copy(voice = voices?.let { l -> if (v in l) v else l.first() } ?: v.ifBlank { VOICE })
            }
            (if (kind == SpeechKind.ToText) stt(http, SttConfig(tried.address, tried.model, tried.key)) else tts(http, TtsConfig(tried.address, tried.model, tried.voice.orEmpty(), tried.key)))
                ?: return Connected.Works(tried, found, voices)
        }
        return Connected.Failed(line ?: "Couldn't connect.", found, voices, reached)
    }

    /** What a saved address offers now. A failure's message is a line to show. */
    suspend fun offers(http: OkHttpClient, d: EndpointDraft, kind: SpeechKind): Result<Pair<FoundModels?, List<String>?>> {
        var got: Pair<FoundModels?, List<String>?>? = null
        val line = guard { got = EndpointModels.models(http, d.address, d.key, kind) to (if (kind == SpeechKind.ToSpeech) EndpointModels.voices(http, d.address, d.key, d.model) else null); null }
        return got?.let { Result.success(it) } ?: Result.failure(IllegalStateException(line ?: "Couldn't connect."))
    }

    /** Half a second of silence: a real server answers with (possibly empty) text. */
    suspend fun stt(http: OkHttpClient, cfg: SttConfig): String? = guard {
        if (VoiceLogic.endpoint(cfg.address) == null) return@guard "Enter an address."
        RemoteStt(http) { cfg }.transcribe(VoiceLogic.wav(ByteArray(16_000), 16_000)); null
    }

    suspend fun tts(http: OkHttpClient, cfg: TtsConfig): String? = guard {
        if (VoiceLogic.endpoint(cfg.address, "audio/speech") == null) return@guard "Enter an address."
        val bytes = RemoteSpeech(http, java.io.File("."), { cfg }).fetch("Hello.", cfg)
        if (bytes.isEmpty()) "It sent no audio." else null
    }

    private inline fun guard(block: () -> String?): String? = try { block() } catch (e: CancellationException) { throw e }
    catch (e: IOException) { "Can't connect. Check the address." }
    catch (e: IllegalStateException) { e.message?.let { if (it.contains("refused")) "That key was refused." else it } ?: "Couldn't connect." }
    catch (e: Exception) { "Couldn't connect." }
}
