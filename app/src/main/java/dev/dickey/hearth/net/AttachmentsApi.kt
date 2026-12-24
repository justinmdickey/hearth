package dev.dickey.hearth.net

import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.model.Upload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** A file did not go. [status] 0: the server could not be reached. [received]: how much of it the server has, when it said so. */
class UploadException(message: String, val status: Int = 0, val code: String? = null, val reason: String? = null, val received: Long? = null) : Exception(message)

/** Files for messages (PROTOCOL.md "Files on a message"). Open so tests can stand in for the network. */
open class AttachmentsApi(private val http: OkHttpClient, private val server: suspend () -> ServerConfig?) {
    private suspend fun call(method: String, id: String?, profile: String, offset: Long?, body: RequestBody?): kotlinx.serialization.json.JsonObject? {
        val cfg = server() ?: throw UploadException("No server set")
        val url = try { cfg.address.trimEnd('/').toHttpUrl() } catch (_: IllegalArgumentException) { throw UploadException("Bad server address") }
            .newBuilder().addPathSegments("api/attachments").apply { if (id != null) addPathSegment(id); addQueryParameter("profile", profile); if (offset != null) addQueryParameter("offset", offset.toString()) }.build()
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${cfg.token}").method(method, body).build()).execute().use { r ->
                    val o = parseObject(r.body.string())
                    if (!r.isSuccessful) throw UploadException(o?.str("message")?.takeIf { it.isNotBlank() } ?: if (r.code == 413) "That\u2019s too big" else "The server had a problem", r.code, o?.str("error"), o?.str("reason"), o?.long("received"))
                    o
                }
            } catch (e: IOException) { throw UploadException("Offline") }
        }
    }
    private fun upload(o: kotlinx.serialization.json.JsonObject?): Upload = Upload.of(o?.obj("attachment")) ?: throw UploadException("Unexpected answer from the server", 200)

    /** Announce a file, or ask where it stopped: the same [uploadId] gives the same file with what arrived. */
    open suspend fun start(uploadId: String, name: String, size: Long, profile: String): Upload =
        upload(call("POST", null, profile, null, buildJsonObject { put("uploadId", uploadId); put("name", name); put("size", size) }.toString().toRequestBody("application/json".toMediaType())))
    /** One part of it, from [offset] on. */
    open suspend fun part(id: String, profile: String, offset: Long, bytes: ByteArray, count: Int): Upload =
        upload(call("PUT", id, profile, offset, bytes.toRequestBody("application/octet-stream".toMediaType(), 0, count)))
    /** Take back one that was not sent. */
    open suspend fun remove(id: String, profile: String) { call("DELETE", id, profile, null, null) }
}
