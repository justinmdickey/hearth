package dev.dickey.hearth.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import dev.dickey.hearth.App
import kotlinx.coroutines.launch

/** Allow or Deny straight from the notification. The answer goes over REST, so it works without the app open. */
class ApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(Notifier.EXTRA_APPROVAL) ?: return
        val allow = intent.action == Notifier.ACTION_ALLOW
        val c = (context.applicationContext as App).container
        val pending = goAsync()
        c.scope.launch {
            try { c.brainApi.answerApproval(id, allow); NotificationManagerCompat.from(context).cancel(id.hashCode()) }
            catch (_: Exception) { /* leave the notification: the buttons still work, or the chat does */ }
            finally { pending.finish() }
        }
    }
}
