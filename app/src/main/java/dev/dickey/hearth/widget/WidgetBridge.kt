package dev.dickey.hearth.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/**
 * Pushes run events into the widgets. Event driven only: each event writes the state and wakes one collector, which redraws and then
 * waits for the next event (a short pause first so a burst of tool steps is one redraw). No timer, no polling, no wake lock;
 * the elapsed time on screen is a Chronometer the launcher counts by itself.
 */
class WidgetBridge(private val ctx: Context, scope: CoroutineScope, private val store: WidgetStore = WidgetStore(ctx)) : WidgetSink {
    private val dirty = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (u in dirty) {
                if (hasWidgets()) runCatching { ActionsWidget().updateAll(ctx); LiveWidget().updateAll(ctx) }.onFailure { android.util.Log.w("HearthWidget", "update failed", it) }
                delay(600)
            }
        }
    }

    override fun hasWidgets(): Boolean {
        val m = AppWidgetManager.getInstance(ctx)
        return listOf(ActionsWidgetReceiver::class.java, LiveWidgetReceiver::class.java).any { m.getAppWidgetIds(ComponentName(ctx, it)).isNotEmpty() }
    }

    private fun change(f: (WidgetState) -> WidgetState) { store.write(f(store.read())); dirty.trySend(Unit) }
    override fun running(sessionId: String, startedAt: Long, needsInput: Boolean) = change { WidgetReduce.running(it, sessionId, startedAt, needsInput) }
    override fun step(sessionId: String, title: String, kind: String, tool: String) = change { WidgetReduce.step(it, sessionId, title, kind, tool) }
    override fun idle(sessionId: String, line: String?, at: Long) = change { WidgetReduce.idle(it, sessionId, line, at) }
    override fun subagent(sessionId: String, event: JsonObject) = change { WidgetReduce.subagent(it, sessionId, event) }
    override fun project(sessionId: String, name: String?) { if (store.read().project != name) change { it.copy(project = name) } }
    override fun work(w: WidgetWork?) { if (store.read().work != w) change { it.copy(work = w) } }
    override fun profile(name: String?, accent: Long) { val s = store.read(); if (s.profile != name || s.accent != accent) change { it.copy(profile = name, accent = accent) } }
}
