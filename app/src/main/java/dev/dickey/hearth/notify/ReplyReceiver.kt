package dev.dickey.hearth.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import dev.dickey.hearth.App
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.ReplyResult
import dev.dickey.hearth.data.ReplySender
import dev.dickey.hearth.model.Asked
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Where a reply typed in a notification goes, and the notification it was typed in. [notice] is new for every notification shown. */
data class ReplyTo(val chat: String, val profile: String, val title: String, val notice: String, val noteId: Int, val asked: Asked? = null)

/** The text typed in a notification, sent over REST as an ordinary message. It never answers an approval: no notification of one has a reply. */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val to = read(intent) ?: return
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_TEXT)?.toString()?.trim().orEmpty()
        val c = (context.applicationContext as App).container
        val pending = goAsync()
        val work = c.scope.launch { reply(c, to, text) }
        // The system gives a receiver about ten seconds. The message is on disk by then and the call goes on for as long as the app lives.
        c.scope.launch { try { if (withTimeoutOrNull(9_000) { work.join() } == null) c.notifier.replyState(to, NotifyLogic.SENDING, false) } finally { pending.finish() } }
    }

    companion object {
        const val ACTION_REPLY = "dev.dickey.hearth.REPLY"
        const val KEY_TEXT = "reply"
        private const val CHAT = "to_chat"; private const val PROFILE = "to_profile"; private const val TITLE = "to_title"; private const val NOTICE = "to_notice"; private const val NOTE = "to_note"

        fun write(i: Intent, to: ReplyTo): Intent = i.putExtra(CHAT, to.chat).putExtra(PROFILE, to.profile).putExtra(TITLE, to.title).putExtra(NOTICE, to.notice).putExtra(NOTE, to.noteId)
            .also { if (to.asked != null) QuestionReceiver.write(it, to.asked, null) }
        fun read(i: Intent): ReplyTo? {
            fun s(k: String) = i.getStringExtra(k)?.takeIf { it.isNotEmpty() }
            return ReplyTo(s(CHAT) ?: return null, s(PROFILE) ?: return null, i.getStringExtra(TITLE).orEmpty(), s(NOTICE) ?: return null, i.getIntExtra(NOTE, 0), QuestionReceiver.read(i))
        }

        /** Sends, and always gives the notification a new state: until then Android shows the typed text as on its way. */
        suspend fun reply(c: AppContainer, to: ReplyTo, text: String, alerts: Alerts = c.notifier) {
            if (text.isBlank()) return alerts.replyState(to, NotifyLogic.NOTHING, false)
            when (val r = c.replies.send(to.chat, to.profile, text, ReplySender.requestId(to.notice, text))) {
                ReplyResult.Sent -> alerts.replyState(to, NotifyLogic.sent(text), true)
                ReplyResult.Busy -> {}
                // The words are in the notification too: also when the phone could not keep them.
                is ReplyResult.NotSent -> alerts.replyState(to, NotifyLogic.notSent(r.message, r.kept, text), false)
            }
        }
    }
}
