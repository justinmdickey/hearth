package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import dev.dickey.hearth.model.Access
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
import dev.dickey.hearth.ui.components.ToggleRow
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import dev.dickey.hearth.ui.theme.ThemeChoice
import kotlinx.coroutines.launch

/** Notification switches. */
data class NotifyPrefs(val done: Boolean = true, val approval: Boolean = true, val automation: Boolean = true, val listen: Boolean = true)

/** What Settings shows. [access] is null until the server answered (or when it can't). */
data class SettingsUi(
    val server: ServerConfig?, val serverOk: Boolean?, val stt: SttConfig, val tts: TtsConfig, val notify: NotifyPrefs, val appearance: Appearance,
    val profilesValue: String? = null,
    val access: Map<Access, Boolean>? = null, val accessError: String? = null, val haValue: String? = null, val updateNote: String? = null,
)

class SettingsActions(
    val onServer: () -> Unit = {}, val onStt: () -> Unit = {}, val onTts: () -> Unit = {}, val onHa: () -> Unit = {},
    val onAccess: (Access, Boolean) -> Unit = { _, _ -> }, val onNotify: (NotifyKind, Boolean) -> Unit = { _, _ -> },
    val onTheme: (ThemeChoice) -> Unit = {}, val onReduceMotion: (Boolean) -> Unit = {}, val onAccent: (AccentChoice) -> Unit = {}, val onLicences: () -> Unit = {}, val onUpdates: () -> Unit = {},
    val onProfiles: () -> Unit = {}, val onServerDetails: () -> Unit = {}, val onProviders: () -> Unit = {},
)

enum class NotifyKind { Done, Approval, Automation, Listen }

/** The Settings tab: what the agent may reach first, then the standard order. */
@Composable
fun SettingsContent(ui: SettingsUi, a: SettingsActions) {
    var themeDialog by remember { mutableStateOf(false) }
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader("Settings")
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("Access") {
                val acc = ui.access
                if (acc != null) Access.entries.filter { it.real }.forEach { ToggleRow(it.label, acc[it] == true, { on -> a.onAccess(it, on) }, second = it.note) }
                OpenRow("Home Assistant", ui.haValue, onClick = a.onHa)
            }
            if (ui.accessError != null) Text(ui.accessError, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            if (ui.profilesValue != null) SettingsSection("Profiles") { OpenRow("Profiles", ui.profilesValue, onClick = a.onProfiles) }
            SettingsSection("Server") {
                ServerRow("Agent server", ui.server?.let { ServerUrl.host(it.address) } ?: "Not set", if (ui.server == null) null else ui.serverOk, a.onServer)
                if (ui.profilesValue != null) OpenRow("Providers", onClick = a.onProviders)
                if (ui.profilesValue != null) OpenRow("Server details", onClick = a.onServerDetails)
                OpenRow("Speech to text", if (ui.stt.enabled) "Set" else "Not set", onClick = a.onStt)
                OpenRow("Text to speech", if (ui.tts.enabled) "Set" else "Not set", onClick = a.onTts)
            }
            SettingsSection("Notifications") {
                ToggleRow("Run finished", ui.notify.done, { a.onNotify(NotifyKind.Done, it) })
                ToggleRow("Approval needed", ui.notify.approval, { a.onNotify(NotifyKind.Approval, it) })
                ToggleRow("Automation result", ui.notify.automation, { a.onNotify(NotifyKind.Automation, it) })
                ToggleRow("Listen in background", ui.notify.listen, { a.onNotify(NotifyKind.Listen, it) }, second = "Keeps a quiet notification")
            }
            SettingsSection("Appearance") {
                ChoiceRow("Theme", ui.appearance.theme.label) { themeDialog = true }
                AccentRow(ui.appearance.accent, a.onAccent)
                ToggleRow("Reduce motion", ui.appearance.reduceMotion, a.onReduceMotion, second = "New words appear without fading")
            }
            SettingsSection("About") {
                InfoRow("Version", BuildConfig.VERSION_NAME)
                OpenRow("Updates", ui.updateNote, onClick = a.onUpdates)
                OpenRow("Licences", onClick = a.onLicences)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (themeDialog) PickerDialog("Theme", ThemeChoice.entries.map { it to it.label }, ui.appearance.theme, a.onTheme) { themeDialog = false }
}

@Composable
fun SettingsScreen(container: AppContainer, onServer: () -> Unit, onStt: () -> Unit, onTts: () -> Unit, onHa: () -> Unit, onLicences: () -> Unit, onUpdates: () -> Unit, onProfiles: () -> Unit = {}, onServerDetails: () -> Unit = {}, onProviders: () -> Unit = {}) {
    val s = container.settings
    val scope = rememberCoroutineScope()
    val server by s.server.collectAsState(null)
    val stt by s.stt.collectAsState(SttConfig())
    val tts by s.tts.collectAsState(TtsConfig())
    val done by s.notifyDone.collectAsState(true)
    val approval by s.notifyApproval.collectAsState(true)
    val automation by s.notifyAutomation.collectAsState(true)
    val listen by s.listen.collectAsState(true)
    val look by s.appearance.collectAsState(Appearance())
    val link by container.client.state.collectAsState()
    val upd by container.updates.state.collectAsState()
    val access by container.access.state.collectAsState()
    val accessError by container.access.error.collectAsState()
    val haStatus by container.ha.status.collectAsState()
    LaunchedEffect(Unit) { container.access.refresh(); container.ha.refresh() }
    val ps by container.profiles.state.collectAsState()
    val ui = SettingsUi(
        server, if (server == null) null else link == dev.dickey.hearth.net.LinkState.Connected, stt, tts, NotifyPrefs(done, approval, automation, listen), look,
        if (ps.available == true) ps.current?.name ?: "" else null, access, accessError, haStatus?.let { if (it.connected) "Connected" else if (it.error != null) "Problem" else "Not connected" }, updateSummary(upd),
    )
    SettingsContent(ui, SettingsActions(
        onServer, onStt, onTts, onHa,
        { lv, on -> scope.launch { container.access.set(lv, on) } },
        { k, on -> scope.launch { when (k) { NotifyKind.Done -> s.setNotifyDone(on); NotifyKind.Approval -> s.setNotifyApproval(on); NotifyKind.Automation -> s.setNotifyAutomation(on); NotifyKind.Listen -> s.setListen(on) } } },
        { scope.launch { s.setTheme(it) } }, { scope.launch { s.setReduceMotion(it) } }, { scope.launch { s.setAccent(it) } }, onLicences, onUpdates, onProfiles, onServerDetails, onProviders,
    ))
}
