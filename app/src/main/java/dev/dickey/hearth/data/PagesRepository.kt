package dev.dickey.hearth.data

import dev.dickey.hearth.feature.home.HomeSection
import dev.dickey.hearth.feature.home.LayoutChange
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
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

/** The cards of one project's page. [rev] 0 = nobody made one. */
data class ProjectCards(val rev: Long, val cards: List<HomeSection.Card>)

/**
 * The cards on the projects' pages (PROTOCOL.md "Cards on a project's page"), by project. A project is in [state] once its page was
 * read, and a change of one that was not read is none of this phone's business. Only a server with `projectCards` may be asked.
 */
class PagesRepository(private val api: ProjectsApi, frames: Flow<Frame>, private val scope: CoroutineScope) {
    private val _state = MutableStateFlow<Map<String, ProjectCards>>(emptyMap())
    val state: StateFlow<Map<String, ProjectCards>> = _state.asStateFlow()

    /** Counts what the server said by itself, by project: an answer asked for before that is old. */
    private val turns = java.util.concurrent.ConcurrentHashMap<String, Int>()

    init {
        // Listening before this returns, or a change that comes right now is missed.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { frames.collect { if (it.type == "page.changed") onEvent(it.raw) } }
    }

    private fun turn(project: String) = turns[project] ?: 0
    private fun read(o: JsonObject) = ProjectCards(o.long("rev") ?: 0L, LayoutLogic.cards(o.obj("page")))

    private fun onEvent(raw: JsonObject) {
        val project = raw.str("projectId") ?: return
        turns.merge(project, 1, Int::plus)
        _state.update { if (project in it) it + (project to read(raw)) else it }
    }

    /** Reads the page. What could not be read stays as it was. */
    suspend fun load(project: String) {
        repeat(3) {
            val before = turn(project)
            val now = try { read(api.page(project)) } catch (e: ProjectsException) {
                // The project is gone, or the server has no such cards any more.
                if (e.status == 404) _state.update { it - project }
                return
            }
            if (turn(project) == before) { _state.update { it + (project to now) }; return }
        }
    }

    /** Is the page still the one that [c] brought? Only then can that be taken back. */
    fun inUse(c: LayoutChange, now: Map<String, ProjectCards> = state.value): Boolean = c.project != null && now[c.project]?.rev == c.rev

    /** The page as it was before [c]. [failed] gets the line to say when it could not be. */
    fun back(c: LayoutChange, done: () -> Unit, failed: (String) -> Unit): Job = scope.launch {
        val project = c.project ?: return@launch
        val before = turn(project)
        try {
            val now = read(api.restorePage(project, c.previous))
            if (turn(project) == before) _state.update { it + (project to now) }
            done()
        } catch (e: ProjectsException) {
            failed(if (e.offline) LayoutRepository.OFFLINE else if (e.status == 409) { if (e.message.orEmpty().endsWith("is archived.")) e.message.orEmpty().trimEnd('.') else GONE } else LayoutRepository.FAILED)
        }
    }

    companion object { const val GONE = "That page is no longer kept" }
}
