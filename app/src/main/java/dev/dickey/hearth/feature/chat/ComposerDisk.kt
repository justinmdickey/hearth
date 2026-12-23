package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.projects.DraftStore
import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** What a chat's message box held: the typed text and the messages typed offline that still wait to go. */
data class ComposerKept(val text: String = "", val outbox: List<String> = emptyList())

/** How [ComposerKept] is written down. Pure. */
object ComposerKeep {
    fun pack(outbox: List<String>): String? = if (outbox.isEmpty()) null else JsonArray(outbox.map { JsonPrimitive(it) }).toString()
    fun unpack(packed: String?): List<String> = try {
        packed?.let { p -> (HJson.parseToJsonElement(p) as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { v -> v.isString }?.content?.takeIf { t -> t.isNotBlank() } } }.orEmpty()
    } catch (_: Exception) { emptyList() }

    /** What the box shows when a chat opens: text already there (carried over an engine switch) wins over the copy on disk; waiting messages are never dropped or doubled. */
    fun restore(now: ComposerState, kept: ComposerKept): ComposerState =
        now.copy(text = if (now.text.isEmpty() && now.attachments.isEmpty()) kept.text else now.text, outbox = now.outbox + kept.outbox.filter { it !in now.outbox })
}

/** The message box of each chat, on the phone's disk: closing the app, or Android closing it, loses nothing that was typed. */
class ComposerDisk(private val drafts: DraftStore) {
    private fun key(chat: String) = "composer-" + chat.ifEmpty { "new" }
    fun load(chat: String): ComposerKept = drafts.load(key(chat))?.let { ComposerKept(it.text, ComposerKeep.unpack(it.version)) } ?: ComposerKept()
    fun save(chat: String, text: String, outbox: List<String>) {
        if (text.isEmpty() && outbox.isEmpty()) drafts.clear(key(chat)) else drafts.save(key(chat), text, ComposerKeep.pack(outbox))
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
