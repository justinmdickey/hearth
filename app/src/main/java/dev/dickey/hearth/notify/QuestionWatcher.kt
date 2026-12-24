package dev.dickey.hearth.notify

import dev.dickey.hearth.data.QuestionsState
import dev.dickey.hearth.model.Asked
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import java.io.File

/**
 * The questions this phone has already told the person about, on disk: a question is announced once, also when the app was closed
 * in between, and a notification from before that can still be taken away.
 */
class NotedQuestions(private val file: File) {
    private val ids: LinkedHashSet<String> = try { LinkedHashSet(file.takeIf { it.exists() }?.readLines().orEmpty().filter { it.isNotBlank() }) } catch (_: Exception) { LinkedHashSet() }
    @Synchronized fun all(): Set<String> = ids.toSet()
    /** False when it was noted before. */
    @Synchronized fun add(id: String): Boolean = ids.add(id).also { if (it) save() }
    @Synchronized fun remove(id: String) { if (ids.remove(id)) save() }
    private fun save() { try { file.parentFile?.mkdirs(); file.writeText(ids.joinToString("\n")) } catch (_: Exception) {} }
}

/** Says that a question waits, once, and takes that back when it is settled anywhere. Like an approval it comes through in quiet hours, but without a sound. */
class QuestionWatcher(
    private val state: Flow<QuestionsState>,
    private val alerts: Alerts,
    private val noted: NotedQuestions,
    private val wanted: suspend () -> Boolean,
    /** The person is looking at this chat: the question is on the screen already. */
    private val onScreen: (chat: String) -> Boolean,
    private val project: (chat: String) -> String?,
    private val title: (chat: String) -> String?,
    private val silent: (profile: String) -> Boolean,
    private val scope: CoroutineScope,
) {
    fun start() { state.onEach(::on).launchIn(scope) }

    private suspend fun on(s: QuestionsState) {
        for (id in noted.all()) {
            val a = s.waiting[id]
            if (a == null && (id in s.settled || s.loaded)) { alerts.clearQuestion(id); noted.remove(id) }
            // Put away for now: forgotten here, so that it is said again, once, when the snooze ends.
            else if (a != null && a.q.chatId in s.snoozed) { alerts.clearQuestion(id); noted.remove(id) }
        }
        for (a in s.waiting.values) {
            if (a.q.chatId in s.snoozed || a.q.id in noted.all() || !wanted() || NotifyLogic.isTest(title(a.q.chatId))) continue
            noted.add(a.q.id)
            if (!onScreen(a.q.chatId)) alerts.question(project(a.q.chatId).orEmpty(), a, silent = silent(a.profile))
        }
    }
}
