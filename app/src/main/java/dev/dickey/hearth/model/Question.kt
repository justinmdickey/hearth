package dev.dickey.hearth.model

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A question the agent asked and waits for (PROTOCOL.md "Questions"). The turn has ended; nothing is held open and nothing answers
 * by itself. Never an approval. [answers] are the labels exactly as the server takes them. [status]: pending, answered, replied,
 * stopped, dismissed or gone.
 */
data class Question(
    val id: String, val chatId: String, val question: String, val answers: List<String>, val createdAt: Long = 0L,
    val status: String = PENDING, val answer: String? = null, val settledAt: Long? = null,
) {
    val waiting get() = status == PENDING
    companion object { const val PENDING = "pending" }
}

/** A question together with the profile its chat is in: every call names it. */
data class Asked(val profile: String, val q: Question)

object QuestionParse {
    /** Null when there is nothing to ask in it: the app then says only that the chat needs the person. */
    fun one(o: JsonObject?): Question? {
        o ?: return null
        val text = o.str("question")?.takeIf { it.isNotBlank() } ?: return null
        return Question(
            o.str("id")?.takeIf { it.isNotBlank() } ?: return null, o.str("chatId")?.takeIf { it.isNotBlank() } ?: return null, text,
            o.arr("answers")?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf { s -> s.isNotBlank() } }?.distinct().orEmpty(),
            o.long("createdAt") ?: 0L, o.str("status") ?: Question.PENDING, o.str("answer"), o.long("settledAt"),
        )
    }
    fun list(o: JsonObject): List<Question> = o.arr("questions")?.mapNotNull { one(it as? JsonObject) }.orEmpty()
}
