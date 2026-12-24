package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.data.HaRepository
import dev.dickey.hearth.model.HaStatus
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.ConfirmDialog
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.HField
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.StatusDot
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.launch

/** Settings > Brain > Access > Home Assistant. The token is typed here, sent once, and not kept on the phone. */
@Composable
fun HomeAssistantScreen(repo: HaRepository, onBack: () -> Unit) {
    val status by repo.status.collectAsState()
    val loadError by repo.loadError.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { repo.refresh() }
    HomeAssistantContent(
        status, loadError, busy, error, onBack,
        onConnect = { url, token -> scope.launch { busy = true; error = null; error = repo.connect(url, token); busy = false } },
        onDisconnect = { scope.launch { busy = true; error = repo.disconnect(); busy = false } },
        onRetry = { scope.launch { repo.refresh() } },
    )
}

@Composable
fun HomeAssistantContent(
    status: HaStatus?, loadError: String?, busy: Boolean, error: String?, onBack: () -> Unit,
    onConnect: (url: String, token: String) -> Unit, onDisconnect: () -> Unit, onRetry: () -> Unit = {},
) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader("Home Assistant", onBack = onBack)
        if (status == null) {
            StateBlock(loadError ?: "Loading", action = if (loadError != null) "Try again" else null, onAction = onRetry)
            return@Column
        }
        var url by remember(status.url) { mutableStateOf(status.url) }
        var token by remember { mutableStateOf("") }
        LaunchedEffect(busy) { if (!busy && error == null) token = "" }
        var confirm by remember { mutableStateOf(false) }
        val line = when {
            status.connected -> if (status.user != null) "Connected as ${status.user}" else "Connected"
            status.error != null -> status.error
            else -> "Not connected"
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = GROUP_SIDE), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(if (status.connected) true else if (status.error != null) false else null)
                Text(line, style = HearthType.body, color = if (!status.connected && status.error != null) c.error else c.textSecondary)
            }
            HField(url, { url = it }, "Address", placeholder = "http://homeassistant.local:8123")
            HField(token, { token = it }, "Token", placeholder = "Long-lived access token", secret = true)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(if (busy) "Checking…" else "Connect", { onConnect(url, token) }, enabled = !busy && (token.isNotBlank() || url.trim() != status.url))
                if (status.connected || status.error != null) PillButton("Disconnect", { confirm = true }, quiet = true, color = c.error, enabled = !busy)
            }
            if (error != null) Text(error, style = HearthType.body, color = c.error)
            Text("The token is sent to your server once. It is never shown again and never stored on this phone. The Home Assistant switch under Access is separate.", style = HearthType.caption, color = c.textMuted)
            Spacer(Modifier.height(24.dp))
        }
        if (confirm) ConfirmDialog("Disconnect Home Assistant?", "The server forgets the token. Reconnecting needs a new one.", "Disconnect", onDisconnect) { confirm = false }
    }
}
