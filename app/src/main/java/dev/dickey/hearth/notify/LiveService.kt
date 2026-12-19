package dev.dickey.hearth.notify

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.content.ContextCompat
import dev.dickey.hearth.App

/** Keeps live chat (mic, network, speaker) running with the screen locked, like a call. Lives only while live chat is open. */
class LiveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = (application as App).container
        if (intent?.action == Notifier.ACTION_END_LIVE) {
            c.liveEnd?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(Notifier.ID_LIVE, c.notifier.live(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        return START_NOT_STICKY
    }

    companion object {
        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, LiveService::class.java))
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, LiveService::class.java)) }
    }
}
