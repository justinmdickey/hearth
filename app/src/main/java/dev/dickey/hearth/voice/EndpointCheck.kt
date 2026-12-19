package dev.dickey.hearth.voice

import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import java.io.IOException

/** Tries an endpoint with what is typed. Returns null when it works, else one line for the screen. */
object EndpointCheck {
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

    private suspend fun guard(block: suspend () -> String?): String? = try { block() } catch (e: CancellationException) { throw e }
    catch (e: IOException) { "Can't connect. Check the address." }
    catch (e: IllegalStateException) { e.message?.replace("key was refused", "key was refused.")?.let { if (it.contains("refused")) "That key was refused." else it } ?: "Couldn't connect." }
    catch (e: Exception) { "Couldn't connect." }
}
