package dev.dickey.hearth.widget

import android.content.Context
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonObject

/** One live subagent, as reported by a `subagent_status` frame. The widget shows all of them, not just the latest. */
data class WidgetSubagent(val callId: String, val description: String, val state: String, val step: String? = null, val elapsedMs: Long = 0) {
    val displayText: String get() = when (state) {
        "running" -> step?.takeIf { it.isNotBlank() }?.let { "$description — $it" } ?: description
        "done" -> "$description — done"
        "failed" -> "$description — failed"
        "queued" -> "$description — waiting"
        else -> description
    }

    /** The right-aligned meta, mirroring SubagentCardLogic.meta: state word plus duration. */
    val meta: String get() = when (state) {
        "running" -> mmss(elapsedMs) ?: "Running"
        "queued" -> "Queued"
        "done" -> mmss(elapsedMs)?.let { "Done · $it" } ?: "Done"
        "failed" -> mmss(elapsedMs)?.let { "Failed · $it" } ?: "Failed"
        else -> state.replaceFirstChar { it.uppercase() }
    }

    /** m:ss, zero-padded seconds; null when there is no elapsed time to show. */
    private fun mmss(ms: Long): String? {
        if (ms <= 0) return null
        val total = (ms / 1000).coerceAtLeast(0)
        return "${total / 60}:${"%02d".format(total % 60)}"
    }
}

/** 1.29: a project that is shipping or ready to ship, for the widget. [kind]: "shipping" or "ready". [chatId]: what a tap opens. */
data class WidgetWork(val kind: String, val project: String, val main: String, val small: String, val chatId: String? = null) {
    val chip get() = if (kind == "shipping") "Shipping" else "Ready to ship"
}

/** Which project the widget speaks of when no chat is working or asking: one that is shipping first, then one that is ready to ship. Pure. */
object WidgetWorkLogic {
    fun of(projects: List<dev.dickey.hearth.model.Project>): WidgetWork? {
        val live = projects.filter { !it.archived && it.name.isNotBlank() }
        live.firstOrNull { it.ship?.running == true }?.let { p ->
            val steps = p.ship!!.steps
            val at = steps.indexOfFirst { it.status == "running" }.let { if (it >= 0) it else steps.count { s -> s.status == "done" || s.status == "skipped" }.coerceAtMost(steps.size - 1) }
            val step = steps.getOrNull(at)
            return WidgetWork("shipping", p.name, if (step != null) "Step ${at + 1} of ${steps.size}" else "Shipping", step?.title?.takeIf { it.isNotBlank() } ?: "Tap to open", p.lastChatId)
        }
        live.firstOrNull { dev.dickey.hearth.feature.projects.ProjectLogic.shownState(it) == dev.dickey.hearth.model.ProjectState.ReadyToShip }?.let { p ->
            val n = p.changes?.files ?: 0
            // "Checks passed" only when they did: unknown or not run is never shown as passed.
            return WidgetWork("ready", p.name, if (n == 1) "1 file changed" else if (n > 1) "$n files changed" else "Ready to ship",
                if (p.checks.status == dev.dickey.hearth.model.CheckStatus.Passed) "Checks passed · tap to open" else "Tap to open", p.lastChatId)
        }
        return null
    }
}

/** What the live widget shows. Kept on disk so a widget drawn after the process died still has something true to say. */
data class WidgetState(
    val phase: Phase = Phase.None,
    val sessionId: String? = null,
    /** "Searching · lentil stew", and the kind of step (search, read, thought, tool) and the raw tool name. */
    val step: String? = null, val stepKind: String = "tool", val tool: String? = null,
    /** Wall-clock start of the run (ms). */
    val startedAt: Long = 0,
    val replyLine: String? = null, val replyAt: Long = 0,
    val profile: String? = null, val accent: Long = 0xFFE9B949,
    /** 1.29: the project the chat on the widget belongs to (null = a plain chat). */
    val project: String? = null,
    /** Live subagents in first-seen order, capped at 4. */
    val subagents: List<WidgetSubagent> = emptyList(),
    /** 1.29: shown when no chat is working or asking. */
    val work: WidgetWork? = null,
) {
    enum class Phase { None, Running, NeedsInput, Idle }
}

/** Where the widgets read from and RunWatcher writes to. A seam, so tests need no Android. */
interface WidgetSink {
    /** False when no Hearth widget is on a home screen: callers skip the work. */
    fun hasWidgets(): Boolean
    fun running(sessionId: String, startedAt: Long, needsInput: Boolean)
    fun step(sessionId: String, title: String, kind: String, tool: String)
    fun idle(sessionId: String, line: String?, at: Long)
    fun subagent(sessionId: String, event: kotlinx.serialization.json.JsonObject)
    fun profile(name: String?, accent: Long)
    /** 1.29: the project of the chat that is on the widget now. */
    fun project(sessionId: String, name: String?) {}
    /** 1.29: the project that is shipping or ready to ship, or null. */
    fun work(w: WidgetWork?) {}
}

class WidgetStore(ctx: Context) {
    private companion object { val live = kotlinx.coroutines.flow.MutableStateFlow(WidgetState()); @Volatile var seeded = false }
    private val p = ctx.applicationContext.getSharedPreferences("hearth_widget", Context.MODE_PRIVATE)

    fun read(): WidgetState = WidgetState(
        phase = runCatching { WidgetState.Phase.valueOf(p.getString("phase", null) ?: "None") }.getOrDefault(WidgetState.Phase.None),
        sessionId = p.getString("session", null), step = p.getString("step", null), stepKind = p.getString("kind", "tool") ?: "tool", tool = p.getString("tool", null),
        startedAt = p.getLong("started", 0), replyLine = p.getString("line", null), replyAt = p.getLong("at", 0),
        profile = p.getString("profile", null), project = p.getString("project", null), accent = p.getLong("accent", 0xFFE9B949),
        subagents = readSubagents(),
        work = p.getString("workKind", null)?.let { k -> WidgetWork(k, p.getString("workProject", "") ?: "", p.getString("workMain", "") ?: "", p.getString("workSmall", "") ?: "", p.getString("workChat", null)) },
    )

    private fun readSubagents(): List<WidgetSubagent> = runCatching {
        val raw = p.getString("subagents", null) ?: return emptyList()
        val arr = org.json.JSONArray(raw)
        val out = ArrayList<WidgetSubagent>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val callId = o.optString("callId").trim().takeIf { it.isNotEmpty() } ?: continue
            val description = o.optString("description").trim().takeIf { it.isNotEmpty() } ?: continue
            out += WidgetSubagent(
                callId = callId,
                description = description,
                state = o.optString("state").trim().takeIf { it.isNotEmpty() } ?: "running",
                step = if (o.isNull("step")) null else o.optString("step").trim().takeIf { it.isNotEmpty() },
                elapsedMs = o.optLong("elapsedMs", 0).coerceAtLeast(0),
            )
        }
        out
    }.getOrDefault(emptyList())

    private fun writeSubagents(s: WidgetState): String = runCatching {
        val arr = org.json.JSONArray()
        for (sub in s.subagents) {
            arr.put(org.json.JSONObject()
                .put("callId", sub.callId)
                .put("description", sub.description)
                .put("state", sub.state)
                .put("step", sub.step ?: org.json.JSONObject.NULL)
                .put("elapsedMs", sub.elapsedMs))
        }
        arr.toString()
    }.getOrDefault("[]")

    /** The state as a flow, so a widget session that is already open recomposes on its own when RunWatcher writes. */
    fun flow(): kotlinx.coroutines.flow.StateFlow<WidgetState> = live.also { if (!seeded) { seeded = true; live.value = read() } }

    fun write(s: WidgetState) {
        live.value = s; seeded = true
        p.edit().putString("phase", s.phase.name).putString("session", s.sessionId).putString("step", s.step).putString("kind", s.stepKind).putString("tool", s.tool)
            .putLong("started", s.startedAt).putString("line", s.replyLine).putLong("at", s.replyAt).putString("profile", s.profile).putString("project", s.project).putLong("accent", s.accent).putString("subagents", writeSubagents(s))
            .putString("workKind", s.work?.kind).putString("workProject", s.work?.project).putString("workMain", s.work?.main).putString("workSmall", s.work?.small).putString("workChat", s.work?.chatId).apply()
    }
}

/** The pure part of what happens to the state on each event (no Android), so it can be tested. */
object WidgetReduce {
    fun running(s: WidgetState, session: String, startedAt: Long, needsInput: Boolean): WidgetState {
        val fresh = s.sessionId != session || s.phase == WidgetState.Phase.Idle || s.phase == WidgetState.Phase.None
        return s.copy(phase = if (needsInput) WidgetState.Phase.NeedsInput else WidgetState.Phase.Running, sessionId = session, startedAt = startedAt,
            step = if (fresh) null else s.step, stepKind = if (fresh) "tool" else s.stepKind, tool = if (fresh) null else s.tool,
            subagents = if (fresh) emptyList() else s.subagents)
    }
    fun step(s: WidgetState, session: String, title: String, kind: String, tool: String): WidgetState =
        s.copy(phase = if (s.phase == WidgetState.Phase.NeedsInput && s.sessionId == session) s.phase else WidgetState.Phase.Running, sessionId = session, step = title, stepKind = kind, tool = tool,
            startedAt = if (s.sessionId == session && s.startedAt > 0) s.startedAt else System.currentTimeMillis())
    /**
     * The one-line widget text for a `subagent_status` pi.event frame, or null when the widget should not change
     * (queued, unknown state, or a missing description). Done and failed stay steps, not idle: the parent run is
     * still going, and only RunWatcher's run-end path calls [idle].
     */
    fun subagentStepText(event: JsonObject): String? {
        val description = event.str("description")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when (event.str("state")) {
            "running" -> event.str("step")?.trim()?.takeIf { it.isNotEmpty() }?.let { "$description — $it" } ?: description
            "done" -> "$description — done"
            "failed" -> "$description — failed"
            else -> null
        }
    }
    /**
     * Upsert one `subagent_status` frame by callId, preserving first-seen order and capping the list at 4
     * (oldest dropped). Done and failed keep the entry: the parent run is still going, so this never idles.
     * A missing/blank callId or description leaves the state unchanged.
     */
    fun subagent(s: WidgetState, session: String, event: JsonObject): WidgetState {
        val callId = event.str("callId")?.trim()?.takeIf { it.isNotEmpty() } ?: return s
        val description = event.str("description")?.trim()?.takeIf { it.isNotEmpty() } ?: return s
        val state = event.str("state")?.trim()?.takeIf { it.isNotEmpty() } ?: "running"
        val updated = WidgetSubagent(callId, description, state, event.str("step")?.trim()?.takeIf { it.isNotEmpty() }, event.long("elapsedMs")?.coerceAtLeast(0) ?: 0)
        val updatedList = if (s.subagents.any { it.callId == callId }) s.subagents.map { if (it.callId == callId) updated else it } else s.subagents + updated
        return s.copy(
            phase = if (s.phase == WidgetState.Phase.NeedsInput && s.sessionId == session) s.phase else WidgetState.Phase.Running,
            sessionId = session,
            startedAt = if (s.sessionId == session && s.startedAt > 0) s.startedAt else System.currentTimeMillis(),
            subagents = updatedList.takeLast(4),
        )
    }
    fun idle(s: WidgetState, session: String, line: String?, at: Long): WidgetState =
        s.copy(phase = WidgetState.Phase.Idle, sessionId = session, step = null, tool = null, startedAt = 0, replyLine = line?.takeIf { it.isNotBlank() } ?: s.replyLine, replyAt = at, subagents = emptyList())
}
