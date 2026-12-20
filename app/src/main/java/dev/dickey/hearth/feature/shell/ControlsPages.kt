package dev.dickey.hearth.feature.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.model.Access
import dev.dickey.hearth.ui.components.ActionRow
import dev.dickey.hearth.ui.components.AppHeader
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
    Column(Modifier.fillMaxSize()) {
        AppHeader("Controls", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("Connectors") {
                Connector.entries.forEach { k ->
                    val on = access?.get(k.access) == true
                    val sub = if (k == Connector.Home) (if (ha?.connected == true) "Connected" else "Not connected") else if (on) "Allowed" else "Off"
                    OpenRow(k.label, second = sub, onClick = { onOpen("connector/${k.id}") })
                }
            }
            SettingsSection("Access") {
                OpenRow("Profiles", ps.profiles.count { !it.archived }.takeIf { ps.available == true }?.toString(), onClick = { onOpen("profiles") })
                OpenRow("Approvals", if (waiting > 0) "$waiting waiting" else null, onClick = { onOpen("approvals") })
            }
            SettingsSection("Automations") {
                autos.forEach { a -> ToggleRowOpen(a.name, dev.dickey.hearth.feature.brain.Schedule.parse(a.schedule)?.describe() ?: a.whenText, a.enabled, { scope.launch { container.automations.upsert(a.copy(enabled = it)) } }) { onOpen("automation/${a.id}") } }
                ActionRow("New automation", { scope.launch { container.automations.create(dev.dickey.hearth.model.Automation("", "New automation", schedule = "0 8 * * *", prompt = "New automation", enabled = false)); container.automations.refresh() } })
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
    LaunchedEffect(Unit) { log = container.chatIndex.approvals() }
    val waiting = sessions.filter { it.status == "needs_input" }
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader("Approvals", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            if (waiting.isNotEmpty()) SettingsSection("Waiting") { waiting.forEach { s -> OpenRow(chats.firstOrNull { it.id == s.id }?.title ?: "Chat", "Waiting", onClick = { onOpenChat(s.id) }) } }
            val past = log.orEmpty().filter { it.result != "pending" }
            if (past.isNotEmpty()) SettingsSection("History") {
                past.forEach { e ->
                    OpenRow(e.what.ifBlank { e.where }, second = listOf(resultLabel(e.result), e.chatTitle.ifBlank { null }, whenLabel(e.askedAt)).filterNotNull().joinToString(" · "), onClick = { if (e.chatId.isNotBlank()) onOpenChat(e.chatId) })
                }
            }
            if (waiting.isEmpty() && past.isEmpty()) StateBlock(if (log == null) "" else "Nothing yet")
            Text("The log starts when the server was updated to 1.13.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 16.dp))
        }
    }
}

private fun resultLabel(r: String) = when (r) { "allow" -> "Allowed"; "deny" -> "Denied"; "timeout" -> "Timed out"; "cancelled" -> "Cancelled"; else -> r.replaceFirstChar { it.uppercase() } }

@Composable
private fun ToggleRowOpen(title: String, second: String, on: Boolean, onChange: (Boolean) -> Unit, onOpen: () -> Unit) {
    val c = Hearth.colors
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().androidxClickable(onOpen).padding(start = 16.dp, end = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(title, style = HearthType.rowTitle, color = c.text, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (second.isNotBlank()) Text(second, style = HearthType.body, color = c.textSecondary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        androidx.compose.foundation.layout.Box(Modifier.androidxToggle(on, onChange).padding(8.dp).androidxMin()) { dev.dickey.hearth.ui.components.HSwitch(on) }
    }
}

private fun Modifier.androidxClickable(f: () -> Unit) = this.then(Modifier.clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = f))
private fun Modifier.androidxToggle(on: Boolean, f: (Boolean) -> Unit) = this.then(Modifier.toggleable(value = on, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = f))
private fun Modifier.androidxMin() = this.then(Modifier.heightIn(min = 48.dp))
