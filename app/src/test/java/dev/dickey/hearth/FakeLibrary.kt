package dev.dickey.hearth

import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList

/** /api/artifacts and /api/files as hearth-17-contract.md describes them: paging, sort, tombstones (410), rename aliases, thumbnails. */
class FakeLibrary(private val token: String) {
    class Art(val id: String, var title: String, val created: String, var pinned: Boolean = false, val session: String? = null, val message: String? = null,
              val automation: Pair<String, String>? = null, val html: String = "<html><body>hi</body></html>", var deleted: Boolean = false)
    class Fil(var path: String, val modified: String, val bytes: ByteArray, val mime: String, var pinned: Boolean = false, val session: String? = null, val message: String? = null,
              val automation: Pair<String, String>? = null)

    val artifacts = java.util.concurrent.CopyOnWriteArrayList<Art>()
    val files = java.util.concurrent.CopyOnWriteArrayList<Fil>()
    private val deletedFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val aliases = java.util.concurrent.ConcurrentHashMap<String, String>()
    val requests = CopyOnWriteArrayList<String>()

    private fun err(code: Int, e: String, m: String = e.replace('_', ' ').replaceFirstChar { it.uppercase() }) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(buildJsonObject { put("error", e); put("message", m) }.toString()).build()
    private fun ok(o: JsonObject) = MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body(o.toString()).build()

    fun owns(r: RecordedRequest): Boolean {
        val p = r.url.encodedPath
        if (p == "/api/artifacts" || p.startsWith("/api/artifacts/") || p == "/api/files") return true
        if (!p.startsWith("/api/files/")) return false
        val path = decode(p.removePrefix("/api/files/"))
        return r.method != "GET" || r.url.queryParameter("thumb") != null || files.any { it.path == path } || deletedFiles.contains(path) || aliases.containsKey(path)
    }

    private fun decode(p: String) = p.split('/').joinToString("/") { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
    private fun origin(a: Pair<String, String>?) = if (a == null) JsonNull else buildJsonObject { put("id", a.first); put("name", a.second) }
    private fun json(a: Art) = buildJsonObject { put("id", a.id); put("title", a.title); put("created", a.created); put("pinned", a.pinned); put("session", a.session); put("message", a.message); put("automation", origin(a.automation)) }
    private fun json(f: Fil) = buildJsonObject {
        put("path", f.path); put("name", f.path.substringAfterLast('/')); put("type", f.path.substringAfterLast('.', "").lowercase()); put("mime", f.mime); put("size", f.bytes.size)
        put("modified", f.modified); put("pinned", f.pinned); put("session", f.session); put("message", f.message); put("automation", origin(f.automation))
    }

    fun handle(r: RecordedRequest): MockResponse {
        requests.add("${r.method} ${r.url.encodedPath}${r.url.encodedQuery?.let { "?$it" } ?: ""}")
        if (r.headers["Authorization"] != "Bearer $token") return MockResponse.Builder().code(401).build()
        val p = r.url.encodedPath
        return when {
            p == "/api/artifacts" -> {
                val withDeleted = r.url.queryParameter("deleted") == "1"
                val session = r.url.queryParameter("session"); val message = r.url.queryParameter("message")
                val rows = artifacts.filter { (withDeleted || !it.deleted) && (session == null || it.session == session) && (message == null || it.message == message) }
                list(r, rows, { it.pinned }, { it.title }, { it.created }, { 0L }) { a -> if (withDeleted) JsonObject(json(a) + ("deleted" to JsonPrimitive(a.deleted))) else json(a) }
            }
            p.startsWith("/api/artifacts/") -> artifact(r, p.removePrefix("/api/artifacts/"))
            p == "/api/files" -> list(r, files.toList(), { it.pinned }, { it.path }, { it.modified }, { it.bytes.size.toLong() }) { json(it) }
            else -> file(r, decode(p.removePrefix("/api/files/")))
        }
    }

    private fun <T> list(r: RecordedRequest, all: List<T>, pinned: (T) -> Boolean, name: (T) -> String, time: (T) -> String, size: (T) -> Long, build: (T) -> JsonObject): MockResponse {
        val sort = r.url.queryParameter("sort") ?: "newest"
        if (sort !in listOf("newest", "name", "size")) return err(400, "bad_request", "bad sort")
        val limit = r.url.queryParameter("limit")?.toIntOrNull() ?: 50
        if (limit !in 1..200) return err(400, "bad_request", "bad limit")
        val start = r.url.queryParameter("cursor")?.let { it.toIntOrNull() ?: return err(400, "bad_request", "bad cursor") } ?: 0
        val q = r.url.queryParameter("q").orEmpty().lowercase()
        val matched = all.filter { q.isEmpty() || name(it).lowercase().contains(q) || (build(it)["automation"] as? JsonObject)?.str("name")?.lowercase()?.contains(q) == true }
        val cmp = when (sort) { "name" -> compareBy<T> { name(it).lowercase() }; "size" -> compareByDescending<T> { size(it) }; else -> compareByDescending<T> { time(it) } }
        val sorted = matched.sortedWith(compareByDescending<T> { pinned(it) }.then(cmp))
        val page = sorted.drop(start).take(limit)
        val next = if (start + limit < sorted.size) (start + limit).toString() else null
        return ok(buildJsonObject { put("items", JsonArray(page.map(build))); put("next", next) })
    }

    private fun artifact(r: RecordedRequest, id: String): MockResponse {
        val a = artifacts.firstOrNull { it.id == id } ?: return err(404, "not_found")
        return when (r.method) {
            "GET" -> if (a.deleted) err(410, "gone") else MockResponse.Builder().code(200).addHeader("Content-Type", "text/html; charset=utf-8")
                .addHeader("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:").body(a.html).build()
            "DELETE" -> { a.deleted = true; ok(buildJsonObject { put("ok", true) }) }
            "PATCH" -> {
                if (a.deleted) return err(410, "gone")
                val b = parseObject(r.body?.utf8().orEmpty()) ?: return err(400, "bad_request")
                if (b.str("title") == null && b.bool("pinned") == null) return err(400, "bad_request", "nothing to change")
                b.str("title")?.let { if (it.isBlank()) return err(400, "bad_request", "empty title"); a.title = it }
                b.bool("pinned")?.let { a.pinned = it }
                ok(json(a))
            }
            else -> err(400, "bad_request")
        }
    }

    private fun file(r: RecordedRequest, path: String): MockResponse {
        val resolved = aliases[path]?.takeIf { files.none { it.path == path } } ?: path
        val f = files.firstOrNull { it.path == resolved }
        return when (r.method) {
            "GET" -> {
                if (f == null) return if (resolved in deletedFiles) err(410, "gone") else err(404, "not_found")
                val thumb = r.url.queryParameter("thumb")
                if (thumb == null) return MockResponse.Builder().code(200).addHeader("Content-Type", f.mime).body(okio.Buffer().write(f.bytes)).build()
                val n = thumb.toIntOrNull()?.takeIf { it in 16..1024 } ?: return err(400, "bad_request", "bad size")
                when {
                    !f.mime.startsWith("image/") || f.mime == "image/svg+xml" -> err(415, "unsupported")
                    f.mime == "image/png" -> MockResponse.Builder().code(200).addHeader("Content-Type", "image/png").body(okio.Buffer().write(f.bytes)).build()
                    f.bytes.size <= 256 * 1024 -> MockResponse.Builder().code(200).addHeader("Content-Type", f.mime).addHeader("X-Thumb", "original").body(okio.Buffer().write(f.bytes)).build()
                    else -> err(415, "unsupported")
                }
            }
            "DELETE" -> { if (f == null) return err(404, "not_found"); files.remove(f); deletedFiles.add(f.path); ok(buildJsonObject { put("ok", true) }) }
            "PATCH" -> {
                if (f == null) return err(404, "not_found")
                val b = parseObject(r.body?.utf8().orEmpty()) ?: return err(400, "bad_request")
                if (b.str("name") == null && b.bool("pinned") == null) return err(400, "bad_request", "nothing to change")
                b.str("name")?.let { n ->
                    if (n.isBlank() || '/' in n || '\\' in n || n.startsWith(".") || n.length > 255) return err(400, "bad_request", "bad name")
                    val dir = f.path.substringBeforeLast('/', "")
                    val np = if (dir.isEmpty()) n else "$dir/$n"
                    if (np != f.path) { if (files.any { it.path == np }) return err(409, "conflict", "A file with that name is already there"); aliases[f.path] = np; f.path = np }
                }
                b.bool("pinned")?.let { f.pinned = it }
                ok(json(f))
            }
            else -> err(400, "bad_request")
        }
    }
}
