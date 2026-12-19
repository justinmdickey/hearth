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

    /** Save a file from the server to [dest]. Returns the HTTP status (200 = saved; 404 missing; 410 deleted), or -1 when the server could not be reached or the file is over [maxBytes]. */
    open suspend fun download(path: String, dest: java.io.File, maxBytes: Long = 50_000_000): Int = withContext(Dispatchers.IO) {
        try {
            val cfg = server() ?: return@withContext -1
            val url = cfg.address.trimEnd('/').toHttpUrl().newBuilder().addPathSegment("api").addPathSegment("files").apply { path.split('/').forEach { addPathSegment(it) } }.build()
            http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}").build()).execute().use { r ->
                if (!r.isSuccessful) return@use r.code
                if (r.body.contentLength() > maxBytes) return@use -1
                var n = 0L
                dest.outputStream().use { out -> val buf = ByteArray(64 * 1024); val src = r.body.byteStream(); while (true) { val k = src.read(buf); if (k < 0) break; n += k; if (n > maxBytes) return@use -1; out.write(buf, 0, k) } }
                200
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { -1 }
    }
}
