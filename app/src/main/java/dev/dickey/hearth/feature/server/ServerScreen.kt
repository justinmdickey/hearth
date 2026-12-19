package dev.dickey.hearth.feature.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.model.ServerConfig
import dev.dickey.hearth.net.ConnectResult
import dev.dickey.hearth.net.ConnectionTest
import dev.dickey.hearth.net.ServerUrl
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.ActionRow
import dev.dickey.hearth.ui.components.ConfirmDialog
import dev.dickey.hearth.ui.components.HField
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.StatusDot
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Connect tests with what is typed and saves only when the test passes. */
object ServerConnect {
    suspend fun attempt(http: okhttp3.OkHttpClient, settings: dev.dickey.hearth.data.SettingsStore, address: String, token: String, savedToken: String?, timeoutMs: Long = 8_000): ConnectResult {
        val norm = ServerUrl.normalize(address) ?: return ConnectResult.Failed("Can't reach the server. Check the address.")
        val cfg = ServerConfig(norm, token.ifBlank { savedToken.orEmpty() })
        val r = ConnectionTest.run(http, cfg, timeoutMs)
        if (r is ConnectResult.Ok) settings.saveServer(cfg)
        return r
    }
}

/** Pure: what the Server screen says. */
object ServerLogic {
    fun statusLine(saved: Boolean, connected: Boolean?, checking: Boolean, version: String?): String = when {
        checking -> "Checking…"
        !saved -> "Not set"
        connected == true -> "Connected" + (version?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
        connected == false -> "Can't connect"
        else -> "Checking…"
    }

    /** Address is required; a saved token may be left blank to keep it. */
    fun canConnect(address: String, token: String, hasSavedToken: Boolean) = ServerUrl.normalize(address) != null && (token.isNotBlank() || hasSavedToken)
}

@Composable
fun ServerContent(
    title: String, address: String, onAddress: (String) -> Unit, token: String, onToken: (String) -> Unit,
    tokenSaved: Boolean, saved: Boolean, connected: Boolean?, checking: Boolean, version: String?, error: String?, plainHttp: Boolean,
    onConnect: () -> Unit, onSignOut: (() -> Unit)?, onBack: (() -> Unit)?,
) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader(title, onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(if (checking) null else if (saved) connected else null)
                Text(ServerLogic.statusLine(saved, connected, checking, version), style = HearthType.body, color = c.textSecondary)
            }
            HField(address, onAddress, "Address", placeholder = "https://server.example.com")
            HField(token, onToken, "Token", placeholder = if (tokenSaved) "Saved" else null, secret = true)
            if (plainHttp) Text("This address is not encrypted.", style = HearthType.caption, color = c.warning)
            Column(horizontalAlignment = Alignment.Start) {
                PillButton(if (checking) "Checking…" else "Connect", onConnect, enabled = !checking && ServerLogic.canConnect(address, token, tokenSaved))
                if (error != null) Text(error, style = HearthType.body, color = c.error)
            }
            if (onSignOut != null) {
                Spacer(Modifier.height(8.dp))
                SettingsSection(null, Modifier.padding(horizontal = 0.dp)) { ActionRow("Sign out", onSignOut, destructive = true) }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
fun ServerScreen(container: AppContainer, first: Boolean, onBack: (() -> Unit)?, onConnected: () -> Unit) {
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf("") }
    var token by rememberSaveable { mutableStateOf("") }
    var saved by remember { mutableStateOf<ServerConfig?>(null) }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var connected by remember { mutableStateOf<Boolean?>(null) }
    var version by remember { mutableStateOf<String?>(null) }
    var confirmOut by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        container.settings.serverNow()?.let { saved = it; if (address.isEmpty()) address = it.address }
        saved?.let { s ->
            checking = true
            val r = ConnectionTest.run(container.http, s, 5_000)
            connected = r is ConnectResult.Ok; version = (r as? ConnectResult.Ok)?.version; checking = false
        }
    }
    ServerContent(
        title = if (first) "Hearth" else "Agent server", address = address, onAddress = { address = it }, token = token, onToken = { token = it },
        tokenSaved = saved != null, saved = saved != null, connected = connected, checking = checking, version = version, error = error,
        plainHttp = ServerUrl.normalize(address)?.let(ServerUrl::isPlainHttp) == true,
        onConnect = {
            scope.launch {
                checking = true; error = null
                when (val r = ServerConnect.attempt(container.http, container.settings, address, token, saved?.token)) {
                    is ConnectResult.Ok -> {
                        saved = container.settings.serverNow(); token = ""; connected = true; version = r.version; address = saved?.address ?: address
                        onConnected()
                    }
                    is ConnectResult.Failed -> error = r.line   // nothing saved
                }
                checking = false
            }
        },
        onSignOut = if (saved != null && !first) ({ confirmOut = true }) else null,
        onBack = onBack,
    )
    if (confirmOut) ConfirmDialog("Sign out?", "The token is removed from this phone. Conversations stay on the server.", "Sign out",
        onConfirm = { scope.launch { container.settings.signOut(); saved = null; connected = null; address = ""; token = "" } }, onDismiss = { confirmOut = false })
}
