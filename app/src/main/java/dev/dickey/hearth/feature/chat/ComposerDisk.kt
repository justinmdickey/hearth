package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.projects.DraftStore
import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a chat's message box held: the typed text and the messages typed offline that still wait to go, each with the one
 * command id it keeps for its whole life ([ids], beside [outbox]). [failed]: the text of a send the server never took, and its id.
 */
data class ComposerKept(val text: String = "", val outbox: List<String> = emptyList(), val ids: List<String> = emptyList(), val failed: Pair<String, String>? = null)

/**
 * One command id per message, for its whole life. The server runs an id once and answers a repeat as done, so a message that
 * is sent again because no answer came (a retry, a resend, the offline queue going out) must carry the id it had, and a message
 * that is new must never borrow one. Pure, but for [newId].
 */
object SendIds {
    fun newId(): String = "m-" + java.util.UUID.randomUUID()
    /** One id per waiting message; one written before ids were kept gets its id now. */
    fun ids(s: ComposerState): List<String> = s.outbox.indices.map { i -> s.outboxIds.getOrNull(i)?.takeIf { it.isNotBlank() } ?: newId() }
    fun settled(s: ComposerState): ComposerState = if (s.outboxIds.size == s.outbox.size && s.outboxIds.none { it.isBlank() }) s else s.copy(outboxIds = ids(s))
    fun add(s: ComposerState, text: String, id: String = newId()): ComposerState = settled(s).let { it.copy(outbox = it.outbox + text, outboxIds = it.outboxIds + id) }
    fun addFirst(s: ComposerState, text: String, id: String): ComposerState = settled(s).let { it.copy(outbox = listOf(text) + it.outbox, outboxIds = listOf(id) + it.outboxIds) }
    /** Without the waiting message that has [id] (not "the first one": the list may have changed while it was being sent). */
    fun without(s: ComposerState, id: String): ComposerState = settled(s).let { st ->
        val i = st.outboxIds.indexOf(id)
        if (i < 0) st else st.copy(outbox = st.outbox.filterIndexed { n, _ -> n != i }, outboxIds = st.outboxIds.filterIndexed { n, _ -> n != i })
    }
    /**
     * The id for a message about to go: the one of the send that failed, when this is that message again (the same words and
     * pictures, sent again by hand); otherwise a new one.
     */
    fun forSend(failed: FailedSend?, text: String, images: List<dev.dickey.hearth.model.ImageData>): String =
        failed?.takeIf { it.text == text && it.images == images }?.id ?: newId()
}

/** A send the server never took (refused, offline, or no answer in time): sent again unchanged, it goes with the same id. */
data class FailedSend(val text: String, val images: List<dev.dickey.hearth.model.ImageData>, val id: String)

/** How [ComposerKept] is written down. Pure. */
object ComposerKeep {
    fun pack(outbox: List<String>, ids: List<String> = emptyList(), failed: Pair<String, String>? = null): String? =
        if (outbox.isEmpty() && failed == null) null else kotlinx.serialization.json.buildJsonObject {
            put("o", JsonArray(outbox.mapIndexed { i, t -> kotlinx.serialization.json.buildJsonObject { put("t", JsonPrimitive(t)); ids.getOrNull(i)?.takeIf { it.isNotBlank() }?.let { put("id", JsonPrimitive(it)) } } }))
            failed?.let { (t, id) -> put("f", kotlinx.serialization.json.buildJsonObject { put("t", JsonPrimitive(t)); put("id", JsonPrimitive(id)) }) }
        }.toString()

    fun unpack(packed: String?): List<String> = unpackAll(packed).outbox

    /** Reads what [pack] wrote, and the plain list of texts an earlier build wrote (those get their ids when the chat opens). Never throws. */
    fun unpackAll(packed: String?): ComposerKept = try {
        fun text(e: kotlinx.serialization.json.JsonElement?) = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
        when (val root = packed?.let { HJson.parseToJsonElement(it) }) {
            is JsonArray -> root.mapNotNull { text(it)?.takeIf { t -> t.isNotBlank() } }.let { ComposerKept(outbox = it, ids = it.map { "" }) }
            is kotlinx.serialization.json.JsonObject -> {
                val rows = (root["o"] as? JsonArray).orEmpty().mapNotNull { (it as? kotlinx.serialization.json.JsonObject)?.let { o -> text(o["t"])?.takeIf { t -> t.isNotBlank() }?.let { t -> t to text(o["id"]).orEmpty() } } }
                val f = (root["f"] as? kotlinx.serialization.json.JsonObject)?.let { o -> text(o["t"])?.let { t -> text(o["id"])?.takeIf { it.isNotBlank() }?.let { id -> t to id } } }
                ComposerKept(outbox = rows.map { it.first }, ids = rows.map { it.second }, failed = f)
            }
            else -> ComposerKept()
        }
    } catch (_: Exception) { ComposerKept() }

    /** What the box shows when a chat opens: text already there (carried over an engine switch) wins over the copy on disk; waiting messages are never dropped or doubled, and each keeps its id. */
    fun restore(now: ComposerState, kept: ComposerKept): ComposerState {
        val base = SendIds.settled(now)
        val add = kept.outbox.indices.filter { i -> kept.ids.getOrNull(i).orEmpty().let { id -> if (id.isNotBlank()) id !in base.outboxIds else kept.outbox[i] !in base.outbox } }
        return SendIds.settled(base.copy(text = if (now.text.isEmpty() && now.attachments.isEmpty()) kept.text else now.text,
            outbox = base.outbox + add.map { kept.outbox[it] }, outboxIds = base.outboxIds + add.map { kept.ids.getOrNull(it).orEmpty() }))
    }
}

/** The message box of each chat, on the phone's disk: closing the app, or Android closing it, loses nothing that was typed. */
class ComposerDisk(private val drafts: DraftStore) {
    private fun key(chat: String) = "composer-" + chat.ifEmpty { "new" }
    fun load(chat: String): ComposerKept = drafts.load(key(chat))?.let { ComposerKeep.unpackAll(it.version).copy(text = it.text) } ?: ComposerKept()
    fun save(chat: String, text: String, outbox: List<String>, ids: List<String> = emptyList(), failed: Pair<String, String>? = null) {
        if (text.isEmpty() && outbox.isEmpty() && failed == null) drafts.clear(key(chat)) else drafts.save(key(chat), text, ComposerKeep.pack(outbox, ids, failed))
    }
    /**
     * 1.29.1 kept each chat's offline queue beside its typed text. They all move to [ledger] in one go (not only when a chat
     * is opened), so that the queue of a chat nobody opens goes out too. A message keeps its id; when it was typed is taken
     * from when its file was last written, so an old one does not go by itself. Safe to run at every start: a moved queue is
     * gone from here. Reads and writes small files: not on the main thread.
     */
    fun moveQueues(ledger: SendLedger, server: String, sessionOf: (chat: String) -> String, profileOf: (chat: String) -> String?): Int {
        var moved = 0
        for ((key, written) in drafts.keys("composer-")) {
            val chat = key.removePrefix("composer-").let { if (it == "new") "" else it }
            val kept = load(chat)
            // One without an id (older than 1.29) is given its id by the chat's own screen when it opens.
            val rows = kept.outbox.indices.filter { kept.ids.getOrNull(it).orEmpty().isNotBlank() }
            if (rows.isEmpty()) continue
            var ok = true
            for (i in rows) {
                val id = kept.ids[i]
                if (ledger.get(id) != null || ledger.hasLeft(id)) continue
                if (ledger.put(KeptSend(id, chat, sessionOf(chat), server, profileOf(chat), kept.outbox[i], state = KeptSend.QUEUE, at = written.coerceAtLeast(1))) == null) ok = false else moved++
            }
            // Only what is safely in the new place leaves the old one.
            if (ok) kept.outbox.indices.filter { it !in rows }.let { rest -> save(chat, kept.text, rest.map { kept.outbox[it] }, rest.map { kept.ids.getOrNull(it).orEmpty() }, kept.failed) }
        }
        return moved
    }
}

/** 1.29: the session a chat's screen listens to, and how often the chat changed engine. */
data class ChatSeat(val session: String, val switches: Int = 0)

/** Which session a chat's screen listens to, and which view model serves it. Pure. */
object ChatSeats {
    /**
     * The chat list says where a chat runs now. For a moment it may not know the chat (the list is being read again, or the app
     * started offline): then the last answer stands, else the one saved beside the chat's copy on the phone, else the chat's own id.
     */
    fun seat(id: String, listed: ChatSummary?, last: ChatSeat?, saved: Map<String, String>): ChatSeat =
        listed?.let { ChatSeat(it.sessionId.ifEmpty { id }, it.engineSwitches) }
            ?: last
            ?: saved["session"]?.takeIf { it.isNotBlank() }?.let { ChatSeat(it, saved["switches"]?.toIntOrNull() ?: 1) }
            ?: ChatSeat(id)

    /** One view model per chat and session. [turn] counts the sessions this screen has let go of, so a let-go one is never handed back. */
    fun key(id: String, seat: ChatSeat, turn: Int): String =
        if (id.isEmpty()) "draft" else if (seat.session == id && seat.switches == 0 && turn == 0) id else "$id@${seat.session}#${seat.switches}.$turn"

    const val NOT_SENT = "Not sent. Pick another model first."
}
