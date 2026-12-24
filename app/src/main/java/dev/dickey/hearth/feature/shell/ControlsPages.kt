package dev.dickey.hearth.feature.shell

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.model.Access
import dev.dickey.hearth.ui.components.ActionRow
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.GroupSwitchRow
import dev.dickey.hearth.ui.components.InfoRow
import dev.dickey.hearth.ui.components.OpenRow
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.ToggleRow
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.launch

/** A connector the server can switch on and off. Only what the server really has: Smart home (Home Assistant), Web search, Shell and files. */
enum class Connector(val id: String, val label: String, val access: Access) {
    Home("home", "Smart home", Access.HomeAssistant), Web("web", "Web search", Access.Web), Shell("shell", "Shell and files", Access.Shell);
    companion object { fun of(id: String) = entries.firstOrNull { it.id == id } }
}

/** Controls: what Hearth can reach, what it may do, what it does on its own. */
@Composable
fun ControlsPage(container: AppContainer, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val access by container.access.state.collectAsState()
    val ha by container.ha.status.collectAsState()
    val autos by container.automations.items.collectAsState()
    val ps by container.profiles.state.collectAsState()
    val sessions by container.sessions.sessions.collectAsState()
    val waiting = sessions.count { it.status == "needs_input" }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { container.access.refresh(); container.ha.refresh(); container.automations.refresh(); container.profiles.refresh() }
    ControlsContent(
        access?.let { a -> { k: Connector -> a[k.access] == true } } ?: { false }, ha?.connected == true, ps.profiles.count { !it.archived }.takeIf { ps.available == true }, waiting, autos, onBack, onOpen,
        onSwitch = { a, on -> scope.launch { container.automations.upsert(a.copy(enabled = on)) } },
        onNew = { scope.launch { container.automations.create(dev.dickey.hearth.model.Automation("", "New automation", schedule = "0 8 * * *", prompt = "New automation", enabled = false)); container.automations.refresh() } },
    )
}

/** [profiles]: how many, or null on a server without them. [waiting]: chats that need an answer. */
@Composable
fun ControlsContent(allowed: (Connector) -> Boolean, home: Boolean, profiles: Int?, waiting: Int, autos: List<dev.dickey.hearth.model.Automation>, onBack: () -> Unit, onOpen: (String) -> Unit, onSwitch: (dev.dickey.hearth.model.Automation, Boolean) -> Unit, onNew: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        AppHeader("Controls", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("Tools") {
                Connector.entries.forEach { k ->
                    OpenRow(k.label, if (k == Connector.Home) (if (home) "Connected" else "Not connected") else if (allowed(k)) "Allowed" else "Off", onClick = { onOpen("connector/${k.id}") })
                }
            }
            SettingsSection("Access") {
                OpenRow("Profiles", profiles?.toString(), onClick = { onOpen("profiles") })
                OpenRow("Approvals", when { waiting <= 0 -> null; waiting == 1 -> "1 needs you"; else -> "$waiting need you" }, onClick = { onOpen("approvals") })
            }
            SettingsSection("Automations") {
                autos.forEach { a -> GroupSwitchRow(a.name, a.enabled, { onSwitch(a, it) }, second = a.whenText.ifBlank { dev.dickey.hearth.feature.brain.Schedule.parse(a.schedule)?.describe() }, titleColor = if (a.enabled) null else Hearth.colors.textSecondary, onOpen = { onOpen("automation/${a.id}") }, secondLines = 2) }
                ActionRow("New automation", onNew)
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** One connector: the Allowed switch, and for Smart home the connection. */
@Composable
fun ConnectorPage(container: AppContainer, id: String, onBack: () -> Unit, onConnection: () -> Unit) {
    val k = Connector.of(id)
    val access by container.access.state.collectAsState()
    val ha by container.ha.status.collectAsState()
    val err by container.access.error.collectAsState()
    val scope = rememberCoroutineScope()
    if (k == null) { Column(Modifier.fillMaxSize()) { AppHeader("Connector", onBack = onBack); StateBlock("Not found") }; return }
    Column(Modifier.fillMaxSize()) {
        AppHeader(k.label, onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection(null) { ToggleRow("Allowed", access?.get(k.access) == true, { on -> scope.launch { container.access.set(k.access, on) } }, enabled = access != null) }
            if (err != null) Text(err.orEmpty(), style = HearthType.body, color = Hearth.colors.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            if (k == Connector.Home) SettingsSection("Connection") {
                InfoRow("Status", if (ha?.connected == true) "Connected" else "Not connected")
                OpenRow("Address and token", onClick = onConnection)
            }
        }
    }
}

/** Approvals: what is waiting on you, then the log of past answers (the server keeps it from its 1.13 deploy on). */
@Composable
fun ApprovalsPage(container: AppContainer, onBack: () -> Unit, onOpenChat: (String) -> Unit) {
    val sessions by container.sessions.sessions.collectAsState()
    val chats by container.chatIndex.chats.collectAsState()
    var log by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<List<dev.dickey.hearth.data.ApprovalEntry>?>(null) }
    var listed by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(ListNow.Loading) }
    var tick by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(tick) { listed = ListNow.Loading; log = container.chatIndex.approvals(); listed = if (log == null) ListNow.Failed else ListNow.Ready }
    ApprovalsContent(sessions.filter { it.status == "needs_input" }.map { s -> s.id to (chats.firstOrNull { it.id == s.id }?.title ?: "Chat") }, log, onBack, onOpenChat, listed) { tick++ }
}

/** [waiting]: the chats that need an answer, by id and title. [log] = the past answers, null until they were read ([listed]). */
@Composable
fun ApprovalsContent(waiting: List<Pair<String, String>>, log: List<dev.dickey.hearth.data.ApprovalEntry>?, onBack: () -> Unit, onOpenChat: (String) -> Unit, listed: ListNow = ListNow.Ready, onRetry: () -> Unit = {}) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader("Approvals", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            if (waiting.isNotEmpty()) SettingsSection("Needs you") { waiting.forEach { (id, title) -> OpenRow(title, onClick = { onOpenChat(id) }) } }
            val past = log.orEmpty().filter { it.result != "pending" }
            if (past.isNotEmpty()) SettingsSection("History") {
                past.forEach { e ->
                    OpenRow(e.what.ifBlank { e.where }, second = listOf(resultLabel(e.result), e.chatTitle.ifBlank { null }, whenLabel(e.askedAt)).filterNotNull().joinToString(" · "), onClick = { if (e.chatId.isNotBlank()) onOpenChat(e.chatId) })
                }
            }
            if (past.isEmpty() && (waiting.isEmpty() || listed != ListNow.Ready)) NoRows(listed, "Nothing yet", "Couldn\u2019t load the past approvals", onRetry)
            if (listed == ListNow.Ready) Text("The log starts when the server was updated to 1.13.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 16.dp))
        }
    }
}

private fun resultLabel(r: String) = when (r) { "allow" -> "Allowed"; "deny" -> "Denied"; "timeout" -> "Timed out"; "cancelled" -> "Canceled"; else -> r.replaceFirstChar { it.uppercase() } }
