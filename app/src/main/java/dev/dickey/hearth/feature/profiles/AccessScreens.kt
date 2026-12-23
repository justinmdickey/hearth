package dev.dickey.hearth.feature.profiles

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.AccessState
import dev.dickey.hearth.feature.projects.Notice
import dev.dickey.hearth.feature.projects.Tone
import dev.dickey.hearth.feature.shell.Snack
import dev.dickey.hearth.model.AccessLogin
import dev.dickey.hearth.model.AccessProvider
import dev.dickey.hearth.ui.components.ActionRow
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.HDialog
import dev.dickey.hearth.ui.components.HSwitch
import dev.dickey.hearth.ui.components.InfoRow
import dev.dickey.hearth.ui.components.OpenRow
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.ToggleRow
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.launch

@Composable
private fun toneOf(t: Tone) = Hearth.colors.let { c -> when (t) { Tone.Bad -> c.error; Tone.Act, Tone.Live -> c.warning; Tone.Good -> c.success; Tone.Quiet -> c.textSecondary } }

/** A provider: its name and state open its page, its switch acts in place. Two targets, each at least 48dp. */
@Composable
fun ProviderSwitchRow(r: AccessRow, onOpen: () -> Unit, lines: Int = 1, onChange: (Boolean) -> Unit) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onOpen).padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp).semantics(mergeDescendants = true) { contentDescription = r.spoken }) {
            Text(r.title, style = HearthType.rowTitle, color = if (r.on) c.text else c.textSecondary, maxLines = lines, overflow = TextOverflow.Ellipsis)
            if (r.line.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                if (r.tone != Tone.Quiet) { Box(Modifier.size(8.dp).clip(CircleShape).background(toneOf(r.tone))); Spacer(Modifier.size(6.dp)) }
                Text(r.line, style = HearthType.body, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Box(
            Modifier.heightIn(min = 56.dp).toggleable(value = r.on, enabled = r.canSwitch, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp).semantics { contentDescription = r.switchLabel },
            contentAlignment = Alignment.Center,
        ) { HSwitch(r.on, r.canSwitch) }
    }
}

class AccessActions(
    val onDefault: () -> Unit = {}, val onThinking: (() -> Unit)? = null, val onOpen: (AccessProvider) -> Unit = {}, val onSwitch: (AccessProvider, Boolean) -> Unit = { _, _ -> },
    val onAdd: () -> Unit = {}, val onRetry: () -> Unit = {},
)

/** The two sections of the profile page that say what this profile may use: models, then logins. */
@Composable
fun AccessSections(st: AccessState, profile: String, defaultModel: String, thinking: String?, now: Long, a: AccessActions, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()) {
    val c = Hearth.colors
    var login by remember { mutableStateOf<AccessLogin?>(null) }
    val access = st.access
    SettingsSection("Models and logins") {
        // The model sits under the title, so neither is cut short at a large font.
        OpenRow("New chats start with", second = defaultModel, onClick = a.onDefault)
        if (access?.defaultModelBlocked == true) Text(AccessLogic.blockedDefault(defaultModel.takeIf { it != "Server default" }), style = HearthType.body, color = c.error, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
        if (thinking != null && a.onThinking != null) OpenRow("Thinking", thinking, onClick = a.onThinking)
        when {
            access != null -> access.providers.forEach { p ->
                val row = AccessLogic.row(p.copy(enabled = st.isOn(p.id)), profile, now, zone)
                ProviderSwitchRow(row, { a.onOpen(p) }) { v -> a.onSwitch(p, v) }
            }
            st.loading -> InfoRow("Providers", "Loading…")
        }
        ActionRow("Add a provider", a.onAdd)
    }
    st.problem?.let { Notice(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), actions = if (access == null) listOf("Try again" to a.onRetry) else emptyList()) }
    Text(AccessLogic.FOOT, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
    if (access != null && access.logins.isNotEmpty()) SettingsSection("Logins") {
        access.logins.forEach { l -> OpenRow(l.name, AccessLogic.loginLine(l).first) { login = l } }
    }
    login?.let { l -> HDialog(l.name, { login = null }, confirm = {}, text = AccessLogic.loginDetail(l), dismissLabel = "OK") }
}

@Composable
fun LimitRow(u: LimitUi) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).clearAndSetSemantics { contentDescription = u.spoken }) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(u.title, style = HearthType.rowTitle, color = c.text, modifier = Modifier.weight(1f))
            Text(u.used, style = HearthType.body, color = c.textSecondary)
        }
        if (u.fraction != null) Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(c.raised)) {
            Box(Modifier.fillMaxWidth(u.fraction.coerceIn(0f, 1f)).fillMaxHeight().background(if (u.fraction >= 1f) c.warning else c.accent))
        }
        u.resets?.let { Text(it, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(top = 6.dp)) }
    }
}

/** Claude for one profile: this profile's switch, then the account every profile shares. */
@Composable
fun ClaudeAccountContent(p: AccessProvider, on: Boolean, profile: String, now: Long, problem: String?, onSwitch: (Boolean) -> Unit, zone: java.time.ZoneId = java.time.ZoneId.systemDefault(), onConnectors: (() -> Unit)? = null) {
    val c = Hearth.colors
    val acct = p.account
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SettingsSection(null) { ToggleRow("Use in $profile", on, onSwitch, enabled = p.status != "unavailable" || on, second = "Claude models show in its chats"); if (onConnectors != null) OpenRow("Connectors", onClick = onConnectors) }
        problem?.let { Notice(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
        SettingsSection("Account") {
            when {
                p.status == "unavailable" -> InfoRow("Claude", p.message?.takeIf { it.isNotBlank() } ?: "Not installed on the server")
                acct?.signedIn == true && p.status != "not_signed_in" -> {
                    InfoRow("Signed in", acct.plan?.takeIf { it.isNotBlank() }?.let { it.replaceFirstChar { ch -> ch.uppercase() } + " plan" } ?: "Yes")
                    acct.expiresAt?.let { InfoRow("Sign-in ends", AccessLogic.endsOn(it, now, zone)) }
                }
                else -> Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text("Not signed in", style = HearthType.rowTitle, color = c.text)
                    Text(p.signInMessage?.takeIf { it.isNotBlank() } ?: AccessLogic.NO_SIGN_IN, style = HearthType.body, color = c.textSecondary)
                }
            }
        }
        val limits = listOfNotNull(AccessLogic.limit("This week", acct?.windows?.weekly, zone), AccessLogic.limit("These 5 hours", acct?.windows?.fiveHour, zone))
        if (limits.isNotEmpty()) SettingsSection("Limits") { limits.forEach { LimitRow(it) } }
        Text(if (onConnectors != null) AccessLogic.CLAUDE_FOOT_CONNECTORS else AccessLogic.CLAUDE_FOOT, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        Spacer(Modifier.height(24.dp))
    }
}

/** Moves a switch and says what it did, with Undo. */
internal fun switchProvider(container: AppContainer, profileId: String, profileName: String, p: AccessProvider, on: Boolean) {
    container.scope.launch {
        val chats = container.providerAccess.set(profileId, p.id, on) ?: return@launch
        container.profiles.forgetAllowed()
        if (!on) container.snacks.tryEmit(Snack(AccessLogic.switchedOff(p.name, profileName, chats), undo = { switchProvider(container, profileId, profileName, p, true) }))
    }
}

@Composable
fun ClaudeAccountScreen(container: AppContainer, id: String, onConnectors: () -> Unit = {}, onBack: () -> Unit) {
    val projects by container.projects.state.collectAsState()
    val all by container.providerAccess.state.collectAsState()
    val profiles by container.profiles.state.collectAsState()
    val name = profiles.profiles.firstOrNull { it.id == id }?.name ?: "this profile"
    val st = all[id] ?: AccessState()
    LaunchedEffect(id) { container.providerAccess.load(id, refresh = true) }
    val p = st.access?.providers?.firstOrNull { it.kind == "claude" }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Claude", onBack = onBack)
        when {
            p != null -> ClaudeAccountContent(p, st.isOn(p.id), name, System.currentTimeMillis(), st.problem, { v -> switchProvider(container, id, name, p, v) }, onConnectors = onConnectors.takeIf { projects.features.connectors })
            st.loading -> Text("Loading…", style = HearthType.body, color = Hearth.colors.textSecondary, modifier = Modifier.padding(16.dp))
            else -> Notice(st.problem ?: "Claude isn\u2019t on this server.", Modifier.padding(16.dp), actions = listOf("Try again" to { container.scope.launch { container.providerAccess.load(id, refresh = true) }; Unit }))
        }
    }
}
