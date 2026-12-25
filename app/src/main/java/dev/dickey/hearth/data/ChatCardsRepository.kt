package dev.dickey.hearth.data

import dev.dickey.hearth.feature.home.LayoutChange
import dev.dickey.hearth.feature.live.ChatCard
import dev.dickey.hearth.feature.live.ChatCardsLogic
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** The live cards of one chat, by id. [loaded] false: only what events said so far. */
data class ChatCards(val profile: String?, val all: Map<String, ChatCard> = emptyMap(), val loaded: Boolean = false)

/** What to say after a card was kept, or was not. [back]: what Undo takes back. */
data class KeptSaid(val words: String, val back: LayoutChange? = null)

/**
 * The live cards inside a chat's answers (PROTOCOL.md "Live cards in a chat"), by chat. They are asked for only while somebody has that
 * chat open. An event may come before the answer that has the card, so it is kept by its id. [say] shows a line at the bottom.
 */
class ChatCardsRepository(
    private val api: ProjectsApi, frames: Flow<Frame>, link: Flow<LinkState>, private val scope: CoroutineScope,
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }, private val say: (KeptSaid) -> Unit,
) {
    private val _state = MutableStateFlow<Map<String, ChatCards>>(emptyMap())
    val state: StateFlow<Map<String, ChatCards>> = _state.asStateFlow()

    /** Counts what the server said by itself, by chat: an answer asked for before that is old. */
    private val turns = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** When somebody last looked at a chat on this connection. */
    private val looked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** A card this phone is keeping somewhere. [asks]: a person has to say yes first. [early]: how it ended, heard before the answer to the call. */
    private class Keeping(val profile: String?, val project: String?) { var asks = false; var early: JsonObject? = null }
    private val keeping = HashMap<String, Keeping>()

    init {
        // Listening before this returns, or a change that comes right now is missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { frames.collect { when (it.type) { "chat.card" -> onCard(it.raw); "chat.kept" -> onKept(it.raw) } } }
        // Without a connection no event came: what is known is read again on the next one.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { link.collect { if (it != LinkState.Connected) looked.clear() } }
    }

    private fun turn(chat: String) = turns[chat] ?: 0

    private fun onCard(raw: JsonObject) {
        val chat = raw.str("chatId") ?: return
        val o = raw.obj("card") ?: return
        val id = o.str("id") ?: return
        turns.merge(chat, 1, Int::plus)
        val card = ChatCardsLogic.card(o)
        _state.update { val was = it[chat] ?: ChatCards(raw.str("profile")); it + (chat to was.copy(all = if (card == null) was.all - id else was.all + (id to card))) }
    }

    /** Reads the cards of [chat], which counts as looking. What could not be read stays as it was. */
    suspend fun load(chat: String): Boolean {
        repeat(3) {
            val before = turn(chat)
            val now = try { api.chatCards(chat) } catch (e: ProjectsException) {
                // The chat is gone, or the server has no such cards any more: the blocks as they were written.
                if (e.status == 404) _state.update { it - chat }
                return e.status == 404
            }
            val all = now.arr("cards").orEmpty().mapNotNull { (it as? JsonObject)?.let(ChatCardsLogic::card) }.associateBy { it.id }
            if (turn(chat) == before) { _state.update { it + (chat to ChatCards(now.str("profile"), all, loaded = true)) }; return true }
        }
        return false
    }

    /**
     * Somebody has [chat] open now. Returns after how many ms to say so again. While nobody looked the server sent no event, so then
     * the cards are read again.
     */
    suspend fun look(chat: String): Long {
        val since = looked[chat]?.let { clock() - it }
        if (since != null && since in 0 until LiveLogic.LOOK_EVERY) return LiveLogic.LOOK_EVERY - since
        looked[chat] = clock()
        val held = since != null && since in 0 until LiveLogic.LOOK_HOLDS && state.value[chat]?.loaded == true
        if (held) try { api.lookAtChat(chat) } catch (e: ProjectsException) { if (e.offline) looked.remove(chat) }
        else if (!load(chat)) looked.remove(chat)
        return LiveLogic.LOOK_EVERY
    }

    /** A copy of the card on Home, or on the page of [project], the chat's own. The one in the chat stays. [quiet]: a question about it comes in sight by itself, and words would lie over its buttons. */
    fun keep(chat: String, id: String, page: Boolean, project: String?, quiet: Boolean = false): Job = scope.launch {
        val place = if (page) "page" else "home"; val key = "$chat/$id/$place"
        val mine = Keeping(state.value[chat]?.profile, project.takeIf { page })
        val had = synchronized(keeping) { keeping[key].also { if (it == null) keeping[key] = mine } }
        try {
            val o = api.keepCard(chat, id, place)
            if (o.bool("asking") == true) {
                val early = synchronized(keeping) { (keeping[key] ?: mine).let { it.asks = true; it.early }.also { if (it != null) keeping.remove(key) } }
                if (early != null) ended(mine, page, early) else if (!quiet) say(KeptSaid(ChatCardsLogic.ASKING))
            } else {
                synchronized(keeping) { keeping.remove(key) }
                kept(mine, page, o)
            }
        } catch (e: ProjectsException) {
            // One that waits for an answer still waits: this was only a second tap.
            if (had == null) synchronized(keeping) { keeping.remove(key) }
            say(KeptSaid(if (e.offline) LayoutRepository.OFFLINE else e.message.orEmpty().trimEnd('.').ifEmpty { ChatCardsLogic.NOT_KEPT }))
        }
    }

    /** It goes to every app of the person: only the one that asked says it. */
    private fun onKept(raw: JsonObject) {
        val place = raw.str("place"); val key = "${raw.str("chatId")}/${raw.str("card")}/$place"
        val k = synchronized(keeping) { val k = keeping[key] ?: return; if (!k.asks) { k.early = raw; return }; keeping.remove(key); k }
        ended(k, place == "page", raw)
    }
    private fun ended(k: Keeping, page: Boolean, raw: JsonObject) {
        if (raw.bool("ok") == true) kept(k, page, raw) else say(KeptSaid(raw.str("message")?.trimEnd('.')?.ifEmpty { null } ?: ChatCardsLogic.NOT_KEPT))
    }
    private fun kept(k: Keeping, page: Boolean, o: JsonObject) {
        val rev = o.long("rev"); val previous = o.long("previous")
        // The server knows whose page it is; an older one leaves it to where the chat was when it was asked.
        val project = if (page) o.str("projectId") ?: k.project else null
        val back = if (rev == null || previous == null || k.profile == null || page && project == null) null else LayoutChange(k.profile, rev, previous, "", project)
        say(KeptSaid(if (page) ChatCardsLogic.KEPT_PAGE else ChatCardsLogic.KEPT_HOME, back))
    }
}
