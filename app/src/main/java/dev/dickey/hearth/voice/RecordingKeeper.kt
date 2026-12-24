package dev.dickey.hearth.voice

import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * No recording outlives its chat or the connection to a server: nobody could reach it, and it is somebody's voice. Another address is
 * no reason, the same server often gets one: after connecting, a chat that server does not know loses its recordings.
 */
class RecordingKeeper(
    private val recordings: Recordings,
    private val address: Flow<String?>,
    private val frames: Flow<Frame>,
    private val connected: Flow<Int>,
    /** Is this chat still there? Null = can't be said now. */
    private val there: suspend (chat: String) -> Boolean?,
    private val scope: CoroutineScope,
    /** A deleted chat comes back with Undo: longer than that is offered. */
    private val undoMs: Long = 30_000,
) {
    fun start() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { address.distinctUntilChanged().collect { if (it == null) recordings.forgetAll() } }
        // Deleted while this phone was away.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { connected.collect { scope.launch { recordings.chats().forEach { look(it) } } } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { frames.collect(::on) }
    }

    private fun on(f: Frame) {
        if (f.type != "chats.changed") return
        val id = f.raw.str("chatId") ?: f.raw.obj("chat")?.str("id") ?: return
        when (f.raw.str("change")) {
            "purged" -> recordings.forget(id)
            "deleted" -> scope.launch { delay(undoMs); look(id) }
        }
    }

    private suspend fun look(chat: String) { if (chat in recordings.chats() && there(chat) == false) recordings.forget(chat) }
}
