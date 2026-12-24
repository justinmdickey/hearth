package dev.dickey.hearth.notify

import dev.dickey.hearth.data.RemindersState
import dev.dickey.hearth.data.WaitingReminder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** Says a reminder once ([noted] is on disk), again when a snooze over it ends, and takes it back when it was seen or settled anywhere. */
class ReminderWatcher(
    private val state: Flow<RemindersState>,
    private val alerts: Alerts,
    private val noted: NotedQuestions,
    private val wanted: suspend () -> Boolean,
    /** The person is looking at this chat: the reminder is on the screen already. */
    private val onScreen: (chat: String) -> Boolean,
    /** Shown without a sound. Quiet hours are no reason: a reminder has the time the person asked for. */
    private val silent: (profile: String?) -> Boolean,
    private val scope: CoroutineScope,
) {
    fun start() { state.onEach(::on).launchIn(scope) }

    private suspend fun on(s: RemindersState) {
        val open = s.waiting.values.filter { !it.snoozed }
        for (key in noted.all()) {
            if (open.any { it.key == key }) continue
            val chat = key.substringBeforeLast('@')
            // Not known yet whether it still waits.
            if (!s.loaded && chat !in s.waiting) continue
            noted.remove(key)
            // A newer one of the same chat takes its place by itself.
            if (open.none { it.chat.id == chat }) alerts.clearReminder(chat)
        }
        for (w in open) {
            if (w.key in noted.all() || !wanted() || NotifyLogic.isTest(w.chat.title)) continue
            noted.add(w.key)
            if (!onScreen(w.chat.id)) alerts.reminder(w, silent = silent(w.chat.profileId))
        }
    }
}
