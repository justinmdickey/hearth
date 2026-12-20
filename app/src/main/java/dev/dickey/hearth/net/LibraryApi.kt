package dev.dickey.hearth.net

import dev.dickey.hearth.model.ArtifactItem
import dev.dickey.hearth.model.FileItem
import dev.dickey.hearth.model.LibSort
import dev.dickey.hearth.model.LibraryPage
import dev.dickey.hearth.model.Origin
import dev.dickey.hearth.model.ServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest

/** A library call failed. [message] is one short line that is fine to show. [status] 0 = could not reach the server. */
class LibraryException(message: String, val status: Int = 0) : Exception(message) {
    val gone get() = status == 410
    val offline get() = status == 0
}

/** A thumbnail. [original] = the server sent the file itself (a small non-PNG picture) and the app has to scale it. */
class Thumb(val bytes: ByteArray, val original: Boolean)

/** The artifact id of the [n]th block of a message: "a_" + first 16 hex of sha256("session:message:n"). */
fun artifactId(session: String, message: String, n: Int): String =
    "a_" + MessageDigest.getInstance("SHA-256").digest("$session:$message:$n".toByteArray()).joinToString("") { "%02x".format(it) }.take(16)

/**
 * The 1.7 server routes (`/api/artifacts`, `/api/files` list, patch, delete, thumbnails). Same address and bearer token as the rest.
 * Every method throws [LibraryException] only. Open so tests can stand in for the network.
 */
open class LibraryApi(private val http: OkHttpClient, private val profile: () -> String? = { null }, private val server: suspend () -> ServerConfig?) {
    private val json = "application/json".toMediaType()

    private suspend fun base(): HttpUrl {
        val cfg = server() ?: throw LibraryException("No server set")
        return try { cfg.address.trimEnd('/').toHttpUrl() } catch (_: IllegalArgumentException) { throw LibraryException("Bad server address") }
    }

    private suspend fun url(vararg segments: String, query: Map<String, String?> = emptyMap(), fileTail: String? = null): HttpUrl =
        base().newBuilder().apply {
            segments.forEach { addPathSegment(it) }
            fileTail?.split('/')?.forEach { addPathSegment(it) }
            query.forEach { (k, v) -> if (!v.isNullOrEmpty()) addQueryParameter(k, v) }
        }.build()

    private suspend fun <T> send(url: HttpUrl, method: String = "GET", body: JsonObject? = null, read: (okhttp3.Response) -> T): T {
        val token = server()?.token ?: throw LibraryException("No server set")
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token")
            .method(method, body?.toString()?.toRequestBody(json) ?: if (method == "GET" || method == "DELETE") null else "".toRequestBody(json)).build()
        return withContext(Dispatchers.IO) {
            try {
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) {
                        val o = r.peekBody(64 * 1024).string().let { parseObject(it) }
                        throw LibraryException(o?.str("message") ?: errorLine(r.code), r.code)
                    }
                    read(r)
                }
            } catch (e: IOException) { throw LibraryException("Offline") }
        }
    }

    private fun errorLine(code: Int) = when (code) {
        401 -> "The token was refused"; 404 -> "Not found"; 409 -> "That name is taken"; 410 -> "Deleted"; 413 -> "That's too big"; 415 -> "Can't show that"
        else -> "The server had a problem"
    }

    private fun origin(o: JsonObject?): Origin? = o?.str("name")?.let { Origin(o.str("id"), it) }

    private fun artifactOf(o: JsonObject): ArtifactItem? {
        val id = o.str("id") ?: return null
        return ArtifactItem(id, o.str("title").orEmpty().ifBlank { "Untitled" }, o.str("created").orEmpty(), o.bool("pinned") == true,
            o.str("session"), o.str("message"), origin(o.obj("automation")), o.bool("deleted") == true)
    }

    private fun fileOf(o: JsonObject): FileItem? {
        val path = o.str("path") ?: return null
        return FileItem(path, o.str("name") ?: path.substringAfterLast('/'), o.str("type").orEmpty(), o.str("mime").orEmpty(), o.long("size") ?: 0,
            o.str("modified").orEmpty(), o.bool("pinned") == true, o.str("session"), o.str("message"), origin(o.obj("automation")))
    }

    open suspend fun artifacts(q: String = "", sort: LibSort = LibSort.Newest, cursor: String? = null, limit: Int = 200, session: String? = null, message: String? = null, deleted: Boolean = false): LibraryPage<ArtifactItem> =
        send(url("api", "artifacts", query = mapOf("q" to q.trim(), "sort" to sort.wire, "cursor" to cursor, "limit" to limit.toString(), "session" to session, "message" to message, "profile" to profile(), "deleted" to if (deleted) "1" else null))) { r ->
            val o = parseObject(r.body.string()) ?: throw LibraryException("The server had a problem")
            LibraryPage(o.arr("items")?.mapNotNull { artifactOf(it.asObj() ?: return@mapNotNull null) } ?: emptyList(), o.str("next"))
        }

    /** The page. 410 = deleted ([LibraryException.gone]). */
    open suspend fun artifactHtml(id: String): String = send(url("api", "artifacts", id)) { it.body.string() }

    open suspend fun patchArtifact(id: String, title: String? = null, pinned: Boolean? = null): ArtifactItem =
        send(url("api", "artifacts", id), "PATCH", buildJsonObject { title?.let { put("title", it) }; pinned?.let { put("pinned", it) } }) { r ->
            parseObject(r.body.string())?.let { artifactOf(it) } ?: throw LibraryException("The server had a problem")
        }

    open suspend fun deleteArtifact(id: String) { send(url("api", "artifacts", id), "DELETE") { } }

    open suspend fun files(q: String = "", sort: LibSort = LibSort.Newest, cursor: String? = null, limit: Int = 200): LibraryPage<FileItem> =
        send(url("api", "files", query = mapOf("q" to q.trim(), "sort" to sort.wire, "cursor" to cursor, "limit" to limit.toString(), "profile" to profile()))) { r ->
            val o = parseObject(r.body.string()) ?: throw LibraryException("The server had a problem")
            LibraryPage(o.arr("items")?.mapNotNull { fileOf(it.asObj() ?: return@mapNotNull null) } ?: emptyList(), o.str("next"))
        }

    open suspend fun patchFile(path: String, name: String? = null, pinned: Boolean? = null): FileItem =
        send(url("api", "files", fileTail = path), "PATCH", buildJsonObject { name?.let { put("name", it) }; pinned?.let { put("pinned", it) } }) { r ->
            parseObject(r.body.string())?.let { fileOf(it) } ?: throw LibraryException("The server had a problem")
        }

    open suspend fun deleteFile(path: String) { send(url("api", "files", fileTail = path), "DELETE") { } }

    /** A thumbnail of a picture, or null when the server has none (415: show the type tile) or the file is gone. */
    open suspend fun thumb(path: String, px: Int = 160): Thumb? = try {
        send(url("api", "files", fileTail = path, query = mapOf("thumb" to px.toString()))) { r -> Thumb(r.body.bytes(), r.header("X-Thumb") == "original") }
    } catch (e: LibraryException) { if (e.status == 415 || e.status == 404 || e.status == 410) null else throw e }

    /** A whole file (for the preview, Open with and Share), at most [maxBytes]. */
    open suspend fun fileBytes(path: String, maxBytes: Long = 40_000_000): ByteArray = send(url("api", "files", fileTail = path)) { r ->
        if (r.body.contentLength() > maxBytes) throw LibraryException("That's too big to open here", 413)
        r.body.bytes().also { if (it.size > maxBytes) throw LibraryException("That's too big to open here", 413) }
    }
}
