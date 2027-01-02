package dev.dickey.hearth.model

import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The four columns of a project's board, in board order. Older servers send "backlog" or "ready"; both land in To Do. Unknown values never become further along than To Do. */
enum class TrackerColumn(val wire: String, val label: String) {
    ToDo("todo", "To Do"), InProgress("in_progress", "In Progress"), Review("review", "Review"), Done("done", "Done");
    companion object { fun of(s: String?) = when (s) { "todo", "backlog", "ready" -> ToDo; "in_progress" -> InProgress; "review" -> Review; "done" -> Done; else -> ToDo } }
}

val TRACKER_COLUMNS = TrackerColumn.values().toList()

/** What a task's checks say. Not run is its own answer, never drawn as passed. */
enum class TrackerChecks(val wire: String, val label: String) {
    NotRun("not_run", "Checks not run"), Passed("passed", "Checks passed"), Failed("failed", "Checks failed"), Running("running", "Checks running");
    companion object { fun of(s: String?) = values().firstOrNull { it.wire == s } ?: NotRun }
}

enum class TrackerAgentState(val wire: String, val label: String) {
    Queued("queued", "Queued"), Running("running", "Running"), Done("done", "Done"), Failed("failed", "Failed");
    companion object { fun of(s: String?) = values().firstOrNull { it.wire == s } ?: Queued }
}

data class TrackerHistory(val at: Long, val actor: String, val text: String)

data class TrackerTask(
    val id: String, val projectId: String, val title: String, val detail: String = "", val column: TrackerColumn = TrackerColumn.ToDo,
    val blocked: Boolean = false, val blockedReason: String? = null, val assignee: String? = null, val chatId: String? = null,
    val model: String? = null, val checks: TrackerChecks = TrackerChecks.NotRun, val reviewer: String? = null,
    val createdAt: Long = 0L, val startedAt: Long? = null, val updatedAt: Long = 0L, val finishedAt: Long? = null,
    val history: List<TrackerHistory> = emptyList(),
) {
    /** The one line under a card's title: who is on it, on what model, and how its checks stand. */
    fun cardLine(): String = listOfNotNull(assignee, model, if (column != TrackerColumn.ToDo) checks.label else null, if (blocked) "Blocked" else null).filter { it.isNotBlank() }.joinToString(" · ")
}

data class TrackerAgent(val id: String, val name: String, val state: TrackerAgentState, val task: String? = null, val step: String = "", val elapsedMs: Long = 0L)

data class ProjectTracker(val projectId: String, val rev: Long = 0L, val updatedAt: Long = 0L, val tasks: List<TrackerTask> = emptyList(), val agents: List<TrackerAgent> = emptyList())

object TrackerParse {
    private fun JsonObject.text(k: String): String? = str(k)?.takeIf { it.isNotBlank() }

    fun task(o: JsonObject?): TrackerTask? {
        o ?: return null
        val id = o.str("id") ?: return null
        return TrackerTask(id, o.str("projectId").orEmpty(), o.text("title") ?: "Untitled task", o.str("detail").orEmpty(), TrackerColumn.of(o.str("column")),
            o.bool("blocked") == true, o.text("blockedReason"), o.text("assignee"), o.text("chatId"), o.text("model"), TrackerChecks.of(o.str("checks")), o.text("reviewer"),
            o.long("createdAt") ?: 0L, o.long("startedAt"), o.long("updatedAt") ?: 0L, o.long("finishedAt"),
            o.arr("history")?.mapNotNull { it as? JsonObject }?.mapNotNull { TrackerHistory(it.long("at") ?: 0L, it.str("actor").orEmpty(), it.str("text").orEmpty()) }.orEmpty())
    }

    fun agent(o: JsonObject?): TrackerAgent? {
        o ?: return null
        val id = o.str("id") ?: return null
        return TrackerAgent(id, o.str("name").orEmpty(), TrackerAgentState.of(o.str("state")), o.text("task"), o.str("step").orEmpty(), (o.long("elapsedMs") ?: 0L).coerceAtLeast(0L))
    }

    fun tracker(o: JsonObject?): ProjectTracker? {
        o ?: return null
        val id = o.str("projectId") ?: return null
        return ProjectTracker(id, o.long("rev") ?: 0L, o.long("updatedAt") ?: 0L,
            o.arr("tasks")?.mapNotNull { task(it as? JsonObject) }.orEmpty(),
            o.arr("agents")?.mapNotNull { agent(it as? JsonObject) }.orEmpty())
    }
}

object TrackerLogic {
    fun tasksInColumn(t: ProjectTracker, c: TrackerColumn): List<TrackerTask> = t.tasks.filter { it.column == c }
    fun counts(t: ProjectTracker): List<Pair<TrackerColumn, Int>> = TRACKER_COLUMNS.map { it to t.tasks.count { task -> task.column == it } }
    /** In review, checks not failed, and a reviewer other than the assignee. The server still decides. */
    fun canApprove(task: TrackerTask): Boolean = task.column == TrackerColumn.Review && task.checks != TrackerChecks.Failed && task.reviewer != null && task.reviewer != task.assignee
    fun approveOffReason(task: TrackerTask): String? = when {
        task.column != TrackerColumn.Review -> "Only a task in review can be approved."
        task.checks == TrackerChecks.Failed -> "Approve stays off until the checks pass."
        task.reviewer == null -> "No reviewer is named for this task."
        task.reviewer == task.assignee -> "The reviewer must not be the assignee."
        else -> null
    }
}
