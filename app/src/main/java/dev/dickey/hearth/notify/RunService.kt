package dev.dickey.hearth.notify

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dev.dickey.hearth.App

/** Foreground service that exists only while a run is live and the app is in the background. It holds the process, and with it the socket. */
class RunService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = (application as App).container
        if (intent?.action == Notifier.ACTION_STOP) {
            c.runWatcher.stopRuns()
            return START_NOT_STICKY
        }
        val n = c.runWatcher.currentNotification()
        startForeground(Notifier.ID_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        return START_NOT_STICKY
    }
}
