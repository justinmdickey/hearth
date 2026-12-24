package dev.dickey.hearth.net

import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.voice.SttModelList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** The list of speech models could not be read; the message is one plain line. */
class VoiceException(message: String, val status: Int = 0, val code: String? = null) : Exception(message)

/** The speech to text models the server knows (PROTOCOL.md "Speech to text models"). Open so tests can stand in for the network. */
open class VoiceApi(private val http: OkHttpClient, private val server: suspend () -> ServerConfig?) {
    open suspend fun models(profile: String, refresh: Boolean = false): SttModelList {
        val cfg = server() ?: throw VoiceException("No server set")
        val url = try { cfg.address.trimEnd('/').toHttpUrl() } catch (_: IllegalArgumentException) { throw VoiceException("Bad server address") }
            .newBuilder().addPathSegments("api/voice/models").addQueryParameter("profile", profile).apply { if (refresh) addQueryParameter("refresh", "1") }.build()
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}").build()).execute().use { r ->
                    val o = parseObject(r.body.string())
                    if (!r.isSuccessful) throw VoiceException(when (r.code) {
                        401 -> "The token was refused. Sign in again in Settings."
                        404 -> "This profile is no longer on the server."
                        else -> o?.str("message")?.takeIf { it.isNotBlank() } ?: "The server had a problem. Try again."
                    }, r.code, o?.str("error"))
                    SttModelList.of(o ?: throw VoiceException("Unexpected answer from the server. Try again.", r.code))
                }
            } catch (e: IOException) { throw VoiceException("Can't reach the server. Check the connection and try again.") }
        }
    }
}
