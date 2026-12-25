package dev.dickey.hearth.data

import dev.dickey.hearth.model.ModelRef
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.ServerFeatures
import dev.dickey.hearth.model.ShipRun
import dev.dickey.hearth.net.CreatedProject
import dev.dickey.hearth.net.Frame
import dev.dickey.hearth.net.HJson
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * What the app knows about projects in the profile on screen.
 * [available] false = the server has no projects (older server): no projects UI anywhere, the app looks as it did before.
 * [loaded] false while [available] = this server has projects, and those of this profile are not here yet ([problem] = could not be read).
 * [saved] true = this is the copy from the phone, the server has not answered yet (offline opening).
 */
data class ProjectsState(
    val available: Boolean = false, val features: ServerFeatures = ServerFeatures.None, val profile: String? = null,
    val projects: List<Project> = emptyList(), val archived: List<Project>? = null,
    val loaded: Boolean = false, val saved: Boolean = false, val problem: String? = null,
) {
    fun byId(id: String?): Project? = id?.let { i -> projects.firstOrNull { it.id == i } ?: archived?.firstOrNull { it.id == i } }
}

/** The project list of each profile and what the server could do, on disk, so the side menu opens offline. */
class ProjectsCache(private val dir: File) {
    private fun file(profile: String?) = File(dir, "projects-" + (profile ?: "default").filter { it.isLetterOrDigit() || it == '-' || it == '_' } + ".json")

    fun load(profile: String?): Pair<ServerFeatures, List<Project>>? = try {
        file(profile).takeIf { it.exists() }?.let { f ->
            val o = HJson.parseToJsonElement(f.readText()) as? JsonObject ?: return null
            val feats = o.obj("features")
            ServerFeatures.of(feats).copy(projectsReady = feats?.bool("projectsReady") != false, projectsReason = feats?.str("projectsReason")) to
                (o["projects"] as? JsonArray)?.mapNotNull { ProjectParse.project(it as? JsonObject) }.orEmpty()
        }
    } catch (_: Exception) { null }

    @Synchronized fun save(profile: String?, features: ServerFeatures, projects: List<Project>) {
        try {
            dir.mkdirs()
            val f = file(profile); val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(buildJsonObject {
                put("features", buildJsonObject {
                    put("projects", if (features.projects) 1 else 0); put("perChatModel", if (features.perChatModel) 1 else 0); put("profileAccess", if (features.profileAccess) 1 else 0)
                    put("ship", if (features.ship) 1 else 0); put("handoff", if (features.handoff) 1 else 0); put("projectsReady", features.projectsReady)
                    put("voiceModels", if (features.voiceModels) 1 else 0); put("voiceTranscribe", if (features.voiceTranscribe) 1 else 0); put("projectToChats", if (features.projectToChats) 1 else 0); put("shipChat", if (features.shipChat) 1 else 0); put("connectors", if (features.connectors) 1 else 0); put("connectorDefault", if (features.connectorDefault) 1 else 0); put("attachments", if (features.attachments) 1 else 0); put("claudeOwnModels", if (features.claudeOwnModels) 1 else 0); features.projectsReason?.let { put("projectsReason", it) }
                })
                put("projects", JsonArray(projects.map { it.raw }))
            }.toString())
            tmp.renameTo(f)
        } catch (_: Exception) {}
    }

    fun clear(profile: String?) { runCatching { file(profile).delete() } }

    /** The profile that was on screen last, for opening before the server has said which one is active. */
    fun last(): String? = try { File(dir, "last-profile").takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
    fun setLast(profile: String) { try { dir.mkdirs(); File(dir, "last-profile").writeText(profile) } catch (_: Exception) {} }
}

/**
 * Projects of the active profile (projects-api.md). Kept fresh by the `projects.changed` and `projects.ship` pushes and a
 * re-read on every (re)connection; an event that is older than what is held is dropped.
 */
class ProjectsRepository(
    private val api: ProjectsApi,
    private val features: suspend () -> ServerFeatures,
    private val profile: () -> String?,
    private val cache: ProjectsCache?,
    frames: Flow<Frame>,
    connected: Flow<Int>,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(ProjectsState())
    val state: StateFlow<ProjectsState> = _state.asStateFlow()
    private val lock = Mutex()
    /** Counts pushes, so a list that was asked for before a push and answered after it is asked for again. */
    @Volatile private var pushes = 0L
    /** The highest frame number applied per project on this connection. */
    private val lastSeq = HashMap<String, Long>()

    init {
        // Listening before this returns: a connection that completes right now is not missed.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { connected.collect { synchronized(lastSeq) { lastSeq.clear() }; scope.launch { refresh() } } }
        frames.onEach { f ->
            when (f.type) {
                "projects.changed" -> onChanged(f.raw)
                "projects.ship" -> onShip(f.raw)
            }
        }.launchIn(scope)
    }

    /** The profile changed: nothing of the other profile may show. The phone's copy of this one shows until the server answers. */
    suspend fun reload(): Boolean {
        val p = profile()
        val saved = cache?.load(p)
        _state.value = if (saved != null && saved.first.projects) ProjectsState(available = true, features = saved.first, profile = p, projects = saved.second.filter { !it.archived }, loaded = true, saved = true) else _state.value.features.let { f -> ProjectsState(available = f.projects, features = f, profile = p) }        // what the server can do is the same for every profile
        return refresh()
    }

    /** Show the phone's copy at once (app start, before the socket is up). */
    fun restore() {
        if (_state.value.loaded) return
        val p = profile() ?: cache?.last()
        val saved = cache?.load(p) ?: return
        if (saved.first.projects) _state.value = ProjectsState(available = true, features = saved.first, profile = p, projects = saved.second.filter { !it.archived }, loaded = true, saved = true)
    }

    suspend fun refresh(): Boolean = lock.withLock { read() }

    private suspend fun read(): Boolean {
        val p = profile()
        if (!_state.value.loaded) _state.update { it.copy(problem = null) }
        val feats = try { features() } catch (_: Exception) {
            // Could not ask: keep what is shown (the saved copy), say so.
            _state.update { it.copy(problem = "Offline. Showing the last saved copy.") }
            return false
        }
        if (!feats.projects) { _state.value = ProjectsState(features = feats, profile = p, loaded = true); cache?.clear(p); return true }
        for (attempt in 0..2) {
            val before = pushes
            try {
                val list = api.list(p)
                // A push arrived while the list was on its way: the list may be older than the push. Ask again.
                if (pushes != before && attempt < 2) continue
                val ran = _state.value.projects.filter { it.ship?.running == true }.map { it.id }
                _state.update { ProjectsState(available = true, features = feats, profile = p, projects = list.filter { !it.archived }.map { n -> n.told(it.byId(n.id)) }, archived = if (it.profile == p) it.archived else null, loaded = true) }
                cache?.save(p, feats, list)
                // Steps that went by while nobody was connected were not pushed to this phone.
                _state.value.projects.forEach { if (it.ship?.running == true || it.id in ran || lacksSteps(it)) askSteps(it.id) }
                p?.let { cache?.setLast(it) }
                return true
            } catch (e: ProjectsException) {
                if (e.oldServer) { _state.value = ProjectsState(features = feats.copy(projects = false), profile = p, loaded = true); return true }
                _state.update { it.copy(available = true, features = feats, profile = if (it.loaded) it.profile else p, problem = if (e.offline) "Offline. Showing the last saved copy." else e.message) }
                return false
            }
        }
        return false
    }

    suspend fun loadArchived(): String? = try {
        val p = profile(); val l = api.list(p, archived = true).filter { it.archived }
        _state.update { if (it.profile == p) it.copy(archived = l) else it }; null
    } catch (e: ProjectsException) { e.message }

    private fun mine(p: Project): Boolean { val active = _state.value.profile ?: profile(); return p.profile == null || active == null || p.profile == active }

    private fun onChanged(raw: JsonObject) {
        pushes++
        if (!_state.value.available || !_state.value.loaded) { if (_state.value.loaded && !_state.value.features.projects) return; scope.launch { refresh() }; return }
        if (raw.str("change") == "removed") { raw.str("projectId")?.let { forget(it) }; return }
        val p = ProjectParse.project(raw.obj("project"))
        if (p == null) { scope.launch { refresh() }; return }
        val seq = raw.long("seq")
        if (seq != null) synchronized(lastSeq) { val had = lastSeq[p.id]; if (had != null && seq < had) return; lastSeq[p.id] = seq }
        if (!mine(p)) return
        apply(p)
    }

    /** Put [p] in the lists. An object older than the one held (by `updatedAt`) is dropped: a late answer never undoes a newer state. */
    fun apply(p: Project) {
        val before = _state.value.byId(p.id)?.ship
        _state.update { s ->
            val held = s.byId(p.id)
            if (held != null && p.updatedAt != 0L && held.updatedAt > p.updatedAt) return@update s
            // A push may not carry the ship run in full; the one held is kept when it is the same run.
            val q = if (p.ship == null && held?.ship != null && p.state == dev.dickey.hearth.model.ProjectState.Working && held.ship.running) p.copy(ship = held.ship) else p.told(held)
            if (q.archived) s.copy(projects = s.projects.filter { it.id != q.id }, archived = s.archived?.let { a -> listOf(q) + a.filter { it.id != q.id } })
            else s.copy(projects = if (s.projects.any { it.id == q.id }) s.projects.map { if (it.id == q.id) q else it } else listOf(q) + s.projects, archived = s.archived?.filter { it.id != q.id })
        }
        save()
        val now = _state.value.projects.firstOrNull { it.id == p.id } ?: return
        // Its end was told by the project, and the push with the last steps may have been missed.
        if (lacksSteps(now) || before?.running == true && now.ship?.id == before.id && !now.ship.running) askSteps(p.id)
    }

    /** A project carries its ship without the steps: those held for the same run stay. */
    private fun Project.told(held: Project?): Project = held?.ship?.let { copy(ship = it.told(ship)) } ?: this
    /** A ship that is on screen (it runs, or its end waits for the person) and came without its steps. */
    private fun lacksSteps(p: Project) = p.ship?.let { it.brief && (it.running || !it.done && p.state == dev.dickey.hearth.model.ProjectState.NeedsYou) } == true
    private val asking = HashSet<String>()
    private fun askSteps(id: String) {
        if (!_state.value.features.ship || !synchronized(asking) { asking.add(id) }) return
        scope.launch {
            try { api.ship(id)?.let { applyShip(id, it) } } catch (_: ProjectsException) { } finally { synchronized(asking) { asking.remove(id) } }
        }
    }

    private fun onShip(raw: JsonObject) {
        val id = raw.str("projectId") ?: return
        val run = ProjectParse.ship(raw.obj("ship")) ?: return
        applyShip(id, run)
    }

    /** A ship run's news. Steps only move forward: a late "running" never replaces a run that already ended. */
    fun applyShip(projectId: String, run: ShipRun) {
        _state.update { s ->
            s.copy(projects = s.projects.map { p ->
                if (p.id != projectId) p else {
                    val held = p.ship
                    if (held != null && held.id == run.id && !held.running && run.running) p
                    // An answer that was asked for before the last push.
                    else if (held != null && held.id == run.id && held.running && run.running && run.over < held.over) p
                    else if (held != null && held.id != run.id && (held.startedAt ?: 0L) > (run.startedAt ?: 0L)) p
                    else p.copy(ship = run)
                }
            })
        }
    }

    private fun forget(id: String) { _state.update { s -> s.copy(projects = s.projects.filter { it.id != id }, archived = s.archived?.filter { it.id != id }) }; save() }

    /** Start a failed download again. Null on success, else one plain line. */
    suspend fun retryClone(id: String): String? = patch(id) { api.cloneRetry(id) }
    /** Remove a project whose download never finished. */
    suspend fun remove(id: String): String? = try { api.remove(id); forget(id); null } catch (e: ProjectsException) { if (e.status == 404 && !e.offline) { forget(id); null } else e.message }
    suspend fun createRepo(id: String): String? = patch(id) { api.createRepo(id) }

    /** Projects that were made while their repo was not, with the server's sentence. Held while the app lives; the page offers "Try again". */
    private val _repoProblems = MutableStateFlow<Map<String, String>>(emptyMap())
    val repoProblems: StateFlow<Map<String, String>> = _repoProblems.asStateFlow()
    fun repoFailed(id: String, message: String) = _repoProblems.update { it + (id to message) }
    /** Try to make the repo again. Null = made (the card goes); else the reason now, which the card shows. */
    suspend fun retryRepo(id: String): String? = createRepo(id).also { e -> _repoProblems.update { if (e == null) it - id else it + (id to e) } }

    private fun save() { val s = _state.value; if (s.available && s.loaded) cache?.save(s.profile, s.features, s.projects) }

    // ---- what the person does. Each answers null on success, else one plain line.

    suspend fun createEmpty(name: String, agentsMd: String? = null): Result<CreatedProject> = attempt { api.createEmpty(profile(), name.trim(), agentsMd) }
    suspend fun createFromRepo(source: String, fullName: String, name: String? = null): Result<CreatedProject> = attempt { api.createFromRepo(profile(), source, fullName, name) }
    suspend fun createFromChat(name: String, agentsMd: String, chatId: String, createRepo: Boolean, copyFiles: Boolean = false): Result<CreatedProject> = attempt { api.createFromChat(profile(), name.trim(), agentsMd, chatId, createRepo, copyFiles) }
    private suspend fun attempt(call: suspend () -> CreatedProject): Result<CreatedProject> = try { val r = call(); apply(r.project); Result.success(r) } catch (e: ProjectsException) { Result.failure(e) }

    suspend fun rename(id: String, name: String): String? = patch(id) { api.patch(id, name = name.trim()) }
    suspend fun setArchived(id: String, archived: Boolean): String? = patch(id) { api.patch(id, archived = archived) }
    /** Every chat of the project becomes a plain chat again; the project ends up archived. The chats as they are now, or why not. */
    suspend fun toChats(id: String): Result<List<ChatSummary>> = try {
        val r = api.toChats(id)
        _state.update { s -> s.copy(projects = s.projects.filter { it.id != id }, archived = s.archived?.filter { it.id != id }) }
        r.project?.let { apply(it.copy(archived = true)) } ?: save()
        Result.success(r.chats)
    } catch (e: ProjectsException) { Result.failure(e) }
    suspend fun setModel(id: String, model: ModelRef): String? = patch(id) { api.patch(id, model = model) }
    /** Auto ship on or off. Null when it is so now, else the refusal: it can hold the release files as they are. */
    suspend fun setAutoShip(id: String, on: Boolean, seen: String?): ProjectsException? = refusal(id) { api.setAutoShip(id, on, seen) }
    private suspend fun patch(id: String, call: suspend () -> Project): String? = refusal(id, call)?.message
    private suspend fun refusal(id: String, call: suspend () -> Project): ProjectsException? = try {
        val p = call()
        // The answer is the truth even when its clock is behind the copy held.
        _state.update { s -> s.copy(projects = s.projects.filter { it.id != id }, archived = s.archived?.filter { it.id != id }) }
        apply(p); null
    } catch (e: ProjectsException) { e }

    /** Ask for one project again (the page is open, or a push said only that something changed). */
    suspend fun reread(id: String): Project? = try { api.get(id).project.also { apply(it) } } catch (_: ProjectsException) { null }
}
