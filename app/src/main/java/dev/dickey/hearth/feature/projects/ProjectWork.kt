package dev.dickey.hearth.feature.projects

import dev.dickey.hearth.data.ProjectsRepository
import dev.dickey.hearth.model.FileDiff
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectChanges
import dev.dickey.hearth.model.ProjectChecks
import dev.dickey.hearth.model.ProjectParse
import dev.dickey.hearth.model.ReleaseFiles
import dev.dickey.hearth.model.ShipPlan
import dev.dickey.hearth.net.ProjectsApi
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.obj
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The Ship sheet. One of: [loading] the plan; [noPlan] (the server has no exact steps); [stale] (the plan was refused at the last moment);
 * [askVersion] (the version field); else the [plan], which may hold blockers.
 */
data class ShipSheetUi(
    val loading: Boolean = true, val plan: ShipPlan? = null, val noPlan: String? = null, val stale: String? = null,
    /** The plan could not be fetched, or the run could not start: one line, with Try again. */
    val problem: String? = null,
    /** The server is busy with this project: shown like a blocker. */
    val busy: String? = null,
    val starting: Boolean = false, val askVersion: Boolean = false, val version: String = "", val commands: Boolean = false,
) {
    val versionNeeded get() = plan?.blockers?.any { it.code == "version_needed" } == true
    val blocked get() = busy != null || (plan != null && !plan.canShip && !versionNeeded)
}

/** Auto ship's question. [files] is what the person is shown, and its version is what their yes is to. [changed]: they moved since the last look. */
data class AutoShipAsk(val files: ReleaseFiles, val resume: Boolean = false, val changed: Boolean = false)

data class WorkState(
    val changes: ProjectChanges? = null, val checks: ProjectChecks? = null,
    /** True until the first answer (or failure) of both. */
    val loading: Boolean = true,
    /** Why the changes could not be read; the last ones held stay on screen. */
    val problem: String? = null,
    val checksBusy: Boolean = false, val acceptBusy: Boolean = false,
    /** One line about the last thing asked for that did not work (run checks, accept, stop). */
    val notice: String? = null,
    /** The AGENTS.md version for which the server said it has no way to ship. */
    val noPlanFor: String? = null,
    val sheet: ShipSheetUi? = null, val stopping: Boolean = false,
    /** The ship run whose end was on the project page. */
    val shipSeen: String? = null,
    val autoAsk: AutoShipAsk? = null, val autoBusy: Boolean = false,
    /** One line when the auto ship switch did not work. */
    val autoNotice: String? = null,
)

/**
 * What one project's chat and pages know beyond the project object: the changed files, the checks in full, and the Ship sheet.
 * Lives in the container, one per project, so a rotation keeps the open sheet. Re-reads whenever the project's own summary moves
 * (a push), and only the newest answer is kept: a slow early answer never replaces a later one.
 */
class ProjectWork(val id: String, private val api: ProjectsApi, private val projects: ProjectsRepository, private val scope: CoroutineScope) {
    val state = MutableStateFlow(WorkState())
    private var watch: Job? = null
    private var asked = 0

    private fun project(): Project? = projects.state.value.byId(id)

    /** Start following the project. Safe to call again. */
    fun start() {
        if (watch != null) return
        watch = scope.launch {
            projects.state.map { s -> s.byId(id)?.let { p -> listOf(p.changes, p.checks, p.agents.version, p.ship?.status, p.state) } }.distinctUntilChanged().collect { if (it != null) load() }
        }
    }

    suspend fun load() {
        val mine = synchronized(this) { ++asked }
        var problem: String? = null
        val changes = try { api.changes(id) } catch (e: ProjectsException) { problem = e.message; null }
        val checks = try { api.checks(id) } catch (e: ProjectsException) { null }
        synchronized(this) { if (mine != asked) return }
        state.update { s ->
            s.copy(changes = changes ?: s.changes, checks = checks ?: s.checks, loading = false, problem = problem,
                noPlanFor = s.noPlanFor?.takeIf { it == project()?.agents?.version })
        }
    }

    fun shipSeen(run: String) = state.update { it.copy(shipSeen = run) }
    fun clearNotice() = state.update { it.copy(notice = null) }

    suspend fun runChecks() {
        if (state.value.checksBusy) return
        state.update { it.copy(checksBusy = true, notice = null) }
        try { api.runChecks(id); load(); state.update { it.copy(checksBusy = false) } }
        catch (e: ProjectsException) {
            val current = if (e.code == "not_accepted") try { api.checks(id) } catch (_: ProjectsException) { null } else null
            state.update { it.copy(checksBusy = false, checks = current ?: it.checks, notice = when {
                e.code == "not_accepted" -> "Read the command first, then say it may run."
                e.code == "busy" -> "The checks are already running."
                e.offline -> "Couldn\u2019t start the checks: no connection."
                else -> e.message }) }
        }
    }

    /** Say that exactly this command text may run. If AGENTS.md changed meanwhile, nothing is accepted and the new text is shown. */
    suspend fun accept(kind: String, command: String) {
        if (state.value.acceptBusy) return
        state.update { it.copy(acceptBusy = true, notice = null) }
        try { val c = api.acceptChecks(id, kind, command); state.update { it.copy(acceptBusy = false, checks = c) } }
        catch (e: ProjectsException) {
            val current = e.body?.obj("current")?.let { runCatching { ProjectParse.checks(it) }.getOrNull() }
            state.update { it.copy(acceptBusy = false, checks = current ?: it.checks, notice = if (current != null) "The command changed while you were reading. Nothing was accepted; read the new one." else if (e.offline) "Not saved: no connection." else e.message) }
        }
    }

    suspend fun diff(path: String): Result<FileDiff> = try { Result.success(api.diff(id, path)) } catch (e: ProjectsException) { Result.failure(e) }

    // ---- auto ship

    /** Ask before the first yes. [files] is what is on screen; its version stays with the question, whatever the list hears meanwhile. */
    fun askAutoShip(files: ReleaseFiles) = state.update { it.copy(autoAsk = AutoShipAsk(files), autoNotice = null) }
    fun closeAutoShip() = state.update { it.copy(autoAsk = null) }

    /**
     * Switch auto ship, or go on after a pause. [seen] is the version of the release files the person was shown: without one no yes is
     * sent. When they changed meanwhile the server refuses, and the files as they are now are a new question.
     */
    suspend fun autoShip(on: Boolean, seen: String? = null) {
        if (state.getAndUpdate { it.copy(autoBusy = true) }.autoBusy) return
        val resume = project()?.autoShip == true
        state.update { it.copy(autoAsk = null, autoNotice = null) }
        if (on && seen.isNullOrBlank()) { state.update { it.copy(autoBusy = false, autoNotice = "Couldn\u2019t turn on auto ship. Try again.") }; return }
        val no = projects.setAutoShip(id, on, seen)
        val now = if (on && no?.conflict == true) ProjectParse.releaseFiles(no.body?.obj("releaseFiles")) else null
        state.update { s ->
            s.copy(autoBusy = false, autoAsk = now?.let { AutoShipAsk(it, resume, changed = true) }, autoNotice = when {
                no == null || now != null -> null
                no.offline -> "Couldn\u2019t turn ${if (on) "on" else "off"} auto ship: no connection."
                else -> no.message
            })
        }
    }

    // ---- ship

    /** Open the sheet and ask for a plan. Nothing runs. */
    suspend fun plan(version: String? = null) {
        state.update { it.copy(sheet = ShipSheetUi(loading = true, version = version ?: it.sheet?.version.orEmpty(), commands = it.sheet?.commands == true)) }
        try {
            val p = api.shipPlan(id, version?.trim()?.takeIf { it.isNotEmpty() })
            state.update { s -> if (s.sheet == null) s else s.copy(noPlanFor = null, sheet = ShipSheetUi(loading = false, plan = p, version = p.version ?: version.orEmpty(), commands = s.sheet.commands, askVersion = p.blockers.any { it.code == "version_needed" })) }
        } catch (e: ProjectsException) {
            state.update { s ->
                val sheet = when {
                    e.code == "no_plan" -> ShipSheetUi(loading = false, noPlan = e.message ?: "This project has no exact steps for shipping.")
                    e.code == "busy" -> ShipSheetUi(loading = false, busy = e.message)
                    else -> ShipSheetUi(loading = false, problem = if (e.offline) "Couldn\u2019t make a plan: no connection. Nothing was changed." else (e.message ?: "Couldn\u2019t make a plan.") , version = version.orEmpty())
                }
                s.copy(noPlanFor = if (e.code == "no_plan") project()?.agents?.version else s.noPlanFor, sheet = if (s.sheet == null) null else sheet)
            }
        }
    }

    fun closeSheet() = state.update { it.copy(sheet = null) }
    fun commands(show: Boolean) = state.update { it.copy(sheet = it.sheet?.copy(commands = show)) }
    fun askVersion(open: Boolean) = state.update { it.copy(sheet = it.sheet?.copy(askVersion = open)) }
    fun version(text: String) = state.update { it.copy(sheet = it.sheet?.copy(version = text.filter { c -> c.isDigit() || c == '.' }.take(20))) }

    /** Run exactly the plan on the sheet. True when it started (the sheet closes). */
    suspend fun ship(): Boolean {
        val sheet = state.value.sheet ?: return false
        val plan = sheet.plan?.takeIf { it.canShip } ?: return false
        if (sheet.starting) return false
        state.update { it.copy(sheet = sheet.copy(starting = true, problem = null)) }
        return try {
            val run = api.shipRun(id, plan.planId)
            projects.applyShip(id, run)
            state.update { it.copy(sheet = null, notice = null) }
            true
        } catch (e: ProjectsException) {
            val stale = ChangesLogic.staleReason(e.code)
            state.update { s -> s.copy(sheet = s.sheet?.copy(starting = false, stale = stale, busy = if (e.code == "busy") e.message else null,
                problem = if (stale != null || e.code == "busy") null else if (e.offline) "Couldn\u2019t start: no connection. Nothing was shipped." else (e.message ?: "Couldn\u2019t start.") + " Nothing was shipped.")) }
            false
        }
    }

    /** One tap, no question: the step in progress finishes, then it ends. */
    suspend fun stop() {
        if (state.value.stopping) return
        state.update { it.copy(stopping = true, notice = null) }
        try { api.shipStop(id)?.let { projects.applyShip(id, it) }; state.update { it.copy(stopping = false) } }
        catch (e: ProjectsException) {
            if (e.code == "conflict") { projects.reread(id); state.update { it.copy(stopping = false) } }
            else state.update { it.copy(stopping = false, notice = if (e.offline) "Couldn\u2019t stop it: no connection. It is still shipping." else (e.message ?: "Couldn\u2019t stop it.")) }
        }
    }
}
