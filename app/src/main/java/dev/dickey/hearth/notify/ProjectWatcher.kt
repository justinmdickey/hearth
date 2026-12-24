package dev.dickey.hearth.notify

import dev.dickey.hearth.data.ProjectsState
import dev.dickey.hearth.model.CheckStatus
import dev.dickey.hearth.model.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** What a project's Ship, checks and download were doing when it was last seen. */
data class ProjectSeen(val ship: String?, val checks: CheckStatus, val clone: String?)

/** One result worth a notification. [once] names the event, so the same result is never told twice. */
data class ProjectNote(val once: String, val projectId: String, val chatId: String?, val title: String, val text: String)

/**
 * 1.29: Ship is long, so the person leaves the app. When it ends (or checks fail, or a download ends) the phone says so.
 * Only a change that was seen happening is told: a project first seen in its end state says nothing. Pure.
 */
object ProjectNotes {
    fun seen(p: Project) = ProjectSeen(p.ship?.status, p.checks.status, p.clone?.status)

    fun notes(before: ProjectSeen?, p: Project): List<ProjectNote> {
        if (before == null || p.name.isBlank()) return emptyList()
        val out = ArrayList<ProjectNote>()
        fun add(once: String, title: String, text: String) { out += ProjectNote(once, p.id, p.lastChatId, title, text) }
        val run = p.ship
        if (before.ship == "running" && run != null && run.status != "running") {
            val m = run.steps.size
            val version = run.version?.takeIf { it.isNotBlank() }
            val said = run.message?.takeIf { it.isNotBlank() }
            when (run.status) {
                "done" -> add("ship:${run.id}", "${p.name} shipped" + (version?.let { " $it" } ?: ""), if (m == 1) "The one step finished." else if (m > 1) "All $m steps finished." else "It finished.")
                "stopped" -> add("ship:${run.id}", "${p.name}: shipping stopped", run.steps.count { it.status == "done" }.let { n -> if (m > 0) "Stopped after step $n of $m." else "Stopped." })
                // Failed, interrupted, or a word this app does not know: never called shipped.
                else -> add("ship:${run.id}", "${p.name}: shipping failed", run.steps.firstOrNull { it.status == "failed" }?.let { "Step ${it.n} failed: ${it.title.trimEnd('.')}." } ?: said ?: "It did not finish. Open the project to see where it stopped.")
            }
        }
        if (before.checks == CheckStatus.Running && p.checks.status == CheckStatus.Failed)
            add("checks:${p.id}:${p.checks.at ?: 0}", "${p.name}: checks failed", p.checks.summary?.takeIf { it.isNotBlank() } ?: "Checks failed.")
        if (before.clone == "cloning") {
            if (p.clone == null || p.clone.status == "done" || p.clone.status == "ready") add("clone:${p.id}:done", "${p.name} is ready", "The download finished.")
            else if (p.clone.failed) add("clone:${p.id}:failed", "${p.name}: download failed", p.clone.message?.takeIf { it.isNotBlank() } ?: "Open the project to try again.")
        }
        return out
    }
}

/** Watches the project list (kept fresh by the server's pushes) and posts [ProjectNotes]. */
class ProjectWatcher(
    private val projects: StateFlow<ProjectsState>,
    private val alerts: Alerts,
    /** The project the person is looking at right now (its chat is open and the app is on screen), or null. */
    private val watching: () -> String?,
    /** Finished-work notifications are on, and it is not this chat's profile's quiet time. */
    private val allowed: suspend (chatId: String?) -> Boolean,
    private val scope: CoroutineScope,
) {
    private var profile: String? = null
    private val seen = HashMap<String, ProjectSeen>()
    private val told = LinkedHashSet<String>()

    fun start() { projects.onEach { on(it) }.launchIn(scope) }

    @Synchronized private fun changes(st: ProjectsState): List<ProjectNote> {
        // Another profile's list: nothing in it was seen happening.
        if (st.profile != profile) { profile = st.profile; seen.clear() }
        val out = ArrayList<ProjectNote>()
        st.projects.forEach { p ->
            ProjectNotes.notes(seen[p.id], p).forEach { n -> if (told.add(n.once)) out += n }
            seen[p.id] = ProjectSeen(
                // A late "running" for a run that was already told as ended does not arm it again.
                p.ship?.let { r -> if ("ship:${r.id}" in told) "told" else r.status }, p.checks.status, p.clone?.status,
            )
        }
        seen.keys.retainAll(st.projects.map { it.id }.toSet())
        while (told.size > 200) told.remove(told.first())
        return out
    }

    private suspend fun on(st: ProjectsState) {
        // Projects that were not read yet are not projects that are gone.
        if (!st.available || !st.loaded && st.projects.isEmpty()) return
        changes(st).forEach { n ->
            if (watching() == n.projectId) return@forEach
            if (!allowed(n.chatId)) return@forEach
            // A checks result replaces the chat's own "is done · checks running" notification; the others stand beside it.
            if (n.once.startsWith("checks:") && n.chatId != null) alerts.done(n.chatId, n.title, n.text) else alerts.project(n.once.substringBefore(':') + ":" + n.projectId, n.chatId, n.title, n.text)
        }
    }
}
