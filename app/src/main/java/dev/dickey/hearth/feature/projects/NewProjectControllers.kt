package dev.dickey.hearth.feature.projects

import dev.dickey.hearth.data.ProjectsRepository
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.RepoItem
import dev.dickey.hearth.net.CreatedProject
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** "Add a repo": search the profile's own sign-ins, pick one, add it. What was typed and picked survives every failure. */
class AddRepoController(
    private val api: ProjectsApi, private val projects: ProjectsRepository, val profile: String, profileName: String,
    private val scope: CoroutineScope, private val pauseMs: Long = 300,
) {
    private val _state = MutableStateFlow(AddRepoUi(loading = true, profileName = profileName))
    val state: StateFlow<AddRepoUi> = _state.asStateFlow()
    private var job: Job? = null

    fun start() = search(0)
    fun query(q: String) { _state.update { it.copy(query = q) }; search(pauseMs) }
    fun retry() = search(0)

    private fun search(wait: Long) {
        job?.cancel()
        job = scope.launch {
            if (wait > 0) delay(wait)
            val q = _state.value.query.trim()
            _state.update { it.copy(loading = true, problem = null) }
            try {
                val r = api.repos(profile, q, 30)
                // A slower answer to an older search never replaces a newer one: the job was cancelled, and the text is checked too.
                _state.update { if (it.query.trim() != q) it else it.copy(loading = false, sources = r.sources, repos = r.repos, searched = true) }
            } catch (e: ProjectsException) {
                _state.update { if (it.query.trim() != q) it else it.copy(loading = false, problem = e.message ?: "Couldn't list the repos. Try again.") }
            }
        }
    }

    fun pick(r: RepoItem) = _state.update { it.copy(picked = r, name = r.name, addProblem = null) }
    fun unpick() = _state.update { if (it.adding) it else it.copy(picked = null, addProblem = null) }
    fun name(n: String) = _state.update { it.copy(name = n, addProblem = null) }

    /** The new project when the server took it. On a refusal the sheet stays as it was, with the reason and what to do. */
    suspend fun add(): Project? {
        val s = _state.value
        val r = s.picked ?: return null
        if (s.adding || ProjectLogic.nameProblem(s.name) != null) return null
        _state.update { it.copy(adding = true, addProblem = null) }
        val res = projects.createFromRepo(r.source, r.fullName, s.name.trim().takeIf { it != r.name })
        val e = res.exceptionOrNull() as? ProjectsException
        _state.update { it.copy(adding = false, addProblem = if (res.isSuccess) null else addProblem(e, r, s.profileName)) }
        return res.getOrNull()?.project
    }

    companion object {
        fun addProblem(e: ProjectsException?, r: RepoItem, profileName: String): String = when {
            e == null -> "Couldn't add it. Try again."
            e.offline -> "Can't reach the server. Nothing was added. Try again when the connection is back."
            e.code == "conflict" -> (e.message ?: "${r.name} is already a project in $profileName.")
            e.code == "not_found" || e.code == "forbidden" || e.code == "upstream_failed" ->
                (e.message?.takeIf { it.isNotBlank() } ?: "${ProjectLogic.sourceName(r.source)} won\u2019t open ${r.name} for $profileName\u2019s sign-in.") + " Nothing was added. It may have been made private, or moved, since the list was loaded."
            else -> (e.message ?: "Couldn't add it.") + " Nothing was added."
        }
    }
}

/** "Make this a project" from a chat: the server drafts a name and a first AGENTS.md; the person names it and creates it. */
class MakeProjectController(private val api: ProjectsApi, private val projects: ProjectsRepository, val chatId: String, private val chatTitle: String) {
    private val _state = MutableStateFlow(MakeProjectUi())
    val state: StateFlow<MakeProjectUi> = _state.asStateFlow()

    /** Reads the draft. A failed draft is not a dead end: a plain starter is offered, and the draft can be tried again. */
    suspend fun draft() {
        _state.update { it.copy(drafting = true, draftProblem = null) }
        try {
            val d = api.draft(chatId)
            _state.update { s -> s.copy(drafting = false, draft = d, name = s.name.ifBlank { d.name }, agentsMd = d.agentsMd) }
        } catch (e: ProjectsException) {
            _state.update { s ->
                val name = s.name.ifBlank { chatTitle.take(60) }
                s.copy(drafting = false, draftProblem = e.message ?: "The server didn't answer.", name = name, agentsMd = s.agentsMd.ifBlank { ProjectLogic.starterAgents(name.ifBlank { "Project" }) })
            }
        }
    }

    fun name(n: String) = _state.update { it.copy(name = n, problem = null) }
    fun repo(on: Boolean) = _state.update { if (it.creating) it else it.copy(createRepo = on, problem = null) }
    fun files(on: Boolean) = _state.update { if (it.creating) it else it.copy(copyFiles = on, problem = null) }

    /** The created project (with the server's note when the repo could not be made), or null with the reason on the sheet. */
    suspend fun create(): CreatedProject? {
        val s = _state.value
        if (s.creating || s.drafting || ProjectLogic.nameProblem(s.name) != null) return null
        _state.update { it.copy(creating = true, problem = null) }
        val res = projects.createFromChat(s.name.trim(), s.agentsMd, chatId, s.createRepo, s.copyFiles && (s.draft?.filesCount ?: 0) > 0)
        val e = res.exceptionOrNull() as? ProjectsException
        _state.update { it.copy(creating = false, problem = if (res.isSuccess) null else if (e?.offline == true) "Can't reach the server. Nothing was created. Try again when the connection is back." else (e?.message ?: "Couldn't create it.") + " Nothing was created.") }
        return res.getOrNull()
    }
}
