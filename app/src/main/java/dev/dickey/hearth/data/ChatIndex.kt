package dev.dickey.hearth.data

import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.net.ChatParse
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ChatsException
import dev.dickey.hearth.net.CreatedChat
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** What kind of chat a row is: a normal one, one an automation writes into (clock mark), or a Live one (wave mark). */
enum class ChatKind { Chat, Auto, Live }

/** One row of the drawer's chat list. [lastAt] is the time of the last message (epoch ms). */
data class ChatSummary(
    val id: String, val title: String, val kind: ChatKind = ChatKind.Chat, val profileId: String? = null,
    val pinned: Boolean = false, val unread: Boolean = false, val lastAt: Long = 0L, val automationId: String? = null, val running: Boolean = false,
    val preview: String = "", val model: ModelRef? = null, val deletedAt: Long? = null, val messageCount: Int = 0, val titleSource: String = "",
    /** 1.29: the project this chat belongs to (null = a plain chat), the engine it runs on now, and the session to attach to ([id] until the engine is switched). */
    val projectId: String? = null, val engine: String? = null, val sessionId: String = id, val engineSwitches: Int = 0,
    /** Inbox: what the server says this chat wants from the person. Null = it said nothing (an older server). */
    val inbox: InboxMark? = null,
    /** A one-time reminder that came and was not seen yet. */
    val reminder: Reminder? = null,
)

/**
 * The `inbox` object of a chat. [state] is `needs_you`, `working`, `unseen`, `snoozed`, or null when the chat is not in the Inbox;
 * [reason] is `approval` or `failed` for `needs_you` (one the app does not know is still "needs you"). Times are epoch ms.
 */
data class InboxMark(val state: String?, val reason: String? = null, val since: Long? = null, val snoozedUntil: Long? = null) {
    val failed get() = state == NEEDS && reason == "failed"
    val snoozed get() = state == SNOOZED
    /** The agent asked something and waits for the answer. */
    val question get() = state == NEEDS && reason == "question"
    companion object { const val NEEDS = "needs_you"; const val WORKING = "working"; const val UNSEEN = "unseen"; const val SNOOZED = "snoozed" }
}

data class ChatPage(val chats: List<ChatSummary>, val next: String?, val unread: Int)

/** A message that matched a search: the chat, a short piece of text around the match ([ranges] inside [snippet]), and where it sits. */
data class SearchHit(
    val chatId: String, val chatTitle: String, val kind: ChatKind, val snippet: String, val at: Long, val messageId: String? = null,
    val ranges: List<IntRange> = emptyList(), val titleMatch: Boolean = false,
)
data class SearchPage(val hits: List<SearchHit>, val next: String?)

/** One line of the approvals log. [result]: allow, deny, timeout, cancelled or pending. */
data class ApprovalEntry(val id: String, val chatId: String, val chatTitle: String, val messageId: String?, val what: String, val where: String, val result: String, val askedAt: Long, val decidedAt: Long?)

/** The list of separate chats (hearth-113-contract.md). The app talks to this interface; [ServerChatIndex] is the real one, tests use a fake. */
interface ChatIndex {
    val chats: StateFlow<List<ChatSummary>>
    val unreadCount: StateFlow<Int>
    /** The server could not be asked (offline, or older than 1.13): one line, else null. */
    val problem: StateFlow<String?>
    /** The server has given the list of this profile. Until then an empty [chats] says nothing. */
    val loaded: StateFlow<Boolean>
    suspend fun refresh(): Boolean
    /** 1.14: the profile changed. Forget the old list first (nothing of the other profile may show), then ask again. */
    suspend fun reload(): Boolean = refresh()
    /** Create a chat. With [text] it is the first message and the server sends it; without, a draft (photos go over the socket). */
    /** [thinking] (1.15): the effort picked with /effort before the first message; null = the profile's. */
    suspend fun create(text: String?, profile: String?, model: ModelRef? = null, kind: String? = null, thinking: String? = null): CreatedChat
    /** 1.29: a chat inside [project]; [perChatModel] keeps [model] for this chat only. The default falls back to a plain chat (fakes, old servers never get here). */
    suspend fun createIn(project: String, text: String?, profile: String?, model: ModelRef? = null, thinking: String? = null, perChatModel: Boolean = false): CreatedChat = create(text, profile, model, null, thinking)
    /** 1.29: a plain chat whose [model] is its own, whatever the profile's engine is. The default is an ordinary chat (fakes; old servers never get here). */
    suspend fun createOwnModel(text: String?, profile: String?, model: ModelRef?, thinking: String? = null): CreatedChat = create(text, profile, model, null, thinking)
    /**
     * What `chats.changed` said of chats of other profiles, by chat id: where they belong and their Inbox mark, for a notification.
     * No title and no text, and nothing of it is ever listed.
     */
    val elsewhere: StateFlow<Map<String, ChatSummary>> get() = NOWHERE
    /** 1.29: a chat object the app got from another call (a model switch, a new project): put it in the list. */
    fun accept(chat: ChatSummary) {}
    /** A user rename; [title] null hands naming back to the server. Returns false when refused. */
    suspend fun rename(id: String, title: String?): Boolean
    suspend fun setPinned(id: String, pinned: Boolean)
    /** Leaves the list at once (a tombstone); [restore] is the Undo. False when the server refused or did not answer: the chat is in the list again. */
    suspend fun delete(id: String): Boolean
    suspend fun restore(id: String)
    suspend fun markRead(id: String)
    /** Null when the server could not be asked. */
    suspend fun search(query: String, limit: Int = 30): List<SearchHit>?
    /** Null when the log could not be read; empty on a server that keeps none. */
    suspend fun approvals(): List<ApprovalEntry>?
}

private val NOWHERE = MutableStateFlow<Map<String, ChatSummary>>(emptyMap())

/** The drawer's sections. Pure, so it is tested without a screen. */
object ChatGroups {
    data class Section(val label: String, val chats: List<ChatSummary>)

    fun label(at: Long, today: LocalDate, zone: ZoneId): String {
        val d = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val days = java.time.temporal.ChronoUnit.DAYS.between(d, today)
        return when {
            days <= 0 -> "Today"
            days == 1L -> "Yesterday"
            days < 7 -> "Previous 7 days"
            else -> d.month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) + if (d.year != today.year) " ${d.year}" else ""
        }
    }

    /** Pinned first, then the rest newest first under Today / Yesterday / Previous 7 days / month. */
    fun group(chats: List<ChatSummary>, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): List<Section> {
        val out = ArrayList<Section>()
        val pins = chats.filter { it.pinned }.sortedByDescending { it.lastAt }
        if (pins.isNotEmpty()) out += Section("Pinned", pins)
        var label: String? = null; var cur = ArrayList<ChatSummary>()
        for (c in chats.filter { !it.pinned }.sortedByDescending { it.lastAt }) {
            val l = label(c.lastAt, today, zone)
            if (l != label) { if (label != null) out += Section(label, cur); label = l; cur = ArrayList() }
            cur += c
        }
        if (label != null) out += Section(label, cur)
        return out
    }
}

/**
 * 1.29: a chat only moves forward through its sessions. News about it can arrive out of order (a push sent before an engine
 * switch, a list read before it): the title and marks are taken, but an older answer never moves the chat back to the session
 * it left. Pure.
 */
object ChatOrder {
    fun settle(old: ChatSummary?, incoming: ChatSummary): ChatSummary =
        if (old != null && incoming.engineSwitches < old.engineSwitches) incoming.copy(sessionId = old.sessionId, engine = old.engine, engineSwitches = old.engineSwitches, model = old.model) else incoming

    fun settle(old: List<ChatSummary>, incoming: List<ChatSummary>): List<ChatSummary> {
        if (old.none { it.engineSwitches > 0 }) return incoming
        val by = old.associateBy { it.id }
        return incoming.map { settle(by[it.id], it) }
    }
}

/** [ChatIndex] on the 1.13 REST API. The list is kept fresh by the `chats.changed` push and a refresh on every (re)connection. */
class ServerChatIndex(
    private val api: ChatsApi,
    frames: Flow<Frame>,
    connected: Flow<Int>,
    private val scope: CoroutineScope,
) : ChatIndex {
    private val _chats = MutableStateFlow<List<ChatSummary>>(emptyList())
    override val chats: StateFlow<List<ChatSummary>> = _chats.asStateFlow()
    private val _unread = MutableStateFlow(0)
    override val unreadCount: StateFlow<Int> = _unread.asStateFlow()
    private val _problem = MutableStateFlow<String?>(null)
    override val problem: StateFlow<String?> = _problem.asStateFlow()
    private val _loaded = MutableStateFlow(false)
    override val loaded: StateFlow<Boolean> = _loaded.asStateFlow()
    private val _elsewhere = MutableStateFlow<Map<String, ChatSummary>>(emptyMap())
    override val elsewhere: StateFlow<Map<String, ChatSummary>> = _elsewhere.asStateFlow()

    /**
     * Deleted chats, each with the count of lists asked for by then. A list that was asked for before a delete and arrives after
     * it still holds the chat: it is not taken from there. A list asked for later says what is so.
     */
    private val left = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lists = java.util.concurrent.atomic.AtomicLong()
    private fun gone(id: String) { left[id] = lists.get(); _chats.update { l -> l.filter { it.id != id } } }

    init {
        // Listening before this returns: a connection that completes right now is not missed.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { connected.collect { scope.launch { refresh() } } }
        frames.onEach { f ->
            when (f.type) {
                "chats.changed" -> onChanged(f.raw)
                // A run starting or settling does not change the chat record, only its running flag: re-list so the drawer mark appears and clears.
                "sessions.status" -> scope.launch { refresh() }
            }
        }.launchIn(scope)
    }

    private fun onChanged(raw: kotlinx.serialization.json.JsonObject) {
        val change = raw.str("change"); val id = raw.str("chatId")
        val chat = ChatParse.chat(raw.obj("chat"))
        when {
            change == "purged" && id != null -> gone(id)
            chat == null -> scope.launch { refresh() }
            !mine(chat) -> _elsewhere.update { it + (chat.id to ChatSummary(chat.id, "", profileId = chat.profileId, sessionId = chat.sessionId, inbox = chat.inbox)) }
            chat.deletedAt != null || change == "deleted" -> gone(chat.id)
            else -> upsert(chat)
        }
        recount()
    }

    /** The server sends every connection the changes of every profile: a chat of another one never enters this list. */
    private fun mine(c: ChatSummary): Boolean = api.activeProfile().let { p -> p == null || c.profileId == null || c.profileId == p }

    private fun upsert(c0: ChatSummary) {
        if (!mine(c0)) return
        left.remove(c0.id)
        _chats.update { l -> val c = ChatOrder.settle(l.firstOrNull { it.id == c0.id }, c0); (listOf(c) + l.filter { it.id != c.id }).sortedWith(compareByDescending<ChatSummary> { it.lastAt }.thenBy { it.id }) }
    }
    private fun recount() { _unread.value = _chats.value.count { it.unread } }

    override suspend fun reload(): Boolean { _loaded.value = false; _chats.value = emptyList(); _unread.value = 0; return refresh() }

    override suspend fun refresh(): Boolean = try {
        // Nothing to show yet: asking again is not a failure any more.
        if (!_loaded.value) _problem.value = null
        val asked = api.activeProfile(); val n = lists.incrementAndGet()
        val p = api.list(limit = 200)
        // The profile was switched while the answer was on its way: it is not this list.
        if (asked != null && api.activeProfile() != asked) return false
        _chats.update { old -> ChatOrder.settle(old, p.chats.filter { c -> left[c.id].let { it == null || it < n } }) }; _unread.value = p.unread; _problem.value = null; _loaded.value = true; true
    } catch (e: ChatsException) { _problem.value = if (e.oldServer) "This server is older than Hearth 1.13" else e.message; false }

    override suspend fun create(text: String?, profile: String?, model: ModelRef?, kind: String?, thinking: String?): CreatedChat {
        val r = api.create(text, profile, kind, model, thinking)
        if (!r.draft) upsert(r.chat)
        return r
    }

    override suspend fun createIn(project: String, text: String?, profile: String?, model: ModelRef?, thinking: String?, perChatModel: Boolean): CreatedChat {
        val r = api.create(text, profile, null, model, thinking, project, perChatModel)
        if (!r.draft) upsert(r.chat)
        return r
    }
    override suspend fun createOwnModel(text: String?, profile: String?, model: ModelRef?, thinking: String?): CreatedChat {
        val r = api.create(text, profile, null, model, thinking, null, true)
        if (!r.draft) upsert(r.chat)
        return r
    }
    override fun accept(chat: ChatSummary) { if (chat.deletedAt == null) { upsert(chat); recount() } }

    private suspend inline fun optimistic(id: String, change: (ChatSummary) -> ChatSummary, call: () -> ChatSummary?): Boolean {
        val before = _chats.value
        _chats.update { l -> l.map { if (it.id == id) change(it) else it } }
        return try { call()?.let { upsert(it) }; recount(); true } catch (e: ChatsException) { _chats.value = before; recount(); false }
    }

    override suspend fun rename(id: String, title: String?): Boolean {
        val t = title?.trim()?.take(80)
        if (title != null && t.isNullOrEmpty()) return false
        return optimistic(id, { if (t != null) it.copy(title = t, titleSource = "user") else it }) { api.patch(id, title = t, titleNull = title == null) }
    }
    override suspend fun setPinned(id: String, pinned: Boolean) { optimistic(id, { it.copy(pinned = pinned) }) { api.patch(id, pinned = pinned) } }
    override suspend fun markRead(id: String) { if (_chats.value.firstOrNull { it.id == id }?.unread == true) optimistic(id, { it.copy(unread = false) }) { api.patch(id, lastRead = true) } }

    override suspend fun delete(id: String): Boolean {
        val before = _chats.value
        gone(id); recount()
        // Once more after the answer: a list asked for while the server was still at it holds the chat too.
        return try { api.delete(id); gone(id); recount(); true } catch (e: ChatsException) { left.remove(id); _chats.value = before; recount(); false }
    }
    override suspend fun restore(id: String) { try { api.restore(id)?.let { upsert(it); recount() } } catch (_: ChatsException) { refresh() } }

    override suspend fun search(query: String, limit: Int): List<SearchHit>? {
        val q = query.trim(); if (q.length < 2) return emptyList()
        return try { api.search(q, limit).hits } catch (_: ChatsException) { null }
    }

    override suspend fun approvals(): List<ApprovalEntry>? = try { api.approvalsLog().first } catch (e: ChatsException) { if (e.oldServer) emptyList() else null }
}

/** 1.15: which profile a chat is in, as far as this phone knows. */
object ChatProfiles {
    /**
     * The new chat ("") is in the active profile. A listed chat is in its own profile; a listed chat without one (an older server
     * lists only the active profile's chats) is in the active one. A chat the list doesn't know (opened from a notification before
     * the list loaded, or another profile's) is unknown: null, never a guess, so callers send only the chat id and the server decides.
     */
    fun of(chatId: String, chats: List<ChatSummary>, profiles: List<dev.dickey.hearth.model.Profile>, current: dev.dickey.hearth.model.Profile?): dev.dickey.hearth.model.Profile? {
        if (chatId.isEmpty()) return current
        val own = chats.firstOrNull { it.id == chatId } ?: return null
        return if (own.profileId == null) current else profiles.firstOrNull { it.id == own.profileId }
    }
}
