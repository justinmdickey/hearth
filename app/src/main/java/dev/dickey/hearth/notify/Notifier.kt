package dev.dickey.hearth.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.dickey.hearth.MainActivity
import dev.dickey.hearth.R

object NotifyLogic {
    /** The server's test-conversation rule: the name, ignoring leading spaces and case, starts with `test-` or `e2e-` or is exactly `test` or `e2e`. */
    fun isTest(name: String?): Boolean {
        val n = name.orEmpty().trimStart().lowercase()
        return n.startsWith("test-") || n.startsWith("e2e-") || n.trim() == "test" || n.trim() == "e2e"
    }

    /**
     * Only the owner's main conversation and automation runs may notify; never a test conversation, whatever its name or flag.
     * [info] is the server's row for it (null when the server does not list it, which is what hidden ones look like).
     */
    fun mayNotify(id: String, current: String?, info: dev.dickey.hearth.model.SessionInfo?, automation: Boolean): Boolean {
        if (info != null && (info.hidden || isTest(info.name))) return false
        if (id == current) return true
        return automation && info != null
    }

    /** First line of the answer, trimmed for a notification. */
    /** What a finished run says: the first sentence with all markup removed; a reply with no sentence names what it holds. */
    fun summary(text: String?): String = if (text.isNullOrBlank()) "" else dev.dickey.hearth.reply.ReplySpeech.notification(text).take(140)

    fun firstLine(text: String?): String = text.orEmpty().lineSequence().map { it.trim().trimStart('#', '*', '-', ' ') }.firstOrNull { it.isNotEmpty() }?.take(140).orEmpty()

    /** "Hearth wants to: run a command" -> "run a command". */
    fun approvalSummary(title: String): String = title.removePrefix("Hearth wants to:").removePrefix("Hearth wants to").trim().ifBlank { title.ifBlank { "do something" } }

    fun runningText(step: String?, minutes: Int): String = step ?: if (minutes < 1) "Working" else "Working · $minutes min"
}

/** What the app says to the person while it is not on screen. A seam, so tests need no Android. */
interface Alerts {
    fun done(sessionId: String, title: String, text: String)
    /** A reply that holds a picture shows the picture. */
    fun donePicture(sessionId: String, title: String, text: String, picture: android.graphics.Bitmap) { done(sessionId, title, text) }
    fun automation(sessionId: String, name: String, text: String)
    fun approval(sessionId: String, approvalId: String, summary: String)
    fun clearApproval(approvalId: String)
}

class Notifier(private val ctx: Context) : Alerts {
    companion object {
        const val CH_RUNS = "runs"
        const val CH_DONE = "done"
        const val CH_ASK = "ask"
        const val CH_LISTEN = "listen"
        const val ID_LISTEN = 1003
        const val EXTRA_APPROVAL = "approval"
        const val ACTION_ALLOW = "dev.dickey.hearth.ALLOW"
        const val ACTION_DENY = "dev.dickey.hearth.DENY"
        const val ID_RUN = 1001
        const val ID_LIVE = 1002
        const val EXTRA_SESSION = "session"
        const val ACTION_STOP = "dev.dickey.hearth.STOP"
        const val ACTION_END_LIVE = "dev.dickey.hearth.END_LIVE"
    }

    init {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_RUNS, ctx.getString(R.string.channel_runs), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, ctx.getString(R.string.channel_done), NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_ASK, ctx.getString(R.string.channel_ask), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_LISTEN, ctx.getString(R.string.channel_listen), NotificationManager.IMPORTANCE_LOW))
    }

    private fun open(sessionId: String?): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        if (sessionId != null) i.putExtra(EXTRA_SESSION, sessionId)
        return PendingIntent.getActivity(ctx, sessionId.hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun running(sessionId: String?, title: String, text: String): Notification {
        val stop = PendingIntent.getService(ctx, 7, Intent(ctx, RunService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_SESSION, sessionId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(ctx, CH_RUNS)
            .setSmallIcon(R.drawable.ic_stat_hearth).setContentTitle(title).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open(sessionId)).setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .addAction(0, "Stop", stop).build()
    }

    /** The lasting notification of a live chat: tap to return, End to hang up. */
    fun live(): Notification {
        val end = PendingIntent.getService(ctx, 8, Intent(ctx, LiveService::class.java).setAction(ACTION_END_LIVE), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(ctx, CH_RUNS)
            .setSmallIcon(R.drawable.ic_stat_hearth).setContentTitle("Hearth").setContentText("Live chat")
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open(null)).setCategory(NotificationCompat.CATEGORY_CALL)
            .addAction(0, "End", end).build()
    }

    fun updateRunning(n: Notification) { if (canPost()) NotificationManagerCompat.from(ctx).notify(ID_RUN, n) }

    /** The lasting "Hearth is listening" notification of the background connection. Quiet, no sound, no badge. */
    fun listening(): Notification = NotificationCompat.Builder(ctx, CH_LISTEN)
        .setSmallIcon(R.drawable.ic_stat_hearth).setContentTitle("Hearth is listening")
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setShowWhen(false).setContentIntent(open(null)).setCategory(NotificationCompat.CATEGORY_SERVICE).build()

    override fun automation(sessionId: String, name: String, text: String) = done(sessionId, name.ifBlank { "Automation" }, text)

    override fun approval(sessionId: String, approvalId: String, summary: String) {
        if (!canPost()) return
        fun act(action: String, code: Int) = PendingIntent.getBroadcast(ctx, approvalId.hashCode() + code,
            Intent(ctx, ApprovalReceiver::class.java).setAction(action).putExtra(EXTRA_APPROVAL, approvalId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, CH_ASK).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle("Hearth needs your OK").setContentText(summary).setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE).setAutoCancel(true).setContentIntent(open(sessionId))
            .addAction(0, "Allow", act(ACTION_ALLOW, 1)).addAction(0, "Deny", act(ACTION_DENY, 2)).build()
        NotificationManagerCompat.from(ctx).notify(approvalId.hashCode(), n)
    }

    override fun clearApproval(approvalId: String) { NotificationManagerCompat.from(ctx).cancel(approvalId.hashCode()) }

    override fun done(sessionId: String, title: String, text: String) {
        if (!canPost()) return
        val n = NotificationCompat.Builder(ctx, CH_DONE).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle(title).setContentText(text.ifEmpty { "Finished" }).setAutoCancel(true).setContentIntent(open(sessionId)).build()
        NotificationManagerCompat.from(ctx).notify(sessionId.hashCode(), n)
    }

    override fun donePicture(sessionId: String, title: String, text: String, picture: android.graphics.Bitmap) {
        if (!canPost()) return
        val n = NotificationCompat.Builder(ctx, CH_DONE).setSmallIcon(R.drawable.ic_stat_hearth).setLargeIcon(picture)
            .setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as android.graphics.Bitmap?))
            .setContentTitle(title).setContentText(text.ifEmpty { "Picture" }).setAutoCancel(true).setContentIntent(open(sessionId)).build()
        NotificationManagerCompat.from(ctx).notify(sessionId.hashCode(), n)
    }

    private fun canPost() = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}
