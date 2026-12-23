package dev.dickey.hearth.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.dickey.hearth.App
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.AnswerResult
import dev.dickey.hearth.feature.chat.QuestionText
import dev.dickey.hearth.model.Asked
import dev.dickey.hearth.model.Question
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** An answer to a question straight from its notification, over REST. Everything the call needs is in the intent: the app may have been closed. */
class QuestionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val a = read(intent) ?: return
        val label = intent.getStringExtra(EXTRA_LABEL)?.takeIf { it in a.q.answers } ?: return
        val c = (context.applicationContext as App).container
        val pending = goAsync()
        val work = c.scope.launch { answer(c, a, label) }
        // The system gives a receiver about ten seconds. The call goes on after that for as long as the app lives.
        c.scope.launch { try { withTimeoutOrNull(9_000) { work.join() } } finally { pending.finish() } }
    }

    companion object {
        const val ACTION_ANSWER = "dev.dickey.hearth.ANSWER"
        private const val EXTRA_ID = "question"
        private const val EXTRA_CHAT = "chat"
        private const val EXTRA_PROFILE = "profile"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_ANSWERS = "answers"
        private const val EXTRA_LABEL = "label"

        fun write(i: Intent, a: Asked, label: String?): Intent = i.putExtra(EXTRA_ID, a.q.id).putExtra(EXTRA_CHAT, a.q.chatId).putExtra(EXTRA_PROFILE, a.profile)
            .putExtra(EXTRA_TEXT, a.q.question).putExtra(EXTRA_ANSWERS, a.q.answers.toTypedArray()).putExtra(EXTRA_LABEL, label)

        fun read(i: Intent): Asked? {
            fun s(k: String) = i.getStringExtra(k)?.takeIf { it.isNotEmpty() }
            return Asked(s(EXTRA_PROFILE) ?: return null, Question(s(EXTRA_ID) ?: return null, s(EXTRA_CHAT) ?: return null, s(EXTRA_TEXT) ?: return null, i.getStringArrayExtra(EXTRA_ANSWERS)?.toList().orEmpty()))
        }

        /** The answer, and what the notification says after it: gone when it was taken, what was answered instead, or the reason beside the same buttons. */
        suspend fun answer(c: AppContainer, a: Asked, label: String, alerts: Alerts = c.notifier) {
            val name = c.projectName(a.q.chatId).orEmpty()
            when (val r = c.questions.answer(a, label)) {
                AnswerResult.Taken -> alerts.clearQuestion(a.q.id)
                is AnswerResult.Settled -> { alerts.clearQuestion(a.q.id); alerts.questionSettled(name, a, QuestionText.settled(r.closed.message, r.closed.answer)) }
                is AnswerResult.Failed -> alerts.question(name, a, note = r.message, silent = true)
                AnswerResult.Busy -> {}
            }
        }
    }
}
