package dev.dickey.hearth.model

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonObject

/** A file the server holds (PROTOCOL.md "Files on a message"): what a message names, and what a message in the chat shows. */
data class SentFile(val id: String, val name: String, val size: Long, val type: String = "") {
    companion object {
        fun of(o: JsonObject?): SentFile? = o?.str("id")?.takeIf { it.isNotBlank() }?.let { SentFile(it, o.str("name")?.takeIf { n -> n.isNotBlank() } ?: "File", o.long("size") ?: 0L, o.str("type").orEmpty()) }
        /** The files of a message in the transcript. */
        fun ofMessage(m: JsonObject): List<SentFile> = m.arr("attachments")?.mapNotNull { of(it as? JsonObject) }.orEmpty()
    }
}

/**
 * A file in the message box. [uploadId] is this phone's id for it: the same id goes on where a broken upload stopped, and its
 * copy on the phone has that name. [sent] is there once the server has announced it, [ready] once all of it arrived.
 * [problem]: why it is not going, in words; [again]: trying again can help.
 */
data class BoxFile(
    val uploadId: String, val name: String, val size: Long, val type: String = "", val profile: String? = null,
    val sent: SentFile? = null, val received: Long = 0, val ready: Boolean = false, val problem: String? = null, val again: Boolean = false,
) {
    val going get() = !ready && problem == null
    val percent: Int get() = if (size <= 0) 0 else (received * 100 / size).toInt().coerceIn(0, 100)
}

/** What the server says about one upload. */
data class Upload(val file: SentFile, val received: Long, val status: String) {
    companion object { fun of(o: JsonObject?): Upload? = SentFile.of(o)?.let { Upload(it, o?.long("received") ?: 0L, o?.str("status").orEmpty()) } }
}

/** What works in one chat, and if not, why (`GET /api/chats/:id/can`). Null: the server does not know the feature. */
data class ChatCan(val files: Can? = null, val again: Can? = null, val sideQuestions: Can? = null) {
    data class Can(val ok: Boolean, val reason: String? = null)
    companion object {
        private fun can(o: JsonObject?) = o?.let { Can(it.bool("ok") == true, it.str("reason")?.takeIf { r -> r.isNotBlank() }) }
        fun of(o: JsonObject) = ChatCan(can(o.obj("files")), can(o.obj("again")), can(o.obj("sideQuestions")))
    }
}

/** What changing one message, or trying it again, would do (`GET /api/chats/:id/again`). [message] says why not. */
data class AgainAsk(val ok: Boolean, val message: String? = null, val text: String = "", val mayHaveChanged: Boolean = false)
