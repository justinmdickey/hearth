package dev.dickey.hearth.notify

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.content.ContextCompat
import dev.dickey.hearth.App

/**
 * Holds the process, and with it the one WebSocket to the agent server, while the app is in the background.
 * No wake lock: the socket's own ping keeps it honest and the client reconnects with backoff after Doze or a lost network.
 * The person can turn it off in Settings > Notifications.
 */
class ListenService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = (application as App).container
        startForeground(Notifier.ID_LISTEN, c.notifier.listening(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        return START_STICKY
    }

    companion object {
        fun start(ctx: Context): Boolean = runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, ListenService::class.java)) }.isSuccess
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, ListenService::class.java)) }
    }
}
