package dev.dickey.hearth.data

import dev.dickey.hearth.net.ChatParse
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ChatsException
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.InboxParse
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.parseObject
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.io.File

/** A pending approval as `GET /api/inbox` carries it: the object of `/api/brain/approvals`. Times are epoch ms. */
data class InboxApproval(
    val id: String, val sessionId: String, val tool: String?, val risk: String?, val summary: String, val detail: String,
    val truncated: Boolean, val detailLength: Int?, val createdAt: Long, val expiresAt: Long,
    /** Set when a connector of the Claude account asks. */
    val connector: dev.dickey.hearth.model.ConnectorAsk? = null,
)

/** One row the server lists: a chat (with the [question] it waits for), or one pending approval of a chat ([index] of [count], from 1). [id] is unique in the list. */
data class InboxItem(val id: String, val chat: ChatSummary, val project: String? = null, val approval: InboxApproval? = null, val index: Int = 0, val count: Int = 0, val question: dev.dickey.hearth.model.Question? = null)

data class InboxCounts(val needsYou: Int = 0, val working: Int = 0, val unseen: Int = 0, val snoozed: Int = 0)

/** `GET /api/inbox` for one profile. [more] = there are finished chats beyond the ones listed. */
data class InboxList(val at: Long, val items: List<InboxItem>, val counts: InboxCounts, val more: Boolean = false)

/** A settle or snooze that has left the list but not yet gone to the server: the Undo bar is up. [until] null = settle. */
data class InboxHeld(val itemId: String, val chatId: String, val profile: String, val until: Long?, val label: String, val since: Long = 0L)

/**
 * What the Inbox screen and the drawer draw.
 * [available] false = the server has no Inbox: nothing of it shows anywhere. [list] null = nothing known yet for [profile].
 * [offline] = the last call could not reach the server; [list] is then the copy this phone kept (or null).
 * [expired] = approvals that answered "not found": they stay where they are, without buttons, until the next list.
 * [hidden] = chats whose row has left because the person settled or snoozed it; never an approval of theirs. [skew] = how far
 * the server's clock is ahead of the phone's, as of the last list. [otherNeeds] = other profiles that need the
 * person: only that they do, never how much or what.
 */
data class InboxState(
    val available: Boolean = false, val profile: String? = null, val list: InboxList? = null,
    val offline: Boolean = false, val asked: Boolean = false,
    val expired: Set<String> = emptySet(), val answering: Set<String> = emptySet(),
    /** Approvals the server has just taken an answer for: their rows are gone at once, before the next list says so. */
    val answered: Set<String> = emptySet(),
    val hidden: Set<String> = emptySet(), val held: InboxHeld? = null,
    val note: String? = null, val otherNeeds: Set<String> = emptySet(), val skew: Long = 0L,
) {
    /** What may be drawn while [active] is the profile on screen: nothing of another one. Null = not known yet (this phone's copy shows). */
    fun of(active: String?): InboxState = if (active == null || profile == null || profile == active) this else InboxState(available = available, profile = active)

    /** The rows to draw: the server's, without the ones the person just put away. */
    val items: List<InboxItem> get() = list?.items.orEmpty().filter { (it.approval != null || it.chat.id !in hidden) && it.id !in answered }
    /** The drawer's number: rows that need the person, in this profile only (the server counts the same way: two approvals are two). */
    val needsYou: Int get() = if (!available) 0 else items.count { it.approval != null || it.chat.inbox?.state == InboxMark.NEEDS }
}

/** The last list of each profile on this phone, so the Inbox opens without a connection. One file per server and profile. */
class InboxCache(private val dir: File) {
    private fun file(server: String, profile: String) = File(dir, "inbox-" + java.security.MessageDigest.getInstance("SHA-256").digest("$server\n$profile".toByteArray()).joinToString("") { "%02x".format(it) }.take(32) + ".json")
    fun load(server: String?, profile: String): InboxList? = try {
        server?.let { file(it, profile) }?.takeIf { it.exists() }?.let { f -> parseObject(f.readText())?.let { InboxParse.list(it, profile) } }
    } catch (_: Exception) { null }
    @Synchronized fun save(server: String?, profile: String, raw: JsonObject) {
        server ?: return
        try { dir.mkdirs(); val f = file(server, profile); val tmp = File(dir, f.name + ".tmp"); tmp.writeText(raw.toString()); tmp.renameTo(f) } catch (_: Exception) {}
    }
    fun clear(server: String?, profile: String) { server ?: return; runCatching { file(server, profile).delete() } }

    /** The profile that was on screen last, for opening before the server has said which one is active. */
    fun last(): String? = try { File(dir, "last-profile").takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
    fun setLast(profile: String) { try { dir.mkdirs(); File(dir, "last-profile").writeText(profile) } catch (_: Exception) {} }
}

/**
 * The Inbox of the profile on screen (PROTOCOL.md "Inbox"). One list per profile; a row, a count or a title of another profile
 * never enters [state]. Kept fresh by `inbox.changed` and `chats.changed` and a re-read on every (re)connection.
 *
 * The person's own actions: an approval is answered with the same call as the card in the chat, once, and a "not found" is
 * final. Settle and snooze leave the list at once and go to the server only when the Undo bar has gone ([HOLD_MS]) or the
 * screen is left; nothing is kept for later when the server cannot be reached.
 */
class InboxRepository(
    private val api: ChatsApi,
    /** True when the server has the Inbox. Asked once per connection. Throws when it cannot be asked. */
    private val hasInbox: suspend () -> Boolean,
    private val profile: () -> String?,
    /** The other profiles of the server (ids), for the dot on their chip. */
    private val others: () -> List<String>,
    private val answerApproval: suspend (id: String, allow: Boolean) -> Unit,
    /** True when [e] from [answerApproval] says the approval is gone (answered elsewhere, timed out). */
    private val isGone: (Throwable) -> Boolean,
    /** Allow a connector's tool from now on. Throws [ProjectsException] when the server does not take it. */
    private val setAlways: suspend (profile: String, ask: dev.dickey.hearth.model.ConnectorAsk) -> Unit = { _, _ -> throw ProjectsException("Can\u2019t be always allowed here.", 400) },
    private val server: () -> String?,
    private val cache: InboxCache?,
    frames: Flow<Frame>,
    connected: Flow<Int>,
    private val scope: CoroutineScope,
    private val holdMs: Long = HOLD_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        /** How long the Undo bar stays, and so how long a settle or snooze is held back. */
        const val HOLD_MS = 4000L
        const val OFFLINE = "Couldn't reach the server"
    }

    private val _state = MutableStateFlow(InboxState())
    val state: StateFlow<InboxState> = _state.asStateFlow()
    private val lock = Mutex()
    /** Null = not asked on this connection. */
    @Volatile private var known: Boolean? = null
    private val wake = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var holdJob: Job? = null
    private val holdLock = Any()

    init {
        // Listening before this returns: a connection that completes right now is not missed.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { connected.collect { known = null; scope.launch { refresh(); readOthers() } } }
        frames.onEach { f ->
            when (f.type) {
                "inbox.changed" -> onInboxChanged(f.raw)
                // Sent to every connection whatever profile is shown: only this profile's chats matter here.
                "chats.changed" -> if (_state.value.available) { val p = f.raw.obj("chat")?.str("profile"); if (p == null || p == _state.value.profile) { ChatParse.chat(f.raw.obj("chat"))?.let(::news); wake.tryEmit(Unit) } }
            }
        }.launchIn(scope)
        // A burst of pushes is one read.
        scope.launch { wake.collect { delay(120); refresh() } }
    }

    private fun onInboxChanged(raw: JsonObject) {
        val st = _state.value
        if (!st.available) { if (known == null) wake.tryEmit(Unit); return }
        val p = raw.str("profile") ?: return
        if (p == st.profile) { wake.tryEmit(Unit); return }
        // Another profile: only whether it needs the person. No number, no title, nothing kept.
        val needs = InboxParse.counts(raw.obj("counts")).needsYou > 0
        _state.update { it.copy(otherNeeds = if (needs) it.otherNeeds + p else it.otherNeeds - p) }
    }

    /** Show this phone's copy at once (app start, before the socket is up). */
    fun restore() {
        if (_state.value.profile != null) return
        val p = profile() ?: cache?.last() ?: return
        val saved = cache?.load(server(), p) ?: return
        _state.update { if (it.profile == null) InboxState(available = true, profile = p, list = saved) else it }
    }

    /**
     * The profile changed: from now on only the new one's copy shows, before anything is asked. A held settle or snooze goes out
     * in the background, under its own profile.
     */
    fun turn() {
        if (_state.value.profile == profile()) return
        val held = release()
        val p = profile()
        val saved = p?.let { cache?.load(server(), it) }
        _state.update { InboxState(available = it.available || saved != null, profile = p, list = saved, skew = it.skew) }
        held?.let(::send)
    }

    suspend fun reload(): Boolean {
        turn()
        val ok = refresh()
        readOthers()
        return ok
    }

    suspend fun refresh(): Boolean = lock.withLock { read() }
    /** "Try again". */
    fun retry() { scope.launch { refresh() } }

    private suspend fun read(): Boolean {
        val p = profile()
        val has = known ?: try { hasInbox().also { known = it } } catch (_: Exception) {
            _state.update { if (it.profile == p || it.profile == null) it.copy(profile = p ?: it.profile, offline = true, asked = true) else it }
            return false
        }
        if (!has) {
            if (p != null) cache?.clear(server(), p)
            _state.value = InboxState(profile = p, asked = true)
            return true
        }
        // The server has not said yet which profile is on: nothing is asked without one.
        if (p == null) return false
        return try {
            val at = server()
            val raw = api.inboxRaw(p)
            val list = InboxParse.list(raw, p)
            // The profile was switched while the answer was on its way: it is not this screen's list.
            if (profile() != p) return false
            cache?.save(at, p, raw); cache?.setLast(p)
            list.items.forEach { news(it.chat) }
            val skew = if (list.at > 0) list.at - clock() else 0L
            _state.update { old ->
                val same = old.profile == p
                // A row that left the server's list needs no hiding any more; one whose call is still held stays hidden.
                val still = if (same) old.hidden.filter { h -> h == old.held?.chatId || list.items.any { it.chat.id == h } }.toSet() else emptySet()
                InboxState(available = true, profile = p, list = list, asked = true, hidden = still, held = if (same) old.held else null,
                    answering = if (same) old.answering else emptySet(), answered = if (same) old.answered else emptySet(), note = if (same) old.note else null, otherNeeds = old.otherNeeds - p, skew = skew)
            }
            true
        } catch (e: ChatsException) {
            if (e.oldServer) { known = false; _state.value = InboxState(profile = p, asked = true); return true }
            _state.update { old ->
                if (old.profile != null && old.profile != p) InboxState(available = true, profile = p, offline = true, asked = true)
                else old.copy(available = true, profile = p, offline = true, asked = true)
            }
            false
        }
    }

    /** Whether each other profile needs the person: asked once per connection and profile switch. Only the yes or no is kept. */
    private suspend fun readOthers() {
        if (!_state.value.available || known != true) return
        val mine = profile() ?: return
        val needs = HashSet<String>()
        for (o in others()) {
            if (o == mine) continue
            try { if (api.inbox(o).counts.needsYou > 0) needs += o } catch (_: ChatsException) { return }
        }
        if (profile() == mine) _state.update { it.copy(otherNeeds = needs) }
    }

    fun noteSeen() = _state.update { it.copy(note = null) }

    /**
     * Allow or deny the approval of [item]: the card's call, once. Nothing is sent without a connection, and nothing is tried again.
     * "Not found" (answered elsewhere, or it ran out) leaves the row in place as expired until the next list.
     * [always] = allow this tool of the connector from now on: the server is told that first, and when it refuses nothing is
     * answered. [done] runs once both are taken.
     */
    fun answer(item: InboxItem, allow: Boolean, always: Boolean = false, done: () -> Unit = {}): Job? {
        val a = item.approval ?: return null
        val ask = a.connector.takeIf { always }
        if (always && (!allow || !dev.dickey.hearth.feature.chat.ApprovalText.mayAlways(ask, a.truncated))) return null
        val st = _state.value
        if (st.offline || item.id in st.expired || item.id in st.answering || item.chat.profileId != st.profile) return null
        // Only a row that is in the list now can be answered: not one that has just been answered or has left.
        if (st.items.none { it.id == item.id }) return null
        _state.update { it.copy(answering = it.answering + item.id) }
        return scope.launch {
            try {
                if (ask != null) try { setAlways(item.chat.profileId.orEmpty(), ask) } catch (e: ProjectsException) {
                    _state.update { it.copy(note = dev.dickey.hearth.feature.profiles.ConnectorLogic.failed("Not always allowed, and not answered", e.offline, e.message)) }
                    return@launch
                }
                answerApproval(a.id, allow)
                done()
                // Answered: the row goes now, so a second tap has nothing to land on. The list read next is the truth again.
                _state.update { it.copy(answered = it.answered + item.id) }
                refresh()
                _state.update { it.copy(answered = it.answered - item.id) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                if (isGone(e)) _state.update { it.copy(expired = it.expired + item.id) }
                else _state.update { it.copy(note = OFFLINE) }
            } finally { _state.update { it.copy(answering = it.answering - item.id) } }
        }
    }

    /** The row leaves now; the call goes when the Undo bar has gone. [until] null = settle. */
    fun put(item: InboxItem, until: Long?, label: String) {
        val p = _state.value.profile ?: return
        if (_state.value.offline || item.approval != null || item.chat.profileId != p) return
        // A question is answered, not settled; it can be put off.
        if (until == null && item.chat.inbox?.question == true) return
        // One bar at a time: an earlier action is final as soon as the next one is made.
        release()?.let(::send)
        val h = InboxHeld(item.id, item.chat.id, p, until, label, item.chat.inbox?.since ?: 0L)
        _state.update { it.copy(held = h, hidden = it.hidden + h.chatId, note = null) }
        synchronized(holdLock) { holdJob = scope.launch { delay(holdMs); take(h)?.let(::send) } }
    }

    /** Something new happened in a chat that is about to be settled: the settle would mark it read unseen, so it is dropped and the row stays. */
    private fun news(chat: ChatSummary) {
        val h = _state.value.held ?: return
        if (h.until == null && h.chatId == chat.id && (chat.inbox?.since ?: 0L) > h.since) undo()
    }

    /** Undo: the held action is dropped and the row is back where it was. Nothing was sent. */
    fun undo() {
        val h = synchronized(holdLock) { holdJob?.cancel(); holdJob = null; _state.value.held } ?: return
        _state.update { if (it.held == h) it.copy(held = null, hidden = it.hidden - h.chatId) else it }
    }

    /** The screen is left: what is held goes out now. */
    suspend fun flush() {
        release()?.let { send(it).join() }
    }

    /** What is held, no longer held: the wait is over and the caller sends it. */
    private fun release(): InboxHeld? = synchronized(holdLock) { holdJob?.cancel(); holdJob = null; _state.value.held }?.let(::take)

    /** [h] if it is still the held action, and with that no longer held (the bar goes). */
    private fun take(h: InboxHeld): InboxHeld? {
        var mine = false
        _state.update { if (it.held == h) { mine = true; it.copy(held = null) } else { mine = false; it } }
        return if (mine) h else null
    }

    /** The call, on its own: nothing that ends the wait of a held action can stop one that is on its way. */
    private fun send(h: InboxHeld): Job = scope.launch {
        var failed: String? = null
        try {
            try { if (h.until == null) api.settle(h.chatId, h.profile) else api.snooze(h.chatId, h.profile, h.until) }
            catch (e: ChatsException) { failed = if (e.offline) OFFLINE else if (h.until == null) "Couldn't settle that" else "Couldn't snooze that" }
            // The list first, then the row may show again: it never flashes back between the two.
            if (profile() == h.profile) refresh()
        } finally {
            _state.update { if (it.profile == h.profile) it.copy(hidden = if (it.held?.chatId == h.chatId) it.hidden else it.hidden - h.chatId, note = failed ?: it.note) else it }
        }
    }

    /** End a snooze now. */
    fun wake(item: InboxItem): Job? {
        val p = _state.value.profile ?: return null
        if (_state.value.offline || item.chat.profileId != p) return null
        return scope.launch {
            try { api.snooze(item.chat.id, p, null) } catch (e: ChatsException) { _state.update { it.copy(note = if (e.offline) OFFLINE else "Couldn't wake that") } }
            if (profile() == p) refresh()
        }
    }
}
