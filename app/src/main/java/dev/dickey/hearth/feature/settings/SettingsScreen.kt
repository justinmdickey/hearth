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
import dev.dickey.hearth.voice.SttModelLogic
import kotlinx.coroutines.launch

object SettingsLogic {
    /** The Profiles row's small text: "1 profile", "3 profiles"; null when the server has no profiles, and the row is not drawn. */
    fun profilesNote(available: Boolean, count: Int): String? = if (!available) null else if (count == 1) "1 profile" else "$count profiles"
}

/** Notification switches. */
data class NotifyPrefs(val done: Boolean = true, val approval: Boolean = true, val automation: Boolean = true, val listen: Boolean = true)

/** What Settings shows: this app on this phone. */
data class SettingsUi(
    val server: ServerConfig?, val serverOk: Boolean?, val stt: SttConfig, val tts: TtsConfig, val notify: NotifyPrefs, val appearance: Appearance,
    val providers: String? = null,
    /** Where the app update stands: drawn whole in the last section (1.28.1; it used to be a row that opened another page). */
    val update: dev.dickey.hearth.update.UpdateState = dev.dickey.hearth.update.UpdateState.Idle, val version: String = BuildConfig.VERSION_NAME,
    /** How many profiles there are, as the row's small text; null on a server without profiles (the row is then left out). */
    val profiles: String? = null,
    /** The speech model of the profile on screen; null on a server that does not list its models (the row then says only whether an address is set). */
    val sttModel: String? = null,
    /** Is Home laid out by the assistant? Null on a server that has no layouts (the row is then left out). */
    val customHome: Boolean? = null,
    /** What the layout hides in the side menu, by name. Null = nothing (the row is then left out). */
    val hiddenInMenu: String? = null,
)

class SettingsActions(
    val onServer: () -> Unit = {}, val onStt: () -> Unit = {}, val onTts: () -> Unit = {},
    val onNotify: (NotifyKind, Boolean) -> Unit = { _, _ -> },
    val onTheme: (ThemeChoice) -> Unit = {}, val onAccent: (AccentChoice) -> Unit = {}, val onLicences: () -> Unit = {},
    val onUpdateCheck: () -> Unit = {}, val onUpdateInstall: () -> Unit = {}, val onUpdateAllow: () -> Unit = {}, val onUpdateConfirm: () -> Unit = {},
    val onModels: () -> Unit = {}, val onBack: () -> Unit = {}, val onProfiles: () -> Unit = {}, val onDeleted: () -> Unit = {}, val onStandardHome: () -> Unit = {}, val onHidden: () -> Unit = {}, val onSeal: () -> Unit = {},
)

enum class NotifyKind { Done, Approval, Automation, Listen }

/** Settings: Connection, Voice, Notifications, Appearance, Data, About. What the agent may reach lives in Controls. */
@Composable
fun SettingsContent(ui: SettingsUi, a: SettingsActions) {
    var themeDialog by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Settings", onBack = a.onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            // Profiles hold the instructions, model and thinking level of every chat: reachable from here, not only from the chat bar.
            if (ui.profiles != null) SettingsSection("Assistant") {
                OpenRow("Profiles", ui.profiles, onClick = a.onProfiles)
            }
            SettingsSection("Connection") {
                OpenRow("Server", when { ui.server == null -> "Not set"; ui.serverOk == true -> "Connected"; ui.serverOk == false -> "Offline"; else -> "…" }, onClick = a.onServer)
                OpenRow("Models", ui.providers, onClick = a.onModels)
            }
            SettingsSection("Voice") {
                OpenRow("Speech to text", ui.sttModel ?: if (ui.stt.enabled) "Set" else "Not set", onClick = a.onStt)
                OpenRow("Text to speech", if (ui.tts.enabled) "Set" else "Not set", onClick = a.onTts)
            }
            SettingsSection("Notifications") {
                ToggleRow("Reply finished", ui.notify.done, { a.onNotify(NotifyKind.Done, it) })
                ToggleRow("Approval needed", ui.notify.approval, { a.onNotify(NotifyKind.Approval, it) })
                ToggleRow("Automation result", ui.notify.automation, { a.onNotify(NotifyKind.Automation, it) })
                ToggleRow("Listen in background", ui.notify.listen, { a.onNotify(NotifyKind.Listen, it) }, second = "Keeps a quiet notification")
            }
            SettingsSection("Appearance") {
                ChoiceRow("Theme", ui.appearance.theme.label) { themeDialog = true }
                AccentRow(ui.appearance.accent, a.onAccent)
                if (ui.hiddenInMenu != null) dev.dickey.hearth.ui.components.GroupRow(dev.dickey.hearth.feature.home.LayoutLogic.HIDDEN, second = ui.hiddenInMenu, onClick = a.onHidden)
                if (ui.customHome != null) StandardHomeRow(ui.customHome, a.onStandardHome)
            }
            SettingsSection("Data") {
                OpenRow("Deleted chats", onClick = a.onDeleted)
            }
            SettingsSection("About") {
                OpenRow("Licenses", onClick = a.onLicences)
                OpenRow(dev.dickey.hearth.feature.sealed.SealTestText.TITLE, onClick = a.onSeal)
            }
            // Last on the page: the installed version and the whole update, in place.
            UpdateSection(ui.update, ui.version, a.onUpdateCheck, a.onUpdateInstall, a.onUpdateAllow, a.onUpdateConfirm)
            Spacer(Modifier.height(24.dp))
        }
    }
    if (themeDialog) PickerDialog("Theme", ThemeChoice.entries.map { it to it.label }, ui.appearance.theme, a.onTheme) { themeDialog = false }
}

/** The way back from a layout the assistant made. It is always here, and grey while the standard one is in use. */
@Composable
private fun StandardHomeRow(custom: Boolean, onReset: () -> Unit) = dev.dickey.hearth.ui.components.GroupRow(
    dev.dickey.hearth.feature.home.LayoutLogic.RESET, second = if (custom) "Hearth changed your layout" else "In use now", onClick = onReset, enabled = custom, chevron = false,
)

@Composable
fun SettingsScreen(container: AppContainer, onBack: () -> Unit, onServer: () -> Unit, onStt: () -> Unit, onTts: () -> Unit, onLicences: () -> Unit, onModels: () -> Unit, onProfiles: () -> Unit = {}, onHidden: () -> Unit = {}, onDeleted: () -> Unit = {}, onSeal: () -> Unit = {}) {
    val s = container.settings
    val scope = rememberCoroutineScope()
    val server by s.server.collectAsState(null)
    val stt by s.stt.collectAsState(SttConfig())
    val tts by s.tts.collectAsState(TtsConfig())
    val done by s.notifyDone.collectAsState(true)
    val approval by s.notifyApproval.collectAsState(true)
    val automation by s.notifyAutomation.collectAsState(true)
    val listen by s.listen.collectAsState(true)
    val own by s.appearance.collectAsState(Appearance())
    val layouts by container.layout.state.collectAsState()
    val link by container.client.state.collectAsState()
    val upd by container.updates.state.collectAsState()
    val ps by container.profiles.state.collectAsState()
    val feats by container.projects.state.collectAsState()
    val home = layouts.of(ps.active)
    // What is on screen now: a layout of Home may have brought it.
    val look = own.copy(theme = home.theme(own.theme), accent = home.accent(own.accent))
    val sttChoice by remember(ps.active) { container.sttModels.choice(ps.active) }.collectAsState(null)
    androidx.compose.runtime.LaunchedEffect(Unit) { container.profiles.loadProviders() }
    // Opening Settings is the ask for an update check (not more often than UpdateLogic allows).
    val updates = container.updates
    androidx.compose.runtime.LaunchedEffect(Unit) { if (UpdateLogic.checkOnOpen(updates.state.value, System.currentTimeMillis())) updates.checkNow() }
    val ui = SettingsUi(
        server, if (server == null) null else link == dev.dickey.hearth.net.LinkState.Connected, stt, tts, NotifyPrefs(done, approval, automation, listen), look,
        if (ps.providers.isNotEmpty()) ps.providers.size.let { if (it == 1) "1 provider" else "$it providers" } else null, upd,
        profiles = SettingsLogic.profilesNote(ps.available == true, ps.profiles.count { !it.archived }),
        hiddenInMenu = home.shown?.menu?.hidden?.takeIf { it.isNotEmpty() }?.sorted()?.joinToString(", ") { it.label },
        customHome = if (home.available) home.custom else null,
        sttModel = if (feats.features.voiceModels) SttModelLogic.label(SttModelLogic.effective(true, sttChoice, stt.enabled)) else null,
    )
    SettingsContent(ui, SettingsActions(
        onServer, onStt, onTts,
        { k, on -> scope.launch { when (k) { NotifyKind.Done -> s.setNotifyDone(on); NotifyKind.Approval -> s.setNotifyApproval(on); NotifyKind.Automation -> s.setNotifyAutomation(on); NotifyKind.Listen -> s.setListen(on) } } },
        { scope.launch { s.setTheme(it); container.layout.chose(theme = true) } }, { scope.launch { s.setAccent(it); container.layout.chose(accent = true) } }, onLicences,
        updates::checkNow, updates::install, updates::openInstallPermissionSettings, updates::launchConfirm, onModels, onBack, onProfiles, onDeleted, onStandardHome = { dev.dickey.hearth.feature.home.resetHome(container) }, onHidden = onHidden, onSeal = onSeal,
    ))
}
