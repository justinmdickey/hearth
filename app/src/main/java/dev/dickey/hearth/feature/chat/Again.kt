package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.model.AgainAsk
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ChatsException
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.MemoryBlockStore
import dev.dickey.hearth.ui.components.HDialog
import dev.dickey.hearth.ui.components.HField
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One message being changed ([change]) or tried again. [ask] is null until the server said what it would do. */
data class AgainUi(val message: String, val change: Boolean, val ask: AgainAsk? = null, val text: String = "", val sending: Boolean = false, val problem: String? = null)

/** Asks the server what a change would do, then sends it. Nothing goes out before the person said so where files may have changed. */
class Again(private val scope: CoroutineScope, private val profile: () -> String?, private val api: ChatsApi, private val chat: String, private val notice: (String) -> Unit) {
    private val _ui = MutableStateFlow<AgainUi?>(null)
    val ui: StateFlow<AgainUi?> = _ui.asStateFlow()
    /** Words typed for a message whose sheet was swiped away: they are there again when it opens. */
    private val drafts = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** The id a text of a message went out under: the same words again are the same request, other words another one. */
    private val ids = java.util.concurrent.ConcurrentHashMap<Pair<String, String?>, String>()

    fun open(message: String, change: Boolean) {
        if (_ui.value != null) return
        val p = profile() ?: return
        _ui.value = AgainUi(message, change)
        scope.launch {
            val ask = try { api.againAsk(chat, p, message) } catch (e: ChatsException) { AgainAsk(false, e.message) }
            if (_ui.value?.message != message) return@launch
            if (!ask.ok) { close(); notice(ask.message ?: "That can\u2019t be done now"); return@launch }
            _ui.update { it?.takeIf { u -> u.message == message }?.copy(ask = ask, text = drafts[message] ?: ask.text) }
            if (!change && !ask.mayHaveChanged) send()
        }
    }

    fun text(t: String) { _ui.value?.let { drafts[it.message] = t }; _ui.update { it?.copy(text = t, problem = null) } }
    /** Cancel lets go of what was typed; [close] keeps it. */
    fun cancel() { _ui.value?.let { drafts.remove(it.message) }; close() }
    fun close() { _ui.value = null }

    fun send() {
        val u = _ui.value ?: return
        val ask = u.ask ?: return
        val p = profile() ?: return
        val now = u.copy(sending = true, problem = null)
        if (u.sending || !_ui.compareAndSet(u, now)) return
        // Unchanged words go as "the same message", so the server keeps it exactly as it was.
        val words = u.text.trim().takeIf { u.change && it != ask.text.trim() }
        val id = ids.getOrPut(u.message to words) { SendIds.newId() }
        scope.launch {
            try { api.again(chat, p, u.message, id, words); closeFor(u.message) }
            catch (e: CancellationException) { throw e }
            catch (e: ChatsException) {
                // Refused is an answer; no answer may mean it went. Either way the words stay where the person sees them.
                val line = if (e.offline) AgainLogic.LOST else e.message ?: "That can\u2019t be done now"
                if (!u.change && !ask.mayHaveChanged && !e.offline) { closeFor(u.message); notice(line) }
                else _ui.update { it?.takeIf { x -> x.message == u.message }?.copy(sending = false, problem = line) ?: it }
            }
        }
    }

    private fun closeFor(message: String) { drafts.remove(message); _ui.update { it?.takeIf { u -> u.message != message } } }

    /** A version of the message that is open here is in the chat already. */
    fun arrived(rewinds: Collection<Rewind>) {
        val open = _ui.value?.message ?: return
        if (rewinds.any { r -> (r.items.firstOrNull() as? UserItem)?.entryId == open }) closeFor(open)
    }
}

@Composable
fun AgainHost(u: AgainUi, onText: (String) -> Unit, onSend: () -> Unit, onClose: () -> Unit, onCancel: () -> Unit) {
    val ask = u.ask ?: return
    if (u.change) HSheet(onClose) { ChangeContent(u, onText, onSend, onCancel) }
    // Without a question to ask, a try goes at once; the dialog shows only when no answer came.
    else if (ask.mayHaveChanged || u.problem != null) HDialog(
        "Try again?", onClose, text = u.problem ?: AgainLogic.STAYS,
        confirm = { TextAction(AgainLogic.RETRY, onSend, enabled = !u.sending) },
    )
}

@Composable
fun ChangeContent(u: AgainUi, onText: (String) -> Unit, onSend: () -> Unit, onCancel: () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(AgainLogic.CHANGE, style = HearthType.title, color = c.text, modifier = Modifier.semantics { heading() })
        HField(u.text, onText, "Message", Modifier.heightIn(max = 280.dp), singleLine = false, minLines = 3, enabled = !u.sending)
        if (u.ask?.mayHaveChanged == true) Text(AgainLogic.STAYS, style = HearthType.body, color = c.textSecondary)
        u.problem?.let { Text(it, style = HearthType.body, color = c.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextAction("Cancel", onCancel, color = c.textSecondary)
            // An empty box is fine only for a message that had no words (pictures or files alone).
            PillButton(AgainLogic.CHANGE_SEND, onSend, enabled = !u.sending && (u.text.isNotBlank() || u.ask?.text.isNullOrBlank()))
        }
    }
}

/** The versions of [m] before the one in the chat. Only to read. */
@Composable
fun VersionsSheet(m: UserItem, rewinds: Map<String, Rewind>, start: Int? = null, want: String? = null, onClose: () -> Unit) {
    val older = remember(m, rewinds) { AgainLogic.older(m, rewinds) }
    val open = LocalOpenChat.current
    // A link to an older chat opens behind the sheet: it goes first.
    if (older.isNotEmpty()) HSheet(onClose) { CompositionLocalProvider(LocalOpenChat provides { onClose(); open(it) }) { VersionsContent(older, m.version, start, want) } }
}

@Composable
fun VersionsContent(older: List<List<ChatItem>>, of: Int, start: Int? = null, /** The message to land on. */ want: String? = null) {
    val c = Hearth.colors
    var at by remember { mutableStateOf((start ?: older.lastIndex).coerceIn(0, older.lastIndex)) }
    // The oldest ones may not be on this phone: the numbers count back from the version in the chat.
    val first = of - older.size
    val rows = remember(older, at) { ChatLogic.rows(Transcript(items = older[at]), null).filter { it is Row.Message || it is Row.Working || it is Row.Note } }
    val place = remember { want?.let { ChatLogic.place(it, rows, emptySet()) } }
    var steps by remember(at) { mutableStateOf((place as? ChatLogic.Place.Step)?.takeIf { at == start }?.let { StepsOpen(rows[it.row] as Row.Working, it.item) }) }
    // The head is the first item of the list.
    val list = androidx.compose.foundation.lazy.rememberLazyListState(when (place) { is ChatLogic.Place.At -> place.row + 1; is ChatLogic.Place.Step -> place.row + 1; else -> 0 }.takeIf { it > 1 } ?: 0)
    val was = LocalReplyEnv.current
    val env = remember(was) { was.copy(readOnly = true, send = {}, checks = null, devices = null, blocks = MemoryBlockStore(), focusEntry = null) }
    CompositionLocalProvider(LocalReplyEnv provides env) {
        steps?.let { StepsSheet(it, it.group, 0L) { steps = null } }
        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp), state = list, contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item(key = "head") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                        Text("Older version", style = HearthType.title, color = c.text, modifier = Modifier.semantics { heading() })
                        Text(AgainLogic.label(first + at, of), style = HearthType.body, color = c.textSecondary, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                    if (older.size > 1) {
                        IconTap(HIcons.Back, "Older", if (at > 0) c.text else c.textMuted, { if (at > 0) at-- })
                        IconTap(HIcons.Chevron, "Newer", if (at < older.lastIndex) c.text else c.textMuted, { if (at < older.lastIndex) at++ })
                    }
                }
            }
            items(rows.size, key = { "$at:$it" }) { i ->
                when (val r = rows[i]) {
                    is Row.Working -> WorkLine(r, { steps = it })
                    is Row.Note -> NoteLine(r.text)
                    is Row.Message -> when (val it = r.item) {
                        is UserItem -> if (it.automation != null) AutomationNote(it.automation) else UserBubble(it)
                        // Not "last": the buttons under an answer belong to the chat as it is now.
                        is AssistantItem -> AssistantBlock(it, {}, last = false, canRetry = false)
                        is StepItem -> {}
                        is CompactItem -> CompactMarker(it)
                    }
                    else -> {}
                }
            }
        }
    }
}
