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
    /** First line of the answer, trimmed for a notification. */
    fun firstLine(text: String?): String = text.orEmpty().lineSequence().map { it.trim().trimStart('#', '*', '-', ' ') }.firstOrNull { it.isNotEmpty() }?.take(140).orEmpty()

    fun runningText(step: String?, minutes: Int): String = step ?: if (minutes < 1) "Working" else "Working · $minutes min"
}

class Notifier(private val ctx: Context) {
    companion object {
        const val CH_RUNS = "runs"
        const val CH_DONE = "done"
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

    fun done(sessionId: String, title: String, text: String) {
        if (!canPost()) return
        val n = NotificationCompat.Builder(ctx, CH_DONE).setSmallIcon(R.drawable.ic_stat_hearth)
            .setContentTitle(title).setContentText(text.ifEmpty { "Finished" }).setAutoCancel(true).setContentIntent(open(sessionId)).build()
        NotificationManagerCompat.from(ctx).notify(sessionId.hashCode(), n)
    }

    private fun canPost() = ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}
