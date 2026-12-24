package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.model.SideQuestion
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ChatsException
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.str
import dev.dickey.hearth.reply.MemoryBlockStore
import dev.dickey.hearth.reply.ReplyEnv
import dev.dickey.hearth.ui.components.HField
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What was asked on the side of one chat. [list] newest first; [shown]: the one that is open, null for the page to ask;
 * [unseen]: asked here and its answer not looked at yet.
 */
data class SideUi(
    val open: Boolean = false, val text: String = "", val list: List<SideQuestion> = emptyList(), val shown: String? = null,
    val sending: Boolean = false, val problem: String? = null, val unseen: Set<String> = emptySet(),
) {
    val one get() = list.firstOrNull { it.id == shown }
    /** What waits above the message box while the sheet is closed: one that has an answer first. */
    val waiting: SideQuestion? get() = if (open) null else list.filter { it.id in unseen }.let { l -> l.firstOrNull { !it.running } ?: l.firstOrNull() }
}

object SideLogic {
    const val ASK = "Ask on the side"
    const val APART = "This does not go into the chat."
    const val DISCARD = "Discard"
    const val CHAT = "Make it a chat"
    const val OPEN = "Open chat"
    const val CUT = "The answer stopped at its length limit."
    const val FAILED = "No answer came"
    const val LOST = "No answer from the server. Ask again: it is asked only once."
    const val STAYS = "No answer from the server. Try again."

    fun line(q: SideQuestion) = when { q.running -> "Answering on the side\u2026"; q.done -> "Answered on the side"; else -> "No answer on the side" }
    /** An answer that is here is not taken back by an older look at the same question. */
    fun merge(list: List<SideQuestion>, q: SideQuestion): List<SideQuestion> {
        val was = list.firstOrNull { it.id == q.id } ?: return (list + q).sortedByDescending { it.at }
        return if (q.running && !was.running) list else list.map { if (it.id == q.id) q else it }
    }
}

/** Asks on the side of [chat], and keeps what the server has of it. Nothing of it goes into the transcript. */
class Side(private val scope: CoroutineScope, private val profile: () -> String?, private val api: ChatsApi, private val chat: String, private val openChat: suspend (String) -> Unit) {
    private val _ui = MutableStateFlow(SideUi())
    val ui: StateFlow<SideUi> = _ui.asStateFlow()
    private val ids = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val reads = Mutex()
    private val lock = Any()
    /** Discarded ones never come back with an older look; [heard]: what changed while the list was being read is newer than the list. */
    private val gone = HashSet<String>()
    private val heard = HashSet<String>()

    private fun keep(q: SideQuestion) = synchronized(lock) { if (q.id !in gone) { heard += q.id; _ui.update { it.copy(list = SideLogic.merge(it.list, q)) } } }
    private fun drop(id: String) = synchronized(lock) { gone += id; _ui.update { it.copy(list = it.list.filter { q -> q.id != id }, shown = it.shown.takeIf { s -> s != id }, unseen = it.unseen - id) } }

    /** After every connection. */
    suspend fun load() = reads.withLock {
        val p = profile() ?: return@withLock
        synchronized(lock) { heard.clear() }
        val all = try { api.sides(chat, p) } catch (_: ChatsException) { return@withLock }
        synchronized(lock) { _ui.update { u ->
            val list = (all.filter { it.id !in heard && it.id !in gone } + u.list.filter { it.id in heard }).sortedByDescending { it.at }
            u.copy(list = list, shown = u.shown?.takeIf { s -> list.any { it.id == s } }, unseen = u.unseen.filter { s -> list.any { it.id == s } }.toSet())
        } }
    }

    fun onFrame(f: Frame) {
        if (f.type != "side.changed" || f.raw.str("chatId") != chat) return
        val p = profile() ?: return
        if (f.raw.str("profile").let { it != null && it != p }) return
        val id = f.raw.str("id") ?: return
        if (f.raw.str("status") == "discarded") { drop(id); return }
        scope.launch { try { keep(api.side(id, p)) } catch (e: ChatsException) { if (e.status == 404) drop(id) } }
    }

    /** [box]: what stands in the message box; it is the question unless another one was begun here. */
    fun open(box: String = "") = _ui.update { it.copy(open = true, shown = null, problem = null, text = it.text.ifBlank { box }) }
    fun show(id: String?) = _ui.update { it.copy(open = true, shown = id, problem = null, unseen = seen(it)) }
    fun close() = _ui.update { it.copy(open = false, shown = null, problem = null, unseen = seen(it)) }
    /** The open one was looked at, when it had its answer. */
    private fun seen(u: SideUi) = u.one?.takeIf { !it.running }?.let { u.unseen - it.id } ?: u.unseen
    fun text(t: String) = _ui.update { it.copy(text = t, problem = null) }

    /** [asked] gets the words once the server has them. */
    fun ask(asked: (String) -> Unit = {}) {
        val u = _ui.value; val words = u.text.trim(); val p = profile() ?: return
        if (words.isEmpty() || u.sending || !_ui.compareAndSet(u, u.copy(sending = true, problem = null))) return
        // The same words again after no answer are the same question.
        val id = ids.getOrPut(words) { SendIds.newId() }
        scope.launch {
            try {
                val q = api.askSide(chat, p, words, id)
                ids.remove(words); keep(q); asked(words)
                _ui.update { it.copy(sending = false, text = if (it.text.trim() == words) "" else it.text, shown = if (it.open) q.id else null, unseen = it.unseen + q.id) }
            } catch (e: ChatsException) {
                if (!e.offline) ids.remove(words)
                _ui.update { it.copy(sending = false, problem = if (e.offline) SideLogic.LOST else e.message) }
            }
        }
    }

    fun discard(id: String) = act { p -> try { api.discardSide(id, p) } catch (e: ChatsException) { if (e.status != 404) throw e }; drop(id); if (_ui.value.list.isEmpty()) close() }
    fun toChat(id: String) = act { p ->
        val to = api.sideToChat(id, p)
        _ui.update { it.copy(open = false, shown = null, unseen = it.unseen - id, list = it.list.map { q -> if (q.id == id) q.copy(becameChat = to) else q }) }
        openChat(to)
    }
    private fun act(what: suspend (String) -> Unit) {
        val u = _ui.value; val p = profile() ?: return
        if (u.sending || !_ui.compareAndSet(u, u.copy(sending = true, problem = null))) return
        scope.launch {
            val no = try { what(p); null } catch (e: ChatsException) { if (e.offline) SideLogic.STAYS else e.message }
            _ui.update { it.copy(sending = false, problem = no) }
        }
    }
}

@Composable
fun SideHost(u: SideUi, env: ReplyEnv, s: Side, asked: (String) -> Unit) {
    if (!u.open) return
    // A link to an older chat in the answer opens behind the sheet: it goes first.
    val open = LocalOpenChat.current
    HSheet(s::close) { CompositionLocalProvider(LocalOpenChat provides { s.close(); open(it) }) { SideContent(u, env, s::text, { s.ask(asked) }, s::show, s::discard, s::toChat) } }
}

@Composable
fun SideContent(u: SideUi, env: ReplyEnv, onText: (String) -> Unit, onAsk: () -> Unit, onShow: (String?) -> Unit, onDiscard: (String) -> Unit, onChat: (String) -> Unit) {
    val c = Hearth.colors; val q = u.one
    // On its own scroll per page, so an answer starts at its top.
    androidx.compose.runtime.key(q?.id) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(SideLogic.ASK, style = HearthType.title, color = c.text, modifier = Modifier.semantics { heading() })
                    Text(SideLogic.APART, style = HearthType.body, color = c.textSecondary)
                }
                if (q != null) IconTap(HIcons.Plus, "Ask something else", c.textSecondary, { onShow(null) })
            }
            if (q == null) AskPart(u, onText, onAsk, onShow) else Answer(q, u, env, onDiscard, onChat)
        }
    }
}

@Composable
private fun Problem(u: SideUi) { u.problem?.let { Text(it, style = HearthType.body, color = Hearth.colors.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) } }

@Composable
private fun AskPart(u: SideUi, onText: (String) -> Unit, onAsk: () -> Unit, onShow: (String?) -> Unit) {
    val c = Hearth.colors
    HField(u.text, onText, "Question", Modifier.heightIn(max = 240.dp), singleLine = false, minLines = 2, enabled = !u.sending)
    Problem(u)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { PillButton("Ask", onAsk, enabled = !u.sending && u.text.isNotBlank()) }
    u.list.forEach { q ->
        Column(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button) { onShow(q.id) }.padding(vertical = 6.dp), verticalArrangement = Arrangement.Center) {
            Text(q.question, style = HearthType.rowTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!q.done) Text(if (q.running) "Answering\u2026" else SideLogic.FAILED, style = HearthType.caption, color = c.textSecondary)
        }
    }
}

@Composable
private fun Answer(q: SideQuestion, u: SideUi, env: ReplyEnv, onDiscard: (String) -> Unit, onChat: (String) -> Unit) {
    val c = Hearth.colors
    UserBubble(UserItem("side:u", q.question))
    when {
        q.running -> Text("Answering\u2026", style = HearthType.body, color = c.textSecondary, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        q.done -> {
            // Only to read: a choice or a form in it has no chat to answer to.
            val still = remember(env) { env.copy(readOnly = true, send = {}, checks = null, devices = null, blocks = MemoryBlockStore(), focusEntry = null) }
            WithOverlays(still) { AssistantBlock(AssistantItem("side:${q.id}", q.answer, stop = "stop"), {}, last = false, canRetry = false) }
            if (q.cut) Text(SideLogic.CUT, style = HearthType.caption, color = c.textSecondary)
        }
        else -> Text(q.error ?: SideLogic.FAILED, style = HearthType.body, color = c.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    Problem(u)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
        TextAction(SideLogic.DISCARD, { onDiscard(q.id) }, color = c.textSecondary, enabled = !u.sending)
        if (q.done) PillButton(if (q.becameChat != null) SideLogic.OPEN else SideLogic.CHAT, { onChat(q.id) }, enabled = !u.sending)
    }
}
