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
    /** The chat it is filed under now. Null: it is not kept, so it is not filed. */
    val chat: String? get() = null
    /** Throws an IOException when there is no room for it. */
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

/**
 * Every recording is a file from its first sound until its text has come, so neither a failed call nor the end of the app loses it.
 * It is filed under its chat ([start]; "" is the new chat), so it goes where the chat goes ([move]) and ends with it ([forget], [serverIs]).
 */
class Recordings(private val dir: File) {
    private val lock = Any()
    private var n = System.currentTimeMillis()
    /** Being recorded or on their way: not waiting. */
    private val busy = HashMap<File, FileClip>()
    private val why = HashMap<String, String>()
    private val _waiting = MutableStateFlow<Map<String, WaitingRecordings>>(emptyMap())
    val waiting: StateFlow<Map<String, WaitingRecordings>> = _waiting.asStateFlow()
    /** The server the recordings here belong to. */
    private val home = File(dir, "server")
    init { synchronized(lock) { files().filter { it.length() < WORTH }.forEach { it.delete() }; say() } }

    private fun files() = dir.listFiles().orEmpty().filter { it.name.endsWith(".pcm") }.sortedBy { it.name.substringAfter('@') }
    private fun chatOf(f: File) = URLDecoder.decode(f.name.substringBefore('@'), "UTF-8")
    private fun fileOf(chat: String, at: String) = File(dir, URLEncoder.encode(chat, "UTF-8") + "@" + at)
    private fun say() { _waiting.value = files().filter { it !in busy }.groupBy(::chatOf).mapValues { (c, l) -> WaitingRecordings(l.size, why[c]) } }

    fun start(chat: String): Clip = synchronized(lock) {
        dir.mkdirs()
        n = maxOf(n + 1, System.currentTimeMillis())
        FileClip(chat, fileOf(chat, "$n.pcm")).also { busy[it.file] = it }
    }
    /** The recordings that wait in [chat], oldest first; each is on its way from now on. */
    fun take(chat: String): List<Clip> = synchronized(lock) {
        files().filter { it !in busy && chatOf(it) == chat }.map { f -> FileClip(chat, f).also { busy[f] = it } }.also { say() }
    }
    fun drop(chat: String) = take(chat).forEach { it.sent() }

    /** [from] is [to] from now on (the new chat got its id). All its recordings go along, one that is on its way right now too. */
    fun move(from: String, to: String) = synchronized(lock) {
        if (from == to) return@synchronized
        for (f in files().filter { it !in busy && chatOf(it) == from }) f.renameTo(fileOf(to, f.name.substringAfter('@')))
        for (clip in busy.values.filter { it.chat == from }) {
            val next = fileOf(to, clip.file.name.substringAfter('@'))
            // Not one sound yet: there is no file to rename.
            if (clip.file.exists() && !clip.file.renameTo(next)) continue
            busy -= clip.file; clip.file = next; clip.chat = to; busy[next] = clip
        }
        why.remove(from)?.let { why[to] = it }
        say()
    }

    /** The chats that have a recording here. The new chat is not one of them: it is on this phone only. */
    fun chats(): Set<String> = synchronized(lock) { (files().map(::chatOf) + busy.values.map { it.chat }).filter { it.isNotEmpty() }.toSet() }
    /** [chat] is gone for good: so is every sound recorded in it. */
    fun forget(chat: String) = forget { it == chat }
    private fun forget(which: (String) -> Boolean) = synchronized(lock) {
        files().filter { which(chatOf(it)) }.forEach { it.delete() }
        // On its way: it may still get its text, but it is not kept if it does not.
        busy.values.filter { which(it.chat) }.forEach { it.gone = true }
        why.keys.removeAll(which); say()
    }
    /** The server this phone is connected to, null = none. The recordings of another one can't be reached any more. */
    fun serverIs(address: String?) = synchronized(lock) {
        val was = runCatching { home.readText() }.getOrNull()
        if (was == address) return@synchronized
        if (was != null || address == null) forget { true }
        if (address == null) home.delete() else runCatching { dir.mkdirs(); home.writeText(address) }
    }

    private inner class FileClip(@Volatile override var chat: String, @Volatile var file: File) : Clip {
        private var out: FileOutputStream? = null
        @Volatile var gone = false
        // A sound is two bytes: a write that broke off may have left half of one.
        override var size = file.length().toInt() and 1.inv(); private set
        override fun write(pcm: ByteArray, len: Int) {
            if (gone) return
            (out ?: synchronized(lock) { FileOutputStream(file, true) }.also { out = it }).write(pcm, 0, len); size += len
        }
        override fun read(each: (ByteArray, Int) -> Unit) = synchronized(lock) { file.inputStream() }.use { s -> val b = ByteArray(PIECE); var left = size; while (left > 0) { val k = s.read(b, 0, minOf(b.size, left)); if (k < 0) break; each(b, k); left -= k } }
        private fun shut() { runCatching { out?.close() }; out = null }
        override fun sent() = synchronized(lock) { shut(); file.delete(); busy -= file; say() }
        override fun failed(why: String) = synchronized(lock) { shut(); if (gone || size < WORTH) file.delete() else this@Recordings.why[chat] = why; busy -= file; say() }
    }

    private companion object {
        /** Under half a second there is nothing to write down. */
        const val WORTH = 16_000
    }
}
