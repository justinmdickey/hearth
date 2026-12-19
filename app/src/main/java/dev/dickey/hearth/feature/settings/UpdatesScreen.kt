package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.BuildConfig
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.InfoRow
import dev.dickey.hearth.ui.components.LoadLine
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import dev.dickey.hearth.update.UpdateState

/** One line for the Settings > About row. */
fun updateSummary(s: UpdateState): String? = when (s) {
    is UpdateState.Available -> "${s.info.version} available"
    is UpdateState.Checking -> "Checking"
    is UpdateState.Downloading -> "Downloading"
    else -> null
}

/** Settings > About > Updates: check GitHub for a newer signed release, download it, check its sha256, install. */
@Composable
fun UpdatesScreen(container: AppContainer, onBack: () -> Unit) {
    val state by container.updates.state.collectAsState()
    val u = container.updates
    androidx.compose.runtime.LaunchedEffect(Unit) { if (u.state.value == UpdateState.Idle) u.checkNow() } // opening the page is the ask
    UpdatesContent(
        state, BuildConfig.VERSION_NAME, onBack,
        onCheck = u::checkNow, onInstall = u::install, onAllow = u::openInstallPermissionSettings, onConfirm = u::launchConfirm,
    )
}

@Composable
fun UpdatesContent(
    state: UpdateState, version: String, onBack: () -> Unit,
    onCheck: () -> Unit = {}, onInstall: () -> Unit = {}, onAllow: () -> Unit = {}, onConfirm: () -> Unit = {},
) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader("Updates", onBack = onBack)
        LoadLine(state is UpdateState.Checking || state is UpdateState.Downloading || state is UpdateState.Installing)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("This version") { InfoRow("Installed", version) }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state) {
                    UpdateState.Disabled -> Text("Updates are off in debug builds.", style = HearthType.body, color = c.textSecondary)
                    UpdateState.Idle -> { Text("Looks for a newer release on GitHub.", style = HearthType.body, color = c.textSecondary); PillButton("Check for updates", onCheck) }
                    UpdateState.Checking -> Text("Checking", style = HearthType.body, color = c.textSecondary)
                    is UpdateState.UpToDate -> { Text("You have the latest version.", style = HearthType.body, color = c.text); TextAction("Check again", onCheck) }
                    is UpdateState.Available -> {
                        Text("Version ${state.info.version} is available.", style = HearthType.title, color = c.text)
                        Notes(state.info.notes)
                        PillButton("Download and install", onInstall)
                    }
                    is UpdateState.Downloading -> {
                        val pct = if (state.total > 0) " ${(state.done * 100 / state.total).coerceIn(0, 100)}%" else ""
                        Text("Downloading ${state.info.version}$pct", style = HearthType.body, color = c.text)
                    }
                    is UpdateState.NeedsInstallPermission -> {
                        Text("Allow Hearth to install apps, then come back and tap Install again.", style = HearthType.body, color = c.text)
                        PillButton("Open the setting", onAllow)
                        TextAction("Install", onInstall)
                    }
                    is UpdateState.Installing -> Text("Handing it to Android", style = HearthType.body, color = c.text)
                    is UpdateState.AwaitingConfirmation -> {
                        Text("Android needs one tap to finish.", style = HearthType.body, color = c.text)
                        PillButton("Install now", onConfirm)
                    }
                    is UpdateState.Failed -> {
                        Text(state.message, style = HearthType.body, color = c.error)
                        if (state.info != null) PillButton("Try again", onInstall) else PillButton("Check again", onCheck)
                    }
                }
            }
            Text(
                "Releases are signed with the same key. Hearth checks the sha256 of the download before it installs, and only when you tap.",
                style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            Spacer24()
        }
    }
}

@Composable
private fun Notes(text: String) {
    val c = Hearth.colors
    val body = text.substringBefore("\n---").trim()
    if (body.isNotEmpty()) Text(body, style = HearthType.body, color = c.textSecondary)
}

@Composable
private fun Spacer24() { androidx.compose.foundation.layout.Spacer(Modifier.height(24.dp)) }
