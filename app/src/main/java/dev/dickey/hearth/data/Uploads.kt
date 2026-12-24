package dev.dickey.hearth.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import dev.dickey.hearth.model.BoxFile
import dev.dickey.hearth.net.AttachmentsApi
import dev.dickey.hearth.net.UploadException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** A picked file: copied, or refused with one line that says why. */
sealed interface Taken { data class Ok(val file: BoxFile) : Taken; data class No(val line: String) : Taken }

/** Words and rules for files on a message. Pure. */
object FileLogic {
    /** The size and the reason, in one line. */
    fun tooBig(name: String, size: Long, max: Long) = "$name is ${LibraryLogic.size(size)}. The limit is ${LibraryLogic.size(max)}."
    fun tooBig(name: String, max: Long) = "$name is over the limit of ${LibraryLogic.size(max)}."
    fun tooMany(max: Int) = "Up to $max ${if (max == 1) "file" else "files"} on a message"
    fun unreadable(name: String) = "Couldn\u2019t read $name"
    const val STOPPED = "Upload stopped"
    const val OLD_SERVER = "This server can\u2019t take files yet"
    /** The name as a line can show it: no folders, no line breaks, not endless. */
    fun name(raw: String?): String = raw.orEmpty().substringAfterLast('/').filter { !it.isISOControl() && it !in BIDI }.trim().let { n -> if (n.length <= 120) n else n.take(100) + "\u2026" + n.takeLast(12) }.ifEmpty { "File" }
    /** Marks that turn the writing direction: they make "gpj.exe" look like a picture. */
    private val BIDI = ('\u202A'..'\u202E').toSet() + ('\u2066'..'\u2069') + '\u200E' + '\u200F'
    /** What a file in the message box says under its name. */
    fun line(f: BoxFile): String = when { f.problem != null -> f.problem; f.ready -> LibraryLogic.size(f.size); else -> "${LibraryLogic.size(f.size)} \u00B7 ${f.percent}%" }
}

/**
 * Files on their way from the phone to the server. A picked file is copied first (the right to read it may end any moment), then
 * sent in parts; whatever arrived stays, so a broken connection costs one part. The copy goes when the message was sent or the
 * file taken out; one that was left behind goes after a day, as on the server.
 */
class Uploads(private val api: AttachmentsApi, private val dir: File, private val partBytes: Int = 2_000_000, private val waits: List<Long> = listOf(1_000, 3_000, 8_000)) {
    private fun file(id: String) = File(dir, id)

    suspend fun take(from: ContentResolver, uri: Uri, max: Long): Taken = withContext(Dispatchers.IO) {
        dir.listFiles().orEmpty().filter { System.currentTimeMillis() - it.lastModified() > DAY_MS }.forEach { runCatching { it.delete() } }
        var name = FileLogic.name(uri.lastPathSegment); var size = -1L
        val id = "up-" + java.util.UUID.randomUUID()
        try {
            from.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { name = FileLogic.name(c.getString(it)) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                }
            }
            if (size > max) return@withContext Taken.No(FileLogic.tooBig(name, size, max))
            dir.mkdirs()
            var n = 0L
            val whole = from.openInputStream(uri)?.use { src ->
                file(id).outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    // The size an app names is only a hint: what is read counts.
                    while (true) { val k = src.read(buf); if (k < 0) break; n += k; if (n > max) break; out.write(buf, 0, k) }
                }
                n <= max
            } ?: return@withContext Taken.No(FileLogic.unreadable(name))
            if (!whole) { drop(id); return@withContext Taken.No(FileLogic.tooBig(name, max)) }
            Taken.Ok(BoxFile(id, name, n, from.getType(uri).orEmpty()))
        } catch (e: Exception) { drop(id); if (e is CancellationException) throw e; Taken.No(FileLogic.unreadable(name)) }
    }

    /** Send [f] to its profile, from where it stopped. [onChange] gets every step, the last one with ready or a problem. */
    suspend fun run(f: BoxFile, onChange: (BoxFile) -> Unit) {
        var now = f.copy(problem = null, again = false)
        fun say(n: BoxFile) { now = n; onChange(n) }
        say(now)
        val profile = now.profile ?: return say(now.copy(problem = FileLogic.STOPPED, again = true))
        var tries = 0
        while (true) {
            try {
                val up = api.start(now.uploadId, now.name, now.size, profile)
                say(now.copy(sent = up.file, received = up.received, ready = up.status == "ready"))
                if (now.ready) return
                withContext(Dispatchers.IO) {
                    java.io.RandomAccessFile(file(now.uploadId), "r").use { src ->
                        val buf = ByteArray(partBytes)
                        while (!now.ready) {
                            src.seek(now.received)
                            var n = 0
                            while (n < buf.size) { val k = src.read(buf, n, buf.size - n); if (k < 0) break; n += k }
                            val u = api.part(up.file.id, profile, now.received, buf, n)
                            // A server that answers but takes nothing must not keep this going for ever.
                            if (u.status != "ready" && u.received <= now.received) throw UploadException(FileLogic.STOPPED, 200)
                            tries = 0
                            say(now.copy(received = u.received, ready = u.status == "ready"))
                        }
                    }
                }
                return
            } catch (e: UploadException) {
                val goesOn = e.status == 0 || e.status >= 500 || (e.status == 409 && e.reason in ON)
                if (goesOn && tries < waits.size) { delay(waits[tries++]); continue }
                return say(now.copy(problem = if (goesOn || e.status == 200) FileLogic.STOPPED else e.message, again = goesOn || e.status == 200 || e.reason == "too_many" || e.code == "too_many"))
            } catch (_: java.io.IOException) { return say(now.copy(problem = FileLogic.unreadable(now.name))) }
        }
    }

    /** The phone's copy is not needed any more. */
    fun drop(uploadId: String) { if (uploadId.isNotEmpty()) runCatching { file(uploadId).delete() } }
    /** The person took it out of the message: the server need not keep it either. */
    suspend fun takeBack(f: BoxFile) {
        drop(f.uploadId)
        val p = f.profile ?: return
        f.sent?.let { runCatching { api.remove(it.id, p) }.onFailure { e -> if (e is CancellationException) throw e } }
    }

    companion object { private const val DAY_MS = 24 * 3_600_000L; private val ON = setOf("offset", "interrupted", "busy", "complete") }
}
