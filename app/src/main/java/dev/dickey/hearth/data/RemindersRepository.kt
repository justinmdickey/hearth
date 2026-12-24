package dev.dickey.hearth.data

import dev.dickey.hearth.net.ChatParse
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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

/** The `reminder` of a chat: the newest one that was not seen yet. [at] = when it came, [due] = when it was meant to; epoch ms. */
data class Reminder(val text: String, val at: Long, val due: Long = at, val late: Boolean = false)

/** A reminder that waits in [chat]. [snoozed]: the person put the chat away for now. */
data class WaitingReminder(val chat: ChatSummary, val reminder: Reminder, val snoozed: Boolean) {
    /** One reminder of one chat, also after a restart. */
    val key get() = "${chat.id}@${reminder.at}"
}

/** By chat id. [loaded] = every profile has been asked on this connection, so one that is not here does not wait. */
data class RemindersState(val waiting: Map<String, WaitingReminder> = emptyMap(), val loaded: Boolean = false)

/**
 * Reminders that came, of every profile (PROTOCOL.md "Reminders"). They arrive with `chats.changed`, which is sent once: after
 * every (re)connection the Inbox of each profile is read for those that came meanwhile.
 */
class RemindersRepository(
    private val api: ChatsApi,
    /** True when the server announces reminders. Throws when it cannot be asked. */
    private val hasReminders: suspend () -> Boolean,
    /** Every profile of the server that is not archived. */
    private val profiles: suspend () -> List<String>,
    frames: Flow<Frame>,
    connected: Flow<Int>,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(RemindersState())
    val state: StateFlow<RemindersState> = _state.asStateFlow()
    private val reads = Mutex()
    /** Chats that said something while the lists were being read: what they said is newer. */
    private val heard = HashSet<String>()

    init {
        // Listening before this returns: a connection that completes right now is not missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { connected.collect { _state.update { it.copy(loaded = false) }; scope.launch { refresh() } } }
        frames.onEach { f -> if (f.type == "chats.changed") onChat(f) }.launchIn(scope)
    }

    private fun waits(c: ChatSummary?): WaitingReminder? = c?.reminder?.takeIf { c.deletedAt == null }?.let { WaitingReminder(c, it, c.inbox?.snoozed == true) }

    private fun onChat(f: Frame) {
        val chat = ChatParse.chat(f.raw.obj("chat"))
        val id = chat?.id ?: f.raw.str("chatId") ?: return
        synchronized(heard) {
            heard += id
            _state.update { s -> s.copy(waiting = waits(chat)?.let { s.waiting + (id to it) } ?: (s.waiting - id)) }
        }
    }

    suspend fun refresh(): Boolean = reads.withLock {
        synchronized(heard) { heard.clear() }
        try {
            val all = if (!hasReminders()) emptyList() else profiles().ifEmpty { return@withLock false }.flatMap { p -> api.inbox(p).items.mapNotNull { waits(it.chat) } }
            synchronized(heard) { _state.update { s -> RemindersState(all.filter { it.chat.id !in heard }.associateBy { it.chat.id } + s.waiting.filterKeys { it in heard }, loaded = true) } }
            true
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (_: Exception) { false }
    }
}
