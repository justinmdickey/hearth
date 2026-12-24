package dev.dickey.hearth.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.net.URLEncoder

internal val WAV: MediaType = "audio/wav".toMediaType()
/** 100 ms. */
private const val PIECE = 3_200

/** One recording, 16 kHz mono PCM16, that is kept until its text has come. */
interface Clip {
    val size: Int
    fun write(pcm: ByteArray, len: Int)
    /** Everything recorded, in pieces, from the start. */
    fun read(each: (ByteArray, Int) -> Unit)
    /** Its text has come, or nobody wants it: it is let go. */
    fun sent()
    /** It could not be written down; [why] is a line to show. */
    fun failed(why: String)

    fun wav(): ByteArray = ByteArrayOutputStream(size + 44).also { o -> o.write(VoiceLogic.wavHeader(size)); read { b, n -> o.write(b, 0, n) } }.toByteArray()
    /** As a WAV that is read while it goes out: ten minutes are never in memory at once. */
    fun body(): RequestBody = object : RequestBody() {
        private val length = size
        override fun contentType() = WAV
        override fun contentLength() = 44L + length
        override fun writeTo(sink: BufferedSink) { sink.write(VoiceLogic.wavHeader(length)); read { b, n -> sink.write(b, 0, n) } }
    }
}

class MemoryClip : Clip {
    private val out = ByteArrayOutputStream()
    override val size get() = out.size()
    override fun write(pcm: ByteArray, len: Int) = out.write(pcm, 0, len)
    override fun read(each: (ByteArray, Int) -> Unit) { val b = out.toByteArray(); for (at in b.indices step PIECE) { val n = minOf(PIECE, b.size - at); each(b.copyOfRange(at, at + n), n) } }
    override fun sent() {}
    override fun failed(why: String) {}
}

/** Recordings of a chat whose text has not come. [why]: what went wrong, null after a restart of the app. */
data class WaitingRecordings(val count: Int, val why: String?)

/** Every recording is a file from its first sound until its text has come, so neither a failed call nor the end of the app loses it. */
class Recordings(private val dir: File) {
    private val lock = Any()
    private var n = System.currentTimeMillis()
    /** Being recorded or on their way: not waiting. */
    private val busy = HashSet<File>()
    private val why = HashMap<String, String>()
    private val _waiting = MutableStateFlow<Map<String, WaitingRecordings>>(emptyMap())
    val waiting: StateFlow<Map<String, WaitingRecordings>> = _waiting.asStateFlow()
    init { synchronized(lock) { files().filter { it.length() < WORTH }.forEach { it.delete() }; say() } }

    private fun files() = dir.listFiles().orEmpty().filter { it.name.endsWith(".pcm") }.sortedBy { it.name.substringAfter('@') }
    private fun chatOf(f: File) = URLDecoder.decode(f.name.substringBefore('@'), "UTF-8")
    private fun say() { _waiting.value = files().filter { it !in busy }.groupBy(::chatOf).mapValues { (c, l) -> WaitingRecordings(l.size, why[c]) } }

    fun start(chat: String): Clip = synchronized(lock) {
        dir.mkdirs()
        n = maxOf(n + 1, System.currentTimeMillis())
        FileClip(chat, File(dir, URLEncoder.encode(chat, "UTF-8") + "@" + n + ".pcm")).also { busy += it.file }
    }
    /** The recordings that wait in [chat], oldest first; each is on its way from now on. */
    fun take(chat: String): List<Clip> = synchronized(lock) {
        files().filter { it !in busy && chatOf(it) == chat }.map { busy += it; FileClip(chat, it) as Clip }.also { say() }
    }
    fun drop(chat: String) = take(chat).forEach { it.sent() }

    private inner class FileClip(private val chat: String, val file: File) : Clip {
        private var out: FileOutputStream? = null
        override var size = file.length().toInt(); private set
        override fun write(pcm: ByteArray, len: Int) { (out ?: FileOutputStream(file, true).also { out = it }).write(pcm, 0, len); size += len }
        override fun read(each: (ByteArray, Int) -> Unit) = file.inputStream().use { s -> val b = ByteArray(PIECE); var left = size; while (left > 0) { val k = s.read(b, 0, minOf(b.size, left)); if (k < 0) break; each(b, k); left -= k } }
        private fun shut() { runCatching { out?.close() }; out = null }
        override fun sent() = synchronized(lock) { shut(); file.delete(); busy -= file; say() }
        override fun failed(why: String) = synchronized(lock) { shut(); if (size < WORTH) file.delete(); busy -= file; this@Recordings.why[chat] = why; say() }
    }

    private companion object {
        /** Under half a second there is nothing to write down. */
        const val WORTH = 16_000
    }
}
