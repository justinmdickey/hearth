package dev.dickey.hearth.model

import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonObject

/** Something asked about a chat without adding it to the chat (PROTOCOL.md "Ask on the side"). [error] is a sentence for the person. */
data class SideQuestion(
    val id: String, val chatId: String, val question: String, val status: String = RUNNING, val answer: String = "", val cut: Boolean = false,
    val error: String? = null, val at: Long = 0, val becameChat: String? = null,
) {
    val running get() = status == RUNNING
    val done get() = status == "done"
    companion object {
        const val RUNNING = "running"
        fun of(o: JsonObject?): SideQuestion? {
            val id = o?.str("id")?.takeIf { it.isNotBlank() } ?: return null
            // A state this version does not know is not shown as an answer.
            val status = o.str("status").let { if (it == RUNNING || it == "done") it else "failed" }
            return SideQuestion(id, o.str("chatId").orEmpty(), o.str("question").orEmpty(), status, o.str("answer").orEmpty(), o.bool("cut") == true, o.str("error")?.takeIf { it.isNotBlank() }, o.long("at") ?: 0L, o.str("becameChat")?.takeIf { it.isNotBlank() })
        }
    }
}
