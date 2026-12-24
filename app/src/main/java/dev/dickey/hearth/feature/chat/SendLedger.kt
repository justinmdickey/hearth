package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.net.HJson
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.str
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * One message the person sent, from Send until the server has answered for it. It is on the phone's disk for that long, so
 * Android closing the app loses nothing, and it names the server, the profile, the chat and the session it was written for,
 * so it never goes anywhere else.
 *
 * [state] says where the message is: in the chat's offline queue ([QUEUE]), on its way with no answer yet ([FLIGHT]),
 * back in the message box ([BOX]: only the person sends it again), or shown as "Not sent" because nobody can know whether
 * the server took it ([UNSENT]). [tried]: it went out at least once, so the server may have it; [after] is the last stored
 * entry of the chat at that moment and [ahead] how many messages with the same words were on their way before it.
 *
 * [at] is when it was typed (the phone's clock), [seq] its place among the others. Pictures are not held here: [pics] says
 * how many there are, and [SendLedger.images] reads them when they are needed. [images] only carries them into [SendLedger.put].
 */
data class KeptSend(
    val id: String, val chat: String, val session: String, val server: String, val profile: String? = null,
    val text: String, val images: List<ImageData> = emptyList(), val state: String = FLIGHT,
    val tried: Boolean = false, val after: String? = null, val ahead: Int = 0, val at: Long = 0, val seq: Long = 0, val pics: Int = 0,
    /** It goes over REST, always, and its id counts there only (see [dev.dickey.hearth.data.ReplySender]). */
    val rest: Boolean = false,
) {
    companion object {
        const val QUEUE = "queue"; const val FLIGHT = "flight"; const val BOX = "box"; const val UNSENT = "unsent"
        /** A message older than this never goes out by itself: the person may have moved on. It shows as not sent instead. */
        const val MAX_AGE_MS = 30 * 60_000L
    }
}

/** What became of an attempt to keep a message. */
enum class Kept {
    /** It is on disk (or there is no server to name, and nothing to keep). */
    Yes,
    /** This id was settled already in this run of the app: it is not brought back. */
    Left,
    /** The phone could not write it. Nothing may be sent or emptied on the strength of it. */
    Failed,
}

/** How [KeptSend] is written down. Pure; never throws. */
object KeptCodec {
    fun pack(e: KeptSend): String = buildJsonObject {
        put("id", e.id); put("chat", e.chat); put("session", e.session); put("server", e.server); e.profile?.let { put("profile", it) }
        put("text", e.text); put("state", e.state); put("tried", e.tried); e.after?.let { put("after", it) }; put("ahead", e.ahead); put("at", e.at); put("seq", e.seq)
        if (e.pics > 0) put("pics", e.pics)
        if (e.rest) put("rest", true)
    }.toString()

    /** The pictures of one message, in their own file: written once, read only when the message is shown or sent. */
    fun packPics(images: List<ImageData>): String = JsonArray(images.map { buildJsonObject { put("d", it.base64); put("m", it.mimeType); it.file?.let { f -> put("f", buildJsonObject { put("id", f.id); put("name", f.name); put("size", f.size); put("type", f.type) }) } } }).toString()
    fun unpackPics(text: String): List<ImageData>? = try {
        (HJson.parseToJsonElement(text) as? JsonArray)?.mapNotNull { i -> (i as? JsonObject)?.let { p -> val d = p.str("d"); val m = p.str("m"); if (d == null || m == null) null else ImageData(d, m, dev.dickey.hearth.model.SentFile.of(p["f"] as? JsonObject)) } }
    } catch (_: Exception) { null }

    fun unpack(text: String): KeptSend? {
        try {
            val o = HJson.parseToJsonElement(text) as? JsonObject ?: return null
            val id = o.str("id")?.takeIf { it.isNotBlank() } ?: return null
            val state = o.str("state")?.takeIf { it == KeptSend.QUEUE || it == KeptSend.FLIGHT || it == KeptSend.BOX || it == KeptSend.UNSENT } ?: return null
            val chat = o.str("chat") ?: return null
            val session = o.str("session") ?: return null
            val server = o.str("server") ?: return null
            val body = o.str("text") ?: return null
            return KeptSend(id, chat, session, server, o.str("profile"), body, emptyList(), state, o.bool("tried") == true, o.str("after"), (o.long("ahead") ?: 0L).toInt().coerceAtLeast(0), o.long("at") ?: 0L, o.long("seq") ?: 0L, (o.long("pics") ?: 0L).toInt().coerceAtLeast(0), o.bool("rest") == true)
        } catch (_: Exception) { return null }
    }
}

/**
 * Was a message that went out without an answer taken after all? The conversation says, and only it: the same words can be
 * sent twice on purpose, so a stored message answers for one of ours at most, and the first [KeptSend.ahead] of them belong
 * to the same words sent before. Pure.
 */
object SendCheck {
    enum class Verdict {
        /** Stored, or waiting behind the run: the server has it. */
        Taken,
        /** The server does not have it: it can go again under its id. */
        NotTaken,
        /** It cannot be told: the person decides. */
        Unknown,
    }

    private fun same(a: String, b: String) = a.trim() == b.trim()

    /**
     * [tried] oldest first. [textsAfter] gives the texts of the person's stored messages after an entry id (all of them for
     * null), or null when that entry is no longer in the conversation. [queue] is what the server holds behind the run.
     */
    fun verdicts(tried: List<KeptSend>, textsAfter: (String?) -> List<String>?, queue: List<String>): Map<String, Verdict> {
        val out = LinkedHashMap<String, Verdict>()
        val used = HashMap<String?, MutableList<String>>()
        for (o in tried.asReversed()) {
            val stored = textsAfter(o.after)?.count { same(it, o.text) }
            val waiting = queue.count { same(it, o.text) }
            val seen = waiting + (stored ?: 0)
            val taken = used.getOrPut(o.after) { ArrayList() }
            val claimed = taken.count { same(it, o.text) }
            out[o.id] = when {
                waiting > 0 && seen > o.ahead + claimed -> { taken.add(o.text); Verdict.Taken }
                stored == null -> Verdict.Unknown
                seen > o.ahead + claimed -> { taken.add(o.text); Verdict.Taken }
                // Some are there, but not more than were on their way before it: this one may or may not be among them.
                seen > claimed -> Verdict.Unknown
                else -> Verdict.NotTaken
            }
        }
        return out
    }
}

/**
 * Every [KeptSend] of this phone: in memory (without pictures), and on disk under [dir] as one small file each
 * (`<id>.send`: the text, the addresses, the state) plus, for a message with pictures, one `<id>.pics` beside it that is
 * written once. A change of state rewrites only the small file. The files stay on the phone (the app has no backup) and go
 * when the server has answered. [now] is the phone's clock. The app has one of these; it tidies [dir] when it starts. A
 * second one that only looks (a test reading the disk while the first writes) passes [tidy] false and touches nothing.
 */
class SendLedger(private val dir: File, private val now: () -> Long = { System.currentTimeMillis() }, tidy: Boolean = true) {
    private val all = LinkedHashMap<String, KeptSend>()
    /** Ids that are no longer in any offline queue in this run of the app (answered, or shown as not sent): a screen that still lists one lets go of it. */
    private val left = HashSet<String>()
    /** Ids with a request on the wire right now, or about to be. */
    private val flying: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val live = HashMap<String, Int>()
    private val locks = HashMap<String, kotlinx.coroutines.sync.Mutex>()
    private var clock = 0L
    private val _changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
    /** Counts up whenever a kept message appears, changes or goes: whoever shows them looks again. */
    val changes: kotlinx.coroutines.flow.StateFlow<Long> = _changes
    private fun changed() { _changes.update { it + 1 } }

    init {
        try {
            val files = dir.listFiles().orEmpty()
            // A write that never finished: the file it was to replace is still whole.
            if (tidy) files.filter { it.name.endsWith(".tmp") }.forEach { runCatching { it.delete() } }
            for (f in files.filter { it.name.endsWith(".send") }) {
                if (f.length() == 0L) { if (tidy) runCatching { f.delete() }; continue }
                val e = runCatching { KeptCodec.unpack(f.readText()) }.getOrNull()
                // Not readable, but not empty: it may be someone's message. Set aside, never deleted and never sent.
                if (e == null) { if (tidy) runCatching { f.renameTo(File(dir, f.name + ".bad")) }; continue }
                all[e.id] = e
            }
            all.values.sortedBy { it.seq }.also { l -> all.clear(); l.forEach { all[it.id] = it; clock = maxOf(clock, it.seq) } }
            // Pictures whose message is gone (the app died between the two deletes).
            val bad = dir.listFiles().orEmpty().filter { it.name.endsWith(".bad") }.map { it.name.substringBefore(".send") }.toSet()
            val have = all.keys.map { name(it) }.toSet()
            if (tidy) files.filter { it.name.endsWith(".pics") }.forEach { f -> val base = f.name.removeSuffix(".pics"); if (base !in have && base !in bad) runCatching { f.delete() } }
        } catch (_: Exception) {}
    }

    private fun name(id: String) = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(80)
    private fun file(id: String) = File(dir, name(id) + ".send")
    private fun picsFile(id: String) = File(dir, name(id) + ".pics")
    /** Whole or not at all: written beside, forced to the disk, then moved over the old one. */
    private fun writeWhole(to: File, text: String): Boolean = try {
        dir.mkdirs()
        val tmp = File(dir, to.name + ".tmp")
        java.io.FileOutputStream(tmp).use { o -> o.write(text.toByteArray(Charsets.UTF_8)); o.flush(); o.fd.sync() }
        if (tmp.renameTo(to)) true else { runCatching { tmp.delete() }; false }
    } catch (_: Exception) { false }

    @Synchronized fun all(): List<KeptSend> = all.values.sortedBy { it.seq }
    /** The messages of one chat on one server, oldest first. */
    @Synchronized fun of(chat: String, server: String): List<KeptSend> = all.values.filter { it.chat == chat && it.server == server }.sortedBy { it.seq }
    /** The messages of one chat whatever address they were written for, oldest first. */
    @Synchronized fun ofChat(chat: String): List<KeptSend> = all.values.filter { it.chat == chat }.sortedBy { it.seq }
    @Synchronized fun get(id: String): KeptSend? = all[id]

    /**
     * Keep [e] (new, or changed). Null when the phone could not write it: then nothing is kept in memory either, and the
     * caller must not go on as if it were. Pictures in [e] are written once, to their own file; with pictures this reads and
     * writes megabytes, so the caller is off the main thread.
     */
    fun put(e: KeptSend): KeptSend? {
        // The pictures first and outside the lock: nobody waits for megabytes to reach the disk.
        if (e.images.isNotEmpty() && !picsFile(e.id).exists() && !writeWhole(picsFile(e.id), KeptCodec.packPics(e.images))) return null
        return putSmall(if (e.images.isEmpty()) e else e.copy(images = emptyList(), pics = e.images.size))
    }
    @Synchronized private fun putSmall(e: KeptSend): KeptSend? {
        val kept = e.copy(at = if (e.at > 0) e.at else now(), seq = if (e.seq > 0) e.seq else clock + 1)
        if (!writeWhole(file(kept.id), KeptCodec.pack(kept))) return null
        clock = maxOf(clock, kept.seq); all[kept.id] = kept
        if (kept.state == KeptSend.UNSENT) left.add(kept.id)
        changed()
        return kept
    }
    @Synchronized fun update(id: String, change: (KeptSend) -> KeptSend): KeptSend? = all[id]?.let { putSmall(change(it).copy(id = id, at = it.at, seq = it.seq, pics = it.pics, images = emptyList())) }
    /** The server has answered for it (or the person let it go): off the disk. */
    @Synchronized fun remove(id: String) { left.add(id); if (all.remove(id) != null) { runCatching { file(id).delete() }; runCatching { picsFile(id).delete() }; changed() } }
    @Synchronized fun hasLeft(id: String): Boolean = id in left

    /** The pictures of a kept message, read from the disk now (the caller is off the main thread). Null when it has some and they cannot be read. */
    fun imagesNow(id: String): List<ImageData>? {
        val e = get(id) ?: return emptyList()
        if (e.pics == 0) return emptyList()
        return runCatching { KeptCodec.unpackPics(picsFile(id).readText()) }.getOrNull()?.takeIf { it.size == e.pics }
    }
    suspend fun images(id: String): List<ImageData>? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { imagesNow(id) }

    /** Typed too long ago to go out by itself. A clock that went backwards makes the age unknown, and unknown counts as too old. */
    fun tooOld(e: KeptSend): Boolean = (now() - e.at).let { it < 0 || it > KeptSend.MAX_AGE_MS }

    /** Chats that hold a message shown as not sent: on [server], or written for another address (those never go by themselves). */
    @Synchronized fun notSentChats(server: String?): Set<String> =
        all.values.filter { it.chat.isNotEmpty() && !(it.rest && it.id in flying) && (it.state == KeptSend.UNSENT || (it.server != server && it.state != KeptSend.BOX)) }.map { it.chat }.toSet()

    /**
     * What the offline queue of [chat] holds now, as its screen lists it. A message that already left the queue is not put back;
     * one the screen no longer lists is dropped, unless it is on the wire this moment.
     */
    @Synchronized fun setQueue(chat: String, session: String, server: String, profile: String?, texts: List<String>, ids: List<String>): Boolean {
        val listed = ids.toSet()
        all.values.filter { it.chat == chat && it.server == server && it.state == KeptSend.QUEUE && it.id !in listed && it.id !in flying }.forEach { all.remove(it.id); runCatching { file(it.id).delete() }; changed() }
        var ok = true
        ids.forEachIndexed { i, id ->
            if (id.isBlank() || id in left) return@forEachIndexed
            val old = all[id]
            if (old == null) { if (put(KeptSend(id, chat, session, server, profile, texts.getOrNull(i) ?: return@forEachIndexed, state = KeptSend.QUEUE)) == null) ok = false }
            else if (old.state == KeptSend.FLIGHT || old.state == KeptSend.BOX) { if (put(old.copy(state = KeptSend.QUEUE)) == null) ok = false }
        }
        return ok
    }

    /** Chats on [server] with messages that can go without anyone looking: typed offline, or on their way when the app died. Oldest first; never the new chat. */
    @Synchronized fun chats(server: String): List<String> =
        all.values.filter { it.server == server && it.chat.isNotEmpty() && (it.state == KeptSend.QUEUE || it.state == KeptSend.FLIGHT) }.sortedBy { it.seq }.map { it.chat }.distinct()

    /** A screen (seen or not) is serving [chat]: it sends the chat's messages itself. */
    @Synchronized fun opened(chat: String) { live[chat] = (live[chat] ?: 0) + 1 }
    @Synchronized fun closed(chat: String) { val n = (live[chat] ?: 0) - 1; if (n > 0) live[chat] = n else live.remove(chat) }
    @Synchronized fun isLive(chat: String): Boolean = (live[chat] ?: 0) > 0
    /** One sender per chat at a time: its screen, or the hub when no screen is open. */
    @Synchronized fun lock(chat: String): kotlinx.coroutines.sync.Mutex = locks.getOrPut(chat) { kotlinx.coroutines.sync.Mutex() }

    fun fly(id: String) { flying.add(id) }
    /** False when it is on the wire already. */
    fun tryFly(id: String): Boolean = flying.add(id)
    /** The request ended. One that is still kept shows from now on (a message on the wire does not), so whoever shows them looks again. */
    fun landed(id: String) { if (flying.remove(id) && get(id) != null) changed() }
    fun isFlying(id: String): Boolean = id in flying
}

/** The ledger as one chat's controller sees it: bound to the chat, its session, and the server the connection is for. */
class ChatSends(val ledger: SendLedger, val chat: String, val session: String, private val server: () -> String?, private val profile: () -> String? = { null }) {
    fun serverNow(): String? = server()
    fun mine(): List<KeptSend> = server()?.let { ledger.of(chat, it) }.orEmpty()
    /** Kept for this chat under another address (the server moved, or the person signed in elsewhere): never sent by themselves, shown as not sent. */
    fun foreign(): List<KeptSend> = server().let { s -> ledger.ofChat(chat).filter { it.server != s && it.state != KeptSend.BOX } }
    fun get(id: String): KeptSend? = ledger.get(id)?.takeIf { it.chat == chat && it.server == server() }
    /** On disk before anything else happens to it. With pictures the caller is off the main thread. */
    fun keep(id: String, text: String, images: List<ImageData>): Kept {
        val s = server() ?: return Kept.Yes
        val was = ledger.get(id)
        // An id that was settled (answered, found in the conversation, let go) is never brought back: sending it again would be a second message.
        if (was == null) return if (ledger.hasLeft(id)) Kept.Left else if (ledger.put(KeptSend(id, chat, session, s, profile(), text, images, KeptSend.FLIGHT)) != null) Kept.Yes else Kept.Failed
        // One that was back in the box or in the offline queue is on its way again (what is known about it stays).
        if (was.state == KeptSend.BOX || was.state == KeptSend.QUEUE) return if (ledger.put(was.copy(state = KeptSend.FLIGHT)) != null) Kept.Yes else Kept.Failed
        return Kept.Yes
    }
    /** The request is about to be written to the socket: from now on the server may have the message. A second try keeps what the first one noted. */
    fun goingOut(id: String, text: String, images: List<ImageData>, session: String, after: String?, ahead: Int) {
        val s = server() ?: return
        if (ledger.get(id) == null && ledger.hasLeft(id)) return
        val was = ledger.get(id) ?: KeptSend(id, chat, session, s, profile(), text, images, KeptSend.FLIGHT)
        ledger.put(if (was.tried) was else was.copy(session = session, tried = true, after = after, ahead = ahead))
    }
    fun setQueue(texts: List<String>, ids: List<String>): Boolean = server()?.let { ledger.setQueue(chat, session, it, profile(), texts, ids) } ?: true
    /** At most one message is back in the box: the one whose id the box remembers. */
    fun dropBoxed(except: String?) = mine().filter { it.state == KeptSend.BOX && it.id != except }.forEach { ledger.remove(it.id) }
}
