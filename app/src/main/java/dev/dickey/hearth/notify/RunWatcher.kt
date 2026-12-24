package dev.dickey.hearth.notify

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.dickey.hearth.data.SessionsRepository
import dev.dickey.hearth.data.SettingsStore
import dev.dickey.hearth.data.TranscriptCache
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.StepText
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.net.PiHostClient
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/**
 * v1 notifications: a foreground service while a run is live and the app is in the background, plus a local notification
 * when a run finishes while the user is not looking at that conversation. No Google services; ntfy / UnifiedPush later.
 */
class RunWatcher(
    private val ctx: Context?,
    private val client: PiHostClient,
    private val sessions: SessionsRepository,
    private val settings: SettingsStore,
    private val cache: TranscriptCache,
    private val alerts: Alerts,
    private val visible: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    /** Pictures the assistant made, for the notification. */
    private val files: dev.dickey.hearth.net.FilesApi? = null,
    /** The notification settings of the profile that owns a conversation (null = unknown: notify). */
    private val quiet: (sessionId: String) -> dev.dickey.hearth.model.ProfileNotifications? = { null },
    private val clock: () -> java.time.LocalTime = { java.time.LocalTime.now() },
    /** The home-screen widgets (null = none). Fed from these same events: no timer of its own. */
    private val widgets: dev.dickey.hearth.widget.WidgetSink? = null,
    /** 1.29: the project a chat belongs to (null = a plain chat, or a server without projects). */
    private val project: (sessionId: String) -> dev.dickey.hearth.model.Project? = { null },
    /** Inbox: what the server says of the chat (null = nothing known, or a server without the Inbox: everything as before). */
    private val inbox: (sessionId: String) -> dev.dickey.hearth.data.InboxMark? = { null },
    /** Inbox: true when the run that just ended in an error is one the server calls failed. Always false on a server without the Inbox. */
    private val failed: suspend (sessionId: String) -> Boolean = { false },
) {
    /** Quiet hours and "off" hold back finished and automation notices only; an approval is urgent and always comes through. */
    private fun held(id: String) = quiet(id)?.silentAt(clock()) == true
    /** Only the foreground-service paths need the real thing. */
    private val notifier get() = alerts as Notifier
    private val liveStep = MutableStateFlow<Map<String, String>>(emptyMap())
    private var serviceOn = false
    private val wasRunning = HashSet<String>()
    private val asked = HashSet<String>()

    private suspend fun onAsk(session: String, card: dev.dickey.hearth.model.ApprovalCard) {
        if (!settings.notifyApproval.first()) return
        if (!NotifyLogic.mayNotify(session, sessions.current.value, sessions.info(session), automation = false)) return
        if (visible.value && sessions.open.value == session) return
        if (asked.add(card.id)) alerts.approvalAsk(project(session)?.name.orEmpty(), session, card.id, NotifyLogic.approvalNote(card))
    }

    fun start() {
        client.frames.onEach { f ->
            val id = f.sessionId ?: return@onEach
            when (f.type) {
                "pi.ui_request" -> f.raw.obj("request")?.let { r -> dev.dickey.hearth.feature.chat.ApprovalText.card(r)?.let { onAsk(id, it) } }
                "pending_ui" -> {
                    val live = f.raw.arr("pending")?.mapNotNull { (it as? JsonObject)?.str("id") }?.toSet().orEmpty()
                    asked.filter { it !in live }.forEach { asked.remove(it); alerts.clearApproval(it) }
                }
            }
        }.launchIn(scope)
        sessions.runChanges.onEach { onRun(it.sessionId, it.status) }.launchIn(scope)
        client.frames.onEach { f ->
            val ev = f.raw.obj("event") ?: return@onEach
            val id = f.sessionId ?: return@onEach
            if (ev.str("type") == "tool_execution_start") {
                val name = ev.str("toolName").orEmpty()
                val step = dev.dickey.hearth.feature.chat.StepItem("x", TranscriptReducer.kindOf(name), name, input = ev["args"]?.toString().orEmpty())
                liveStep.value = liveStep.value + (id to StepText.title(step))
                if (widgetOk(id)) widgets?.step(id, StepText.plain(step), step.kind.name.lowercase(), name)
            } else if (ev.str("type") == "subagent_status") {
                // Keep every subagent, not just the latest. Done/failed keep the entry and never idle:
                // the parent run is still going, so only the run-end path calls idle().
                if (widgetOk(id)) widgets?.subagent(id, ev)
            }
        }.launchIn(scope)
        combine(visible, sessions.sessions) { v, list -> !v && list.any { it.status == "streaming" || it.status == "needs_input" } }
            .onEach { wanted -> if (wanted) startService() else stopService() }.launchIn(scope)
        // keep the ongoing notification text fresh
        scope.launch { while (true) { delay(15_000); if (serviceOn) notifier.updateRunning(currentNotification()) } }
    }

    private fun running() = sessions.sessions.value.firstOrNull { it.status == "streaming" || it.status == "needs_input" }

    fun currentNotification(): android.app.Notification {
        val s = running()
        val started = s?.let { sessions.startedAt.value[it.id] }
        val min = if (started == null) 0 else ((System.currentTimeMillis() - started) / 60_000).toInt()
        val title = NotifyLogic.runningTitle(s?.id?.let { project(it)?.name })
        return notifier.running(s?.id, title, NotifyLogic.runningText(s?.id?.let { liveStep.value[it] }, min))
    }

    private fun startService() {
        if (serviceOn) return
        val ctx = ctx ?: return
        serviceOn = true
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, RunService::class.java)) }.onFailure { serviceOn = false }
    }

    private fun stopService() {
        if (!serviceOn) return
        serviceOn = false
        ctx?.stopService(Intent(ctx, RunService::class.java))
    }

    /** The Stop action on the ongoing notification. */
    fun stopRuns() {
        scope.launch {
            sessions.sessions.value.filter { it.status == "streaming" }.forEach { s ->
                runCatching { client.request("pi.command", s.id) { put("command", kotlinx.serialization.json.buildJsonObject { put("id", "abort-n"); put("type", "abort") }) } }
            }
        }
    }

    /** Test and hidden conversations never reach the widgets. */
    private fun widgetOk(id: String) = widgets != null && NotifyLogic.mayNotify(id, sessions.current.value, sessions.info(id), automation = sessions.info(id) != null)

    private suspend fun onRun(id: String, status: String) {
        if ((status == "streaming" || status == "needs_input") && widgetOk(id)) widgets?.project(id, project(id)?.name)
        if (status == "streaming") { wasRunning.add(id); if (widgetOk(id)) widgets?.running(id, sessions.startedAt.value[id] ?: System.currentTimeMillis(), false); return }
        if (status == "needs_input") { if (widgetOk(id)) widgets?.running(id, sessions.startedAt.value[id] ?: System.currentTimeMillis(), true); return }
        if (status != "idle" && status != "error") return
        liveStep.value = liveStep.value - id
        if (!wasRunning.remove(id)) return
        // The widget keeps the last reply's first line and when it came (read once; the notification below reuses it).
        var read: Reply? = null; var done = false
        suspend fun reply(): Reply? { if (!done) { read = lastReply(id); done = true }; return read }
        if (widgets != null && widgets.hasWidgets() && widgetOk(id)) widgets.idle(id, reply()?.text?.let { NotifyLogic.summary(it) }, System.currentTimeMillis())
        if (visible.value && sessions.open.value == id) return
        // Test conversations and anything that is not the main conversation or an automation never notify (checked again with the reply).
        if (!NotifyLogic.mayNotify(id, sessions.current.value, sessions.info(id), automation = sessions.info(id) != null)) return
        val reply = reply()
        val auto = reply?.automation
        if (!NotifyLogic.mayNotify(id, sessions.current.value, sessions.info(id), automation = auto != null)) return
        // The run ended because the agent asked something: the question is what is announced, not "finished".
        if (inbox(id)?.question == true) return
        if (held(id)) return
        // Inbox: a failed run says so, on the same channel as a finished one.
        if (status == "error" && failed(id)) {
            if (auto != null) { if (settings.notifyAutomation.first()) alerts.automation(id, auto, NotifyLogic.FAILED) }
            else if (settings.notifyDone.first()) alerts.done(id, NotifyLogic.failedTitle(project(id)?.name), NotifyLogic.FAILED)
            return
        }
        // Inbox: a snoozed chat stays quiet when a run in it finishes (a failure or an approval ends the snooze on the server).
        if (inbox(id)?.snoozed == true) return
        if (auto != null) { if (settings.notifyAutomation.first()) alerts.automation(id, auto, NotifyLogic.summary(reply.text)) }
        else if (settings.notifyDone.first()) {
            val text = NotifyLogic.summary(reply?.text)
            val pic = reply?.text?.let { dev.dickey.hearth.reply.ReplySpeech.firstPicture(it) }?.let { p -> files?.bytes(p, maxBytes = 6_000_000) }?.let { runCatching { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
            val (title, body) = NotifyLogic.doneNote(project(id), text)
            if (pic != null) alerts.donePicture(id, title, body, pic) else alerts.done(id, title, body)
        }
    }

    /** Read the newest assistant text without touching the chat's own cursor or cache. */
    private class Reply(val text: String?, val automation: String?)

    private suspend fun lastReply(id: String): Reply? {
        return try {
            val cached = cache.load(id)
            val since = cached.lastOrNull()?.str("id")
            val data = client.request("sessions.attach", id) { if (since != null) put("since", since) }
            val entries = data.arr("entries")?.mapNotNull { it as? JsonObject } ?: emptyList()
            // Detach only if the user is not in that chat.
            // The chat may have been opened while this was reading: then its screen holds the session and it stays attached.
            runCatching { client.detachUnless(id) { sessions.open.value == id } }
            val t = TranscriptReducer.fromEntries(entries)
            Reply((t.items.lastOrNull { it is AssistantItem && it.text.isNotBlank() } as? AssistantItem)?.text, (t.items.lastOrNull { it is dev.dickey.hearth.feature.chat.UserItem } as? dev.dickey.hearth.feature.chat.UserItem)?.automation)
        } catch (_: Exception) { null }
    }
}
