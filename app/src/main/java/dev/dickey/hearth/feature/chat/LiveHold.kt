package dev.dickey.hearth.feature.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Something that listens to the microphone until it is told to stop. */
interface LiveCall { fun end() }

/**
 * Who may listen in live chat. One call in the whole app, and only while the screen of its chat is there: a chat stays in memory after
 * it is left, so without this its call would go on hearing the room with nothing on screen to say so. Used on the main thread;
 * [end] also from a service.
 */
class LiveHold(private val scope: CoroutineScope, private val graceMs: Long = GRACE_MS, private val onEnd: () -> Unit = {}) {
    private var held: LiveCall? = null
    private var turn = 0

    /** [call] is about to listen: any other one stops first. */
    @Synchronized fun take(call: LiveCall) {
        val other = held
        held = call; turn++
        if (other != null && other !== call) other.end()
    }

    @Synchronized fun has(call: LiveCall) = held === call

    /** The screen of [call]'s chat is there (again, after the phone was turned). */
    @Synchronized fun shown(call: LiveCall) { if (held === call) turn++ }

    /** The screen of [call]'s chat has gone. [turning]: only to be built again, so it gets a moment to come back. */
    fun gone(call: LiveCall, turning: Boolean) {
        val mine = synchronized(this) { if (held === call) turn else null }
        if (mine == null) { call.end(); return }
        if (!turning) { end(); return }
        scope.launch { delay(graceMs); if (synchronized(this@LiveHold) { held === call && turn == mine }) end() }
    }

    /** Hang up, whoever it is. */
    fun end() {
        val call = synchronized(this) { held.also { held = null; turn++ } } ?: return
        call.end(); onEnd()
    }

    companion object { const val GRACE_MS = 3_000L }
}
