package dev.dickey.hearth.voice

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

enum class SpeechKind(val leaf: String) { ToText("audio/transcriptions"), ToSpeech("audio/speech") }

/** What a speech address offers: [fit] are models for the job, [rest] the others, which may or may not be. */
data class FoundModels(val fit: List<String> = emptyList(), val rest: List<String> = emptyList()) {
    val all get() = fit + rest
    /** The one that needs no choosing. */
    val only: String? get() = fit.singleOrNull() ?: all.singleOrNull()
}

/** Asks an OpenAI-compatible address what it has, so nobody types a model name. */
object EndpointModels {
    private val says = mapOf(
        SpeechKind.ToText to listOf("transcri", "speech-to-text", "speech-recognition", "asr", "stt"),
        SpeechKind.ToSpeech to listOf("text-to-speech", "audio/speech", "tts", "speech-synthesis"),
    )
    private val names = mapOf(
        SpeechKind.ToText to setOf("whisper", "transcribe", "transcription", "asr", "stt", "parakeet", "moonshine", "canary", "voxtral"),
        SpeechKind.ToSpeech to setOf("tts", "kokoro", "piper", "chatterbox", "xtts", "orpheus", "bark", "speech", "voice"),
    )

    /** Of [entry] only what tells its job; its description could mention anything. */
    private fun told(entry: JsonObject): String {
        val out = StringBuilder()
        fun put(e: JsonElement?) { when (e) {
            is JsonPrimitive -> out.append(e.content.lowercase().replace('_', '-').replace(' ', '-')).append(' ')
            is JsonArray -> e.forEach(::put)
            // {"transcription": true}
            is JsonObject -> e.forEach { (k, v) -> if ((v as? JsonPrimitive)?.content == "true") put(JsonPrimitive(k)) }
            null -> {}
        } }
        for (k in listOf("type", "task", "tasks", "mode", "capabilities", "supported_parameters", "endpoints", "supported_endpoints")) put(entry[k])
        put((entry["architecture"] as? JsonObject)?.get("output_modalities"))
        return out.toString()
    }

    fun fits(entry: JsonObject, id: String, kind: SpeechKind): Boolean {
        val t = told(entry)
        if (says.getValue(kind).any { it in t }) return true
        if (SpeechKind.entries.any { k -> k != kind && says.getValue(k).any { it in t } }) return false
        val words = id.lowercase().split(Regex("[^a-z0-9]+")).toSet()
        // "gpt-4o-mini-transcribe" is one, "speech-to-text" is not for speaking.
        return names.getValue(kind).any { n -> words.any { it == n || (n == "whisper" && it.startsWith(n)) } } && SpeechKind.entries.none { k -> k != kind && names.getValue(k).any { it in words && it !in GENERAL } }
    }
    private val GENERAL = setOf("speech", "voice")

    fun parse(o: JsonObject?, kind: SpeechKind): FoundModels? {
        val list = (o?.arr("data") ?: o?.arr("models"))?.mapNotNull { e -> (e as? JsonObject)?.let { m -> m.str("id")?.takeIf { it.isNotBlank() }?.let { it to m } } }?.distinctBy { it.first }
        if (list.isNullOrEmpty()) return null
        val (fit, rest) = list.partition { (id, m) -> fits(m, id, kind) }
        return FoundModels(fit.map { it.first }, rest.map { it.first })
    }

    fun voicesOf(o: JsonObject?): List<String>? = (o?.arr("voices") ?: o?.arr("data"))?.mapNotNull { v ->
        ((v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: (v as? JsonObject)?.let { it.str("voice_id") ?: it.str("id") ?: it.str("name") })?.takeIf { it.isNotBlank() }
    }?.distinct()?.takeIf { it.isNotEmpty() }

    /** Null: it has no list, so the name has to be typed. A key it refuses is an [IllegalStateException], no answer an IOException. */
    suspend fun models(http: OkHttpClient, address: String, key: String, kind: SpeechKind): FoundModels? = parse(get(http, address, key, "models", null, refuse = true), kind)
    /** Null: it can't say which voices it has. */
    suspend fun voices(http: OkHttpClient, address: String, key: String, model: String): List<String>? =
        try { voicesOf(get(http, address, key, "audio/voices", model, refuse = false)) } catch (_: java.io.IOException) { null }

    private suspend fun get(http: OkHttpClient, address: String, key: String, leaf: String, model: String?, refuse: Boolean): JsonObject? = withContext(Dispatchers.IO) {
        val url = VoiceLogic.endpoint(address, leaf)?.toHttpUrlOrNull()?.newBuilder()?.apply { if (model != null) addQueryParameter("model", model) }?.build() ?: return@withContext null
        val req = Request.Builder().url(url).apply { if (key.isNotBlank()) header("Authorization", "Bearer $key") }.build()
        http.newBuilder().callTimeout(15, TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
            if (refuse && r.code == 401) throw IllegalStateException("That key was refused.")
            if (r.isSuccessful) parseObject(r.body.string()) else null
        }
    }
}
