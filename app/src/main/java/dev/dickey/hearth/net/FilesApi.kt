package dev.dickey.hearth.net

import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * GET `<base>/api/files/<path>`: the files the assistant wrote. Bearer auth. Only paths under files/ are ever asked for (see
 * [dev.dickey.hearth.feature.chat.Markdown.safePath]); every other address in a reply stays a link and is never fetched.
 * Returns null on any failure: the caller shows a plain link.
 */
open class FilesApi(private val http: OkHttpClient, private val server: suspend () -> ServerConfig?) {
    open suspend fun bytes(path: String, maxBytes: Long = 12_000_000): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val cfg = server() ?: return@withContext null
            val url = cfg.address.trimEnd('/').toHttpUrl().newBuilder().addPathSegment("api").addPathSegment("files").apply { path.split('/').forEach { addPathSegment(it) } }.build()
            http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}").build()).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val len = r.body.contentLength()
                if (len > maxBytes) return@use null
                r.body.bytes().takeIf { it.size <= maxBytes }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
    }
}
