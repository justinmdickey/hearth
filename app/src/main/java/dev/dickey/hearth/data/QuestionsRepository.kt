package dev.dickey.hearth.data

import dev.dickey.hearth.model.Asked
import dev.dickey.hearth.model.Question
import dev.dickey.hearth.net.ChatParse
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ChatsException
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the person's answer came to, when it was not simply taken: the server's words, and what was answered instead. */
data class QuestionClosed(val asked: Asked, val message: String, val answer: String?)

/**
 * The questions that wait, of every profile, by question id. [settled] = ids known to wait no longer. [snoozed] = chats the person
 * put away for now. [answering] = question id to the answer that is on its way. [notes] = why an answer did not go; the question
 * still waits. [closed] = settled elsewhere while this phone was answering: shown once, with what was answered.
 * [loaded] = every profile has been asked on this connection, so a question that is not here does not wait.
 */
data class QuestionsState(
    val waiting: Map<String, Asked> = emptyMap(), val settled: Set<String> = emptySet(), val snoozed: Set<String> = emptySet(),
    val answering: Map<String, String> = emptyMap(), val notes: Map<String, String> = emptyMap(), val closed: Map<String, QuestionClosed> = emptyMap(),
    val loaded: Boolean = false,
)

sealed interface AnswerResult {
    /** The server has it (now, or from an earlier try of the same tap). */
    data object Taken : AnswerResult
    /** Another answer, a message, Stop or a delete was first. */
    data class Settled(val closed: QuestionClosed) : AnswerResult
    /** Not taken; the question still waits. */
    data class Failed(val message: String) : AnswerResult
    /** An answer to this question is already on its way. */
    data object Busy : AnswerResult
}

/**
 * Questions that wait for the person. The server has no push the app could hear, so they come the way approvals do: a
 * `chats.changed` names the chat, the question is read, and after every (re)connection every profile is asked.
 *
 * Exactly one answer: an answer to a question always has the same request id. When the reply is lost the same call goes again with
 * it, by itself a few times and again when the person taps the same answer.
 */
class QuestionsRepository(
    private val api: ChatsApi,
    /** True when the server announces questions. Asked once per connection. Throws when it cannot be asked. */
    private val hasQuestions: suspend () -> Boolean,
    /** Every profile of the server that is not archived. */
    private val profiles: suspend () -> List<String>,
    frames: Flow<Frame>,
    connected: Flow<Int>,
    private val scope: CoroutineScope,
    private val retryMs: List<Long> = listOf(700L, 2000L),
) {
    companion object {
        const val OFFLINE = "Couldn\u2019t reach the server. Tap your answer again."
        const val GONE = "That question is gone."
        private const val KEEP = 200
        /** Always the same for one answer to one question, so that a repeat is known as one even when the app was closed in between. */
        fun requestId(question: String, label: String): String = "answer-" + java.util.UUID.nameUUIDFromBytes("$question\n$label".toByteArray())
    }

    private val _state = MutableStateFlow(QuestionsState())
    val state: StateFlow<QuestionsState> = _state.asStateFlow()
    /** One read at a time, in the order asked: an older answer never overwrites a newer one. */
    private val reads = Mutex()

    init {
        // Listening before this returns: a connection that completes right now is not missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { connected.collect { _state.update { it.copy(loaded = false) }; scope.launch { refresh() } } }
        frames.onEach { f -> if (f.type == "chats.changed") onChat(f) }.launchIn(scope)
    }

    private fun onChat(f: Frame) {
        val chat = ChatParse.chat(f.raw.obj("chat"))
        val id = chat?.id ?: f.raw.str("chatId") ?: return
        val mark = chat?.inbox
        _state.update { it.copy(snoozed = if (mark?.snoozed == true) it.snoozed + id else it.snoozed - id) }
        val known = _state.value.waiting.values.firstOrNull { it.q.chatId == id }
        if (mark?.question != true && known == null) return
        val profile = chat?.profileId ?: known?.profile ?: return
        scope.launch { readChat(id, profile) }
    }

    /** Ask every profile. False when the server could not be asked. */
    suspend fun refresh(): Boolean = reads.withLock {
        try {
            if (!hasQuestions()) { _state.update { QuestionsState(settled = it.settled, loaded = true) }; return@withLock true }
            val all = profiles()
            if (all.isEmpty()) return@withLock false
            val now = all.flatMap { p -> api.questions(p).filter { it.waiting }.map { Asked(p, it) } }.associateBy { it.q.id }
            // Whether a chat is snoozed is not in the list, and a snooze can have ended while nobody was listening.
            val marks = now.values.map { it.q.chatId }.distinct().associateWith { c -> try { api.get(c).inbox?.snoozed == true } catch (_: ChatsException) { null } }
            _state.update { old -> old.with(now).copy(loaded = true, snoozed = old.snoozed - marks.filterValues { it == false }.keys + marks.filterValues { it == true }.keys) }
            true
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (_: Exception) { false }
    }

    private suspend fun readChat(chat: String, profile: String) = reads.withLock {
        val list = try { api.questions(profile, chat) } catch (e: ChatsException) { if (e.status == 404 && !e.oldServer) emptyList() else return@withLock }
        _state.update { old -> old.with(old.waiting.filterValues { it.q.chatId != chat } + list.filter { it.waiting }.map { Asked(profile, it) }.associateBy { it.q.id }) }
    }

    /** [now] is all that waits. One this phone has just answered does not come back from a list read before that. */
    private fun QuestionsState.with(now: Map<String, Asked>): QuestionsState {
        val fresh = now.filterKeys { it !in settled }
        val gone = settled + (waiting.keys - fresh.keys)
        return copy(waiting = fresh, settled = if (gone.size > KEEP) gone.toList().takeLast(KEEP).toSet() else gone, notes = notes.filterKeys { it in fresh })
    }

    /** Give [label], one of the question's own answers, once. */
    suspend fun answer(a: Asked, label: String): AnswerResult {
        val id = a.q.id
        var mine = false
        _state.update { s -> mine = id !in s.answering; if (mine) s.copy(answering = s.answering + (id to label), notes = s.notes - id) else s }
        if (!mine) return AnswerResult.Busy
        val request = requestId(id, label)
        try {
            var tries = 0
            while (true) {
                try {
                    api.answerQuestion(id, a.profile, label, request)
                    settle(id, null)
                    return AnswerResult.Taken
                } catch (e: ChatsException) {
                    if (e.offline && tries < retryMs.size) { delay(retryMs[tries++]); continue }
                    val gone = e.status == 404
                    if (gone || e.reason == "already_answered" || e.reason == "already_settled") {
                        val c = QuestionClosed(a, if (gone) GONE else e.message.orEmpty(), e.question?.answer)
                        settle(id, c)
                        return AnswerResult.Settled(c)
                    }
                    val why = if (e.offline) OFFLINE else e.message.orEmpty().ifBlank { "That wasn\u2019t taken" }
                    _state.update { it.copy(notes = it.notes + (id to why)) }
                    return AnswerResult.Failed(why)
                }
            }
        } finally { _state.update { it.copy(answering = it.answering - id) } }
    }

    private fun settle(id: String, closed: QuestionClosed?) = _state.update {
        it.copy(waiting = it.waiting - id, settled = it.settled + id, notes = it.notes - id, closed = if (closed == null) it.closed else it.closed + (id to closed))
    }

    /** The person left the chat: what was said about questions settled elsewhere has been seen. */
    fun seen(chat: String) = _state.update { s -> s.copy(closed = s.closed.filterValues { it.asked.q.chatId != chat }) }
}
