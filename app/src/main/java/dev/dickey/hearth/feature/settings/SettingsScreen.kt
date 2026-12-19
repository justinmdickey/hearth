package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.BuildConfig
import dev.dickey.hearth.data.Appearance
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ServerUrl
import dev.dickey.hearth.ui.components.AccentRow
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.ChoiceRow
import dev.dickey.hearth.ui.components.InfoRow
import dev.dickey.hearth.ui.components.OpenRow
import dev.dickey.hearth.ui.components.PickerDialog
import dev.dickey.hearth.ui.components.ServerRow
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.TextRow
import dev.dickey.hearth.ui.components.ToggleRow
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.launch

/** Settings root. "Brain" holds the three endpoints Hearth talks to; each can be swapped for another server. */
@Composable
fun SettingsContent(
    server: ServerConfig?, serverOk: Boolean?, stt: SttConfig, tts: TtsConfig, notifyDone: Boolean, appearance: Appearance,
    onBack: () -> Unit, onServer: () -> Unit, onStt: () -> Unit, onTts: () -> Unit, onAccess: () -> Unit,
    onNotify: (Boolean) -> Unit, onTheme: (ThemeChoice) -> Unit, onAccent: (AccentChoice) -> Unit, onLicences: () -> Unit,
    onUpdates: () -> Unit = {}, updateNote: String? = null,
) {
    var themeDialog by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Settings", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("Brain") {
                ServerRow("Agent server", server?.let { ServerUrl.host(it.address) } ?: "Not set", if (server == null) null else serverOk, onServer)
                OpenRow("Access", onClick = onAccess)
                OpenRow("Speech to text", if (stt.enabled) "Set" else "Not set", onClick = onStt)
                OpenRow("Text to speech", if (tts.enabled) "Set" else "Not set", onClick = onTts)
            }
            SettingsSection("Notifications") { ToggleRow("Run finished", notifyDone, onNotify) }
            SettingsSection("Appearance") {
                ChoiceRow("Theme", appearance.theme.label) { themeDialog = true }
                AccentRow(appearance.accent, onAccent)
            }
            SettingsSection("About") {
                InfoRow("Version", BuildConfig.VERSION_NAME)
                OpenRow("Updates", updateNote, onClick = onUpdates)
                OpenRow("Licences", onClick = onLicences)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (themeDialog) PickerDialog("Theme", ThemeChoice.entries.map { it to it.label }, appearance.theme, onTheme) { themeDialog = false }
}

@Composable
fun SettingsScreen(container: AppContainer, onBack: () -> Unit, onServer: () -> Unit, onStt: () -> Unit, onTts: () -> Unit, onAccess: () -> Unit, onLicences: () -> Unit, onUpdates: () -> Unit = {}) {
    val s = container.settings
    val scope = rememberCoroutineScope()
    val server by s.server.collectAsState(null)
    val stt by s.stt.collectAsState(SttConfig())
    val tts by s.tts.collectAsState(TtsConfig())
    val notify by s.notifyDone.collectAsState(true)
    val look by s.appearance.collectAsState(Appearance())
    val link by container.client.state.collectAsState()
    val upd by container.updates.state.collectAsState()
    SettingsContent(
        server, if (server == null) null else link == dev.dickey.hearth.net.LinkState.Connected, stt, tts, notify, look,
        onBack, onServer, onStt, onTts, onAccess,
        { scope.launch { s.setNotifyDone(it) } }, { scope.launch { s.setTheme(it) } }, { scope.launch { s.setAccent(it) } }, onLicences, onUpdates, updateSummary(upd),
    )
}

