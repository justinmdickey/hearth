package dev.dickey.hearth.update

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/** Hands a verified APK to the system package installer. The Android implementation is [PackageInstallerApkInstaller]. */
interface ApkInstaller {
    /** True when this app may install packages (the "install unknown apps" switch for it). */
    fun canInstall(): Boolean
    /** Opens the system page where the user allows it. */
    fun openInstallPermissionSettings()
    /** Starts the install. Throws [UpdateException] (kind Install) when the file is not an update of this app. */
    fun install(apk: File)
    /** Abandons every install session this app has open. */
    fun abandonSessions() {}
}

/**
 * The update flow: check when the user asks, download, verify the sha256, hand over to the installer.
 * Every step is a state in [state]. Never installs by itself: the user taps Install, then Android asks once more.
 */
class UpdateManager(
    private val source: UpdateSource,
    private val installer: ApkInstaller,
    private val currentName: String,
    private val currentCode: Int,
    private val cacheDir: File,
    private val scope: CoroutineScope,
    enabled: Boolean = true,
    private val clock: () -> Long = System::currentTimeMillis,
    private val installTimeoutMillis: Long = 2 * 60_000L,
) {
    private val _state = MutableStateFlow<UpdateState>(if (enabled) UpdateState.Idle else UpdateState.Disabled)
    val state: StateFlow<UpdateState> = _state
    private val on = enabled
    private var job: Job? = null
    private var timeoutJob: Job? = null
    private var verified: Pair<ReleaseInfo, File>? = null
    private var foreground = false
    private var pendingConfirm: (() -> Unit)? = null
    private var launchOnReturn = false

    fun checkNow() {
        if (!on) return
        when (_state.value) {
            is UpdateState.Checking, is UpdateState.Downloading, is UpdateState.Installing, is UpdateState.AwaitingConfirmation -> return
            else -> {}
        }
        _state.value = UpdateState.Checking
        job = scope.launch {
            try {
                val info = source.latest()
                _state.value = if (Versions.isUpdate(info, currentName, currentCode)) UpdateState.Available(info) else UpdateState.UpToDate(clock())
            } catch (e: CancellationException) {
                throw e
            } catch (e: UpdateException) {
                Log.w(TAG, "check failed: ${e.kind}")
                _state.value = UpdateState.Failed(e.message.orEmpty())
            } catch (t: Throwable) {
                Log.w(TAG, "check failed: ${t.javaClass.simpleName}")
                _state.value = UpdateState.Failed("The update check failed. Try again.")
            }
        }
    }

    /** Download, verify, then install. Also the retry after the user allowed installs from this app. */
    fun install() {
        val info = when (val s = _state.value) {
            is UpdateState.Available -> s.info
            is UpdateState.NeedsInstallPermission -> s.info
            is UpdateState.Failed -> s.info ?: return
            else -> return
        }
        job = scope.launch {
            try {
                val ready = verified?.takeIf { it.first.tag == info.tag && it.second.isFile }?.second ?: run {
                    _state.value = UpdateState.Downloading(info, 0, info.apkSize)
                    source.download(info, File(cacheDir, "updates")) { d, t -> _state.value = UpdateState.Downloading(info, d, t) }
                        .also { verified = info to it }
                }
                if (!installer.canInstall()) { _state.value = UpdateState.NeedsInstallPermission(info); return@launch }
                _state.value = UpdateState.Installing(info)
                startTimeout(info)
                installer.install(ready)
            } catch (e: CancellationException) {
                throw e
            } catch (e: UpdateException) {
                Log.w(TAG, "install failed: ${e.kind}")
                timeoutJob?.cancel(); verified = null
                _state.value = UpdateState.Failed(e.message.orEmpty(), info)
            } catch (t: Throwable) {
                Log.w(TAG, "install failed: ${t.javaClass.simpleName}")
                timeoutJob?.cancel(); verified = null
                _state.value = UpdateState.Failed("The update failed. Try again.", info)
            }
        }
    }

    fun openInstallPermissionSettings() = installer.openInstallPermissionSettings()

    /** Back from the "install unknown apps" page: go on if it is allowed now. */
    fun retryAfterPermission() { if (_state.value is UpdateState.NeedsInstallPermission && installer.canInstall()) install() }

    private fun startTimeout(info: ReleaseInfo) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(installTimeoutMillis)
            if ((_state.value as? UpdateState.Installing)?.info == info) {
                runCatching { installer.abandonSessions() }
                _state.value = UpdateState.Failed("Android did not respond to the install. Try again.", info)
            }
        }
    }

    /**
     * Android wants the user's confirming tap. [launch] opens its screen. With the app in front it opens now; otherwise
     * (Android drops launches from the background) it is held and opens when the app next comes forward.
     */
    fun onConfirmationNeeded(launch: () -> Unit) {
        val info = when (val s = _state.value) {
            is UpdateState.Installing -> s.info
            is UpdateState.AwaitingConfirmation -> s.info
            else -> return
        }
        timeoutJob?.cancel()
        pendingConfirm = launch
        _state.value = UpdateState.AwaitingConfirmation(info)
        if (foreground) launchConfirm() else launchOnReturn = true
    }

    fun launchConfirm() {
        val launch = pendingConfirm ?: return
        launchOnReturn = false
        runCatching(launch).onFailure {
            val info = (_state.value as? UpdateState.AwaitingConfirmation)?.info
            pendingConfirm = null
            _state.value = UpdateState.Failed("Could not open the installer.", info)
        }
    }

    fun onAppForeground() {
        foreground = true
        // Back from Android's "install unknown apps" page with it allowed: the install goes on without another tap.
        retryAfterPermission()
        if (launchOnReturn && _state.value is UpdateState.AwaitingConfirmation) launchConfirm()
    }

    fun onAppBackground() { foreground = false }

    /** The installer reported back. Success normally kills the process before this matters. */
    fun onInstallStatus(success: Boolean, message: String?) {
        val s = _state.value
        val info = (s as? UpdateState.Installing)?.info ?: (s as? UpdateState.AwaitingConfirmation)?.info ?: return
        timeoutJob?.cancel()
        pendingConfirm = null; launchOnReturn = false
        if (!success) _state.value = UpdateState.Failed(message ?: "The installer did not finish.", info)
    }

    private companion object { const val TAG = "AppUpdate" }
}
