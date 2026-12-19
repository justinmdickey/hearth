package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.data.AccessRepository
import dev.dickey.hearth.model.Access
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.OpenRow
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.ToggleRow
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.launch

/** What the agent may reach. Changes take effect on its next step; no new chat needed. */
@Composable
fun AccessScreen(repo: AccessRepository, ha: dev.dickey.hearth.data.HaRepository, onHa: () -> Unit, onBack: () -> Unit) {
    val haStatus by ha.status.collectAsState()
    val state by repo.state.collectAsState()
    val error by repo.error.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { repo.refresh(); ha.refresh() }
    AccessContent(state, error, { level, on -> scope.launch { repo.set(level, on) } }, onBack, onRetry = { scope.launch { repo.refresh() } },
        haValue = haStatus?.let { if (it.connected) "Connected" else if (it.error != null) "Problem" else "Not connected" }, onHa = onHa)
}

@Composable
fun AccessContent(state: Map<Access, Boolean>?, error: String?, onToggle: (Access, Boolean) -> Unit, onBack: () -> Unit, onRetry: () -> Unit = {}, haValue: String? = null, onHa: (() -> Unit)? = null) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader("Access", onBack = onBack)
        if (state == null) {
            StateBlock(error ?: "Loading", action = if (error != null) "Try again" else null, onAction = onRetry)
            return@Column
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("What it can use") {
                Access.entries.filter { it.real }.forEach { ToggleRow(it.label, state[it] == true, { on -> onToggle(it, on) }, second = it.note) }
            }
            if (onHa != null) SettingsSection("Connections") { OpenRow("Home Assistant", haValue, onClick = onHa) }
            SettingsSection("Coming soon") {
                Access.entries.filterNot { it.real }.forEach { ToggleRow(it.label, false, {}, enabled = false, second = "Coming soon") }
            }
            if (error != null) Text(error, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            Text("The Home Assistant switch is separate from its connection. Changes work on the agent's next step.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }
}
