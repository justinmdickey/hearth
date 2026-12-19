package dev.dickey.hearth.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface ChecksApi {
    suspend fun checks(session: String): Map<String, List<Boolean>>
    suspend fun putCheck(session: String, entry: String, list: Int, index: Int, checked: Boolean)
}

/**
 * Checklist ticks of one conversation, saved on the server beside the message (so they survive the app and show on any phone).
 * A tick shows at once and is queued if the server can't be reached; the queue is sent on the next [load].
 */
class ChecksStore(private val api: ChecksApi?, private val session: String, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow<Map<String, List<Boolean>>>(emptyMap())
    val state: StateFlow<Map<String, List<Boolean>>> = _state.asStateFlow()
    private data class Op(val entry: String, val list: Int, val index: Int, val checked: Boolean)
    private val queue = ArrayList<Op>()
    private val lock = Mutex()

    /** Whether item [index] of list [list] in message [entry] is ticked; [initial] is what the Markdown said. */
    fun isChecked(entry: String?, list: Int, index: Int, initial: Boolean): Boolean = entry?.let { _state.value["$it:$list"]?.getOrNull(index) } ?: initial

    /** Fetch the saved ticks (after sending what was queued). */
    suspend fun load() {
        val a = api ?: return
        lock.withLock {
            flush(a)
            try {
                val server = a.checks(session)
                // what is still queued wins over what the server said
                _state.value = server.toMutableMap().also { m -> queue.forEach { applyTo(m, it, server) } }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
        }
    }

    fun set(entry: String, list: Int, index: Int, checked: Boolean, total: Int, initial: List<Boolean>) {
        val op = Op(entry, list, index, checked)
        _state.update { cur -> cur.toMutableMap().also { m ->
            val base = m["$entry:$list"] ?: initial
            m["$entry:$list"] = List(maxOf(total, base.size)) { i -> if (i == index) checked else base.getOrNull(i) ?: initial.getOrNull(i) ?: false }
        } }
        val a = api ?: return
        scope.launch {
            lock.withLock {
                queue.removeAll { it.entry == entry && it.list == list && it.index == index }
                queue += op
                flush(a)
            }
        }
    }

    private fun applyTo(m: MutableMap<String, List<Boolean>>, op: Op, server: Map<String, List<Boolean>>) {
        val base = m["${op.entry}:${op.list}"] ?: _state.value["${op.entry}:${op.list}"] ?: emptyList()
        m["${op.entry}:${op.list}"] = List(maxOf(base.size, op.index + 1)) { i -> if (i == op.index) op.checked else base.getOrNull(i) ?: false }
    }

    private suspend fun flush(a: ChecksApi) {
        while (queue.isNotEmpty()) {
            val op = queue.first()
            try { a.putCheck(session, op.entry, op.list, op.index, op.checked); queue.removeAt(0) }
            catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; return }     // stays queued
        }
    }

    val pending: Int get() = queue.size
}
