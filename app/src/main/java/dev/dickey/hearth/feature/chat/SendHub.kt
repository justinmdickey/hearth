package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.net.PiHostClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * When the connection comes back, the kept messages of every chat go out, in order per chat, without anyone opening the
 * chat: the ones typed offline, and the ones that were on their way when the app died. A chat with a screen sends its own.
 * It lives exactly as long as the app's connection does: no service, no alarm.
 *
 * While the connection stays up, a chat that still holds something (no answer came, or the server refused for now) is
 * looked at again after [waits], each wait longer than the last. A message older than half an hour never goes by itself.
 */
class SendHub(
    private val ledger: SendLedger, private val client: PiHostClient, private val sessions: SessionsRepository, private val scope: CoroutineScope,
    private val server: () -> String?,
    /** The session a chat runs in now (a chat that changed engine runs in another one). */
    private val sessionOf: (chat: String) -> String = { it },
    /** The screen's rule, for a chat without a screen: its own model cannot answer now, so nothing goes. */
    private val blocked: (chat: String, c: ChatController) -> Boolean = { _, _ -> false },
    /** Asked only after the server refused the chat as unknown: true when the server says for certain that the chat does not exist any more. */
    private val gone: suspend (chat: String) -> Boolean = { false },
    private val waits: List<Long> = listOf(15_000, 30_000, 60_000, 120_000, 300_000, 600_000),
    private val controller: (session: String, chat: String) -> ChatController,
) {
    private val one = Mutex()
    private var again: Job? = null
    private val _note = MutableStateFlow<String?>(null)
    /** One line for the person, said once: something of theirs was removed because it can never be delivered. */
    val note: StateFlow<String?> = _note
    fun noteSeen() { _note.value = null }

    fun start() {
        // Listening before this returns: a connection made right after is not missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { client.connected.collect { quietly { pass(0) } } }
        if (client.isConnected) scope.launch { quietly { pass(0) } }
    }

    private suspend fun quietly(block: suspend () -> Unit) { try { block() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e } }

    /** A pass, and if something is still waiting in a closed chat while the connection holds, the next one after a longer wait. */
    private suspend fun pass(round: Int) {
        flush()
        val here = server() ?: return
        again?.cancel()
        if (!client.isConnected || ledger.chats(here).none { !ledger.isLive(it) }) return
        again = scope.launch { delay(waits[round.coerceAtMost(waits.size - 1)]); if (client.isConnected) quietly { pass(round + 1) } }
    }

    /** One pass over every chat on this server that has something to send and no screen. Only messages written for this server are looked at. */
    suspend fun flush() {
        one.withLock {
            val here = server()
            if (here != null) for (chat in ledger.chats(here)) {
                if (!client.isConnected) break
                if (!ledger.isLive(chat)) quietly { ledger.lock(chat).withLock { settle(chat, here) } }
            }
        }
    }

    private suspend fun settle(chat: String, here: String) {
        // A screen opened for it meanwhile: the chat is the screen's now.
        if (ledger.isLive(chat)) return
        val session = sessionOf(chat)
        val c = controller(session, chat)
        c.prime()
        // The attach brings the conversation up to date and says what became of messages that went out without an answer.
        val attached = c.attach()
        if (!attached) {
            if (!client.isConnected || !c.state.value.failed) return
            val waiting = ledger.of(chat, here).filter { it.state == KeptSend.QUEUE || it.state == KeptSend.FLIGHT }
            if (c.state.value.errorCode == "not_found" && gone(chat)) {
                // The chat does not exist any more: its messages can never be delivered. They go, and the person is told once.
                waiting.forEach { ledger.remove(it.id) }
                if (waiting.isNotEmpty()) _note.value = CHAT_GONE
            } else {
                // The server will not open the chat now. What is too old to go by itself shows as not sent, should the chat come back.
                // (One that went out already stays as it is: it must be asked about first, or a Retry would send it blind.)
                waiting.filter { !it.tried && ledger.tooOld(it) }.forEach { e -> ledger.update(e.id) { it.copy(state = KeptSend.UNSENT) } }
            }
            return
        }
        // Asked again before every message: a screen that opened meanwhile sends for itself, and a model that was switched off gets nothing.
        val run = c.sendKeptLocked(queue = true) { !ledger.isLive(chat) && !blocked(chat, c) }
        if (blocked(chat, c)) ledger.of(chat, here).filter { (it.state == KeptSend.QUEUE || it.state == KeptSend.FLIGHT) && !it.tried && ledger.tooOld(it) }.forEach { e -> ledger.update(e.id) { it.copy(state = KeptSend.UNSENT) } }
        // Nobody is looking at this chat: let go of it again, unless a run is live in it now.
        if (run.went == 0 && client.isConnected && !sessions.isRunning(session)) client.detachUnless(session) { sessions.open.value == session || ledger.isLive(chat) }
    }

    companion object {
        const val CHAT_GONE = "A waiting message was removed: its chat was deleted"
    }
}
