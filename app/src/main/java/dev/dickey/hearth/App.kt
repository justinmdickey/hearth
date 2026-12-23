package dev.dickey.hearth

import android.app.Activity
import android.app.Application
import android.os.Bundle

class App : Application() {
    val container: AppContainer by lazy { AppContainer(this) }

    private var started = 0
    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) { started++; container.visible.value = true }
            override fun onActivityStopped(a: Activity) { started--; if (started <= 0) container.visible.value = false }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        container.start()
        // Back from a tunnel or onto Wi-Fi: reconnect now, not when the backoff timer gets round to it.
        runCatching {
            getSystemService(android.net.ConnectivityManager::class.java)?.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) { container.client.networkBack() }
            })
        }
    }
}
