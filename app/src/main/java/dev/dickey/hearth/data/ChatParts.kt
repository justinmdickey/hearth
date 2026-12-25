package dev.dickey.hearth.data

import dev.dickey.hearth.feature.chat.HandoffLogic
import dev.dickey.hearth.model.ChatSessions
import dev.dickey.hearth.model.Handoff
import dev.dickey.hearth.model.TimelinePage
import dev.dickey.hearth.model.Topic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject

/**
 * 1.29: the parts of a chat that changed engine. The chat runs in one session at a time; the ones it left are read-only and are shown
 * folded above it, and each change has a handoff that says what the next engine was given.
 */
class ChatParts(
    private val sessions: suspend (chatId: String) -> ChatSessions,
    /** The saved entries of a session, read from the server (attach, read, let go). Throws when it cannot. */
    private val read: suspend (sessionId: String) -> List<JsonObject>,
    private val cache: TranscriptCache?,
) {
    private val _state = MutableStateFlow<Map<String, ChatSessions>>(emptyMap())
    val state: StateFlow<Map<String, ChatSessions>> = _state.asStateFlow()

    /** The server just answered a switch: the card can be drawn before the history is read again. */
    fun switched(chatId: String, h: Handoff) = _state.update { m ->
        val cur = m[chatId] ?: ChatSessions(emptyList(), emptyList())
        m + (chatId to cur.copy(handoffs = cur.handoffs.filter { it.id != h.id } + h))
    }

    /** Read the chat's history. Null when the server could not be asked; what was known stays. */
    suspend fun load(chatId: String): ChatSessions? = try {
        val s = sessions(chatId)
        // A switch answered a moment ago may be newer than this list.
        _state.update { m -> m + (chatId to s.copy(handoffs = s.handoffs + (m[chatId]?.handoffs.orEmpty().filter { h -> s.handoffs.none { it.id == h.id } }))) }
        _state.value[chatId]
    } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }

    /** The earlier parts of [chatId] as folded topics above the session [active]; null when the chat has none or the server could not say. */
    suspend fun earlier(chatId: String, active: String): TimelinePage? {
        val s = load(chatId) ?: _state.value[chatId] ?: return null
        val ids = HandoffLogic.earlier(s, active)
        if (ids.isEmpty()) return null
        return TimelinePage(ids.map { sid ->
            val fresh = try { read(sid).also { cache?.save(sid, it.takeLast(600)) } } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
            val entries = fresh ?: cache?.load(sid).orEmpty()
            Topic(sid, null, HandoffLogic.earlierTitle(s, sid) + if (fresh == null && entries.isEmpty()) " · " + dev.dickey.hearth.feature.chat.WholeChat.NOT_LOADED else "", entries = entries)
        }, null)
    }
}
