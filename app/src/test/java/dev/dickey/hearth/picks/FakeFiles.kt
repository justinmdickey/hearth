package dev.dickey.hearth.picks

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** The server's side of files on a message, in memory, as docs/attachments.md of the server describes it. Invented data only. */
class FakeFiles(private val maxBytes: Long = 50_000_000) {
    class F(val id: String, val uploadId: String, val profile: String, val name: String, val size: Long) {
        val data = ByteArrayOutputStream(); @Volatile var gone = false
        fun json() = buildJsonObject { put("id", id); put("name", name); put("size", size); put("type", "application/octet-stream"); put("received", data.size()); put("status", if (data.size() >= size) "ready" else "uploading"); put("chatId", JsonNull) }
    }
    val files = CopyOnWriteArrayList<F>()
    val calls = CopyOnWriteArrayList<String>()
    /** This many parts arrive in half, and the connection breaks before the answer. */
    @Volatile var breakParts = 0
    /** Every call fails like a server that is not there. */
    @Volatile var down = false
    /** Parts wait for this. */
    @Volatile var hold: java.util.concurrent.CountDownLatch? = null
    @Volatile var refuse: Triple<Int, String, String>? = null
    @Volatile var can: JsonObject = buildJsonObject { put("files", buildJsonObject { put("ok", true); put("reason", JsonNull) }) }

    fun owns(r: RecordedRequest) = r.url.encodedPath.let { it.startsWith("/api/attachments") || it.endsWith("/can") }
    private fun json(code: Int, o: JsonObject) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(o.toString()).build()
    private fun ok(f: F) = json(200, buildJsonObject { put("attachment", f.json()) })
    private fun no(code: Int, error: String, reason: String?, message: String, received: Int? = null) = json(code, buildJsonObject { put("error", error); if (reason != null) put("reason", reason); put("message", message); if (received != null) put("received", received) })
    private fun broken() = MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build()

    fun handle(r: RecordedRequest): MockResponse {
        val p = r.url.encodedPath; val profile = r.url.queryParameter("profile") ?: return no(400, "bad_request", null, "Name a profile")
        calls += "${r.method} $p" + r.url.queryParameter("offset")?.let { " $it" }.orEmpty()
        if (p.endsWith("/can")) return json(200, can)
        if (down) return broken()
        val id = p.removePrefix("/api/attachments").trim('/')
        if (r.method == "PUT") hold?.await(20, java.util.concurrent.TimeUnit.SECONDS)
        return synchronized(this) {
            if (r.method == "POST") {
                refuse?.let { (code, error, message) -> return no(code, error, null, message) }
                val o = parseObject(r.body!!.utf8())!!; val up = o.str("uploadId")!!; val size = o.long("size")!!
                if (!up.matches(Regex("[A-Za-z0-9_.:-]{8,100}"))) return no(400, "bad_request", null, "Bad uploadId")
                if (size > maxBytes) return no(413, "too_large", null, "Too large")
                return ok(files.firstOrNull { it.uploadId == up && it.profile == profile && !it.gone } ?: F("att_${files.size + 1}", up, profile, o.str("name")!!, size).also { files += it })
            }
            val f = files.firstOrNull { it.id == id && it.profile == profile && !it.gone } ?: return no(404, "not_found", null, "No such file")
            if (r.method == "DELETE") { f.gone = true; return json(200, buildJsonObject { put("ok", true) }) }
            val offset = r.url.queryParameter("offset")!!.toInt(); val body = r.body!!.toByteArray()
            if (offset != f.data.size()) return no(409, "conflict", "offset", "Go on from what the server has.", f.data.size())
            if (breakParts > 0) { breakParts--; f.data.write(body, 0, body.size / 2); return broken() }
            f.data.write(body); ok(f)
        }
    }
}

/** Another app that offers files. */
class OtherApp : ContentProvider() {
    /** [says]: the size it claims, null for none. */
    class Doc(val name: String, val type: String, val bytes: ByteArray, val says: Long? = bytes.size.toLong())
    override fun onCreate() = true
    override fun getType(uri: Uri) = docs[uri.lastPathSegment]?.type
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).also { c -> docs[uri.lastPathSegment]?.let { c.addRow(arrayOf<Any?>(it.name, it.says)) } }
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val d = docs[uri.lastPathSegment] ?: throw java.io.FileNotFoundException()
        val f = File.createTempFile("doc", null); f.deleteOnExit(); f.writeBytes(d.bytes)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    companion object {
        const val AUTHORITY = "com.example.files"
        val docs = ConcurrentHashMap<String, Doc>()
        fun offer(id: String, doc: Doc): Uri { docs[id] = doc; return Uri.parse("content://$AUTHORITY/$id") }
    }
}
