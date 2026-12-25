package dev.dickey.hearth.data

import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.feature.live.LiveWidget
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** [lists] by profile; none = not read yet. [reading]: asked for by the person and on its way. [changing]: a switch or a delete. */
data class LivesState(val lists: Map<String, List<LiveWidget>> = emptyMap(), val problem: String? = null, val reading: Set<String> = emptySet(), val changing: Set<String> = emptySet())

/**
 * What the server reads again and again for a profile's cards (PROTOCOL.md "Live cards"). It knows nothing of where a card is shown:
 * [shown] reads again whatever shows them.
 */
class LivesRepository(private val api: ProjectsApi, private val shown: suspend () -> Unit, /** Reads a project's page again. */ private val page: suspend (String) -> Unit = {}, /** Reads a chat's cards again. */ private val chat: suspend (String) -> Unit = {}, private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private val _state = MutableStateFlow(LivesState())
    val state: StateFlow<LivesState> = _state.asStateFlow()

    /** When somebody last looked, and at what: a profile's Home, or a project's page. */
    @Volatile private var looked: Pair<String, Long>? = null
    /** Counts changes: a list asked for before one is old, and asked for again. */
    @Volatile private var turns = 0

    suspend fun load(profile: String) {
        repeat(3) {
            val before = turns
            try {
                val all = api.widgets(profile)
                if (turns == before) { _state.update { it.copy(lists = it.lists + (profile to all), problem = null) }; return }
            } catch (e: ProjectsException) { _state.update { it.copy(problem = LiveLogic.refused(e).takeIf { _ -> e.status != 404 } ?: "This server has no live cards") }; return }
        }
    }

    /**
     * Somebody looks at [profile]'s cards now. Returns after how many ms to say so again. While nobody looked the server read on and
     * sent no event, so then what is shown is read again too.
     */
    suspend fun look(profile: String): Long = look("home/$profile", fresh = false, { api.look(profile) }, shown)

    /** The same for the page of [project]. Opening it reads it, so the first look need not. */
    suspend fun lookAtPage(project: String): Long = look("page/$project", fresh = true, { api.lookAtPage(project) }) { page(project) }

    private suspend fun look(at: String, fresh: Boolean, say: suspend () -> Unit, again: suspend () -> Unit): Long {
        val since = looked?.takeIf { it.first == at }?.let { clock() - it.second }
        if (since != null && since in 0 until LiveLogic.LOOK_EVERY) return LiveLogic.LOOK_EVERY - since
        looked = at to clock()
        try { say() } catch (e: ProjectsException) { if (e.offline) looked = null }
        if (if (since == null) !fresh else since !in 0 until LiveLogic.LOOK_HOLDS) again()
        return LiveLogic.LOOK_EVERY
    }

    /** Reads one now. Returns the line to say when it was not. A reading that failed is an answer too: the card says it. */
    suspend fun refresh(profile: String, id: String, /** The page it was asked on; null = Home or the list. */ project: String? = null, /** The chat it was asked in. */ inChat: String? = null): String? {
        if (id in _state.value.reading) return null
        _state.update { it.copy(reading = it.reading + id) }
        // Read again also after a no: the card may have been switched off or deleted elsewhere.
        return try { said { api.refreshWidget(profile, id) }.also { after(profile, project, inChat) } } finally { _state.update { it.copy(reading = it.reading - id) } }
    }

    suspend fun switch(profile: String, id: String, on: Boolean, inChat: String? = null): String? = change(profile, id, inChat) { api.switchWidget(profile, id, on) }
    suspend fun delete(profile: String, id: String): String? = change(profile, id) { api.deleteWidget(profile, id) }

    private suspend fun change(profile: String, id: String, inChat: String? = null, act: suspend () -> Unit): String? {
        if (id in _state.value.changing) return null
        _state.update { it.copy(changing = it.changing + id) }
        return try { said(act).also { after(profile, inChat = inChat) } } finally { _state.update { it.copy(changing = it.changing - id) } }
    }

    private suspend fun said(act: suspend () -> Unit): String? = try { act(); null } catch (e: ProjectsException) { LiveLogic.refused(e) }
    private suspend fun after(profile: String, project: String? = null, inChat: String? = null) { turns++; if (_state.value.lists.containsKey(profile)) load(profile); if (inChat != null) chat(inChat) else if (project == null) shown() else page(project) }
}
