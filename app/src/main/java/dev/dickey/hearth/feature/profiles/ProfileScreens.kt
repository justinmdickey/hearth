package dev.dickey.hearth.feature.profiles

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.model.*
import dev.dickey.hearth.ui.components.*
import dev.dickey.hearth.ui.theme.AccentChoice
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val THINKING_LEVELS = listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")
private val TEMPLATES = listOf<Pair<String?, String>>(null to "Blank", "homelab" to "Homelab", "work" to "Work")

/** Settings › Profiles: every profile, which one is active, and Add. */
@Composable
fun ProfilesScreen(container: AppContainer, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val st by container.profiles.state.collectAsState()
    val scope = rememberCoroutineScope()
    var template by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { container.profiles.refresh() }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Profiles", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            if (st.available == false) StateBlock("This server doesn't have profiles yet")
            SettingsSection(null) {
                st.profiles.filter { !it.archived }.forEach { p ->
                    OpenRow(p.name, if (p.id == st.active) "Active" else null, second = listOfNotNull(p.model?.modelId ?: "Server default model", if (p.topicCount == 1) "1 topic" else "${p.topicCount} topics").joinToString(" · "), onClick = { onOpen(p.id) })
                }
            }
            st.error?.let { Text(it, style = HearthType.body, color = Hearth.colors.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
            if (st.available == true) SettingsSection(null) { ActionRow("Add profile", { template = true }) }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (template) PickerDialog("Start from", TEMPLATES, null, { naming = it ?: "" }) { template = false }
    naming?.let { t -> EditDialog("Name", "", { name -> if (name.isNotBlank()) scope.launch { container.profiles.create(name.trim(), t.ifBlank { null }) } }, { naming = null }, placeholder = "Profile name") }
}

/** One profile's settings. Every change is saved at once. */
@Composable
fun ProfileDetailScreen(container: AppContainer, id: String, onBack: () -> Unit) {
    val st by container.profiles.state.collectAsState()
    val accents by container.profiles.accents.collectAsState()
    val look by container.settings.appearance.collectAsState(dev.dickey.hearth.data.Appearance())
    val scope = rememberCoroutineScope()
    val p = st.profiles.firstOrNull { it.id == id }
    LaunchedEffect(Unit) { container.profiles.loadServer() }
    if (p == null) { Column(Modifier.fillMaxSize()) { AppHeader("Profile", onBack = onBack); StateBlock("Not found") }; return }
    fun patch(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) { scope.launch { container.profiles.patch(id, buildJsonObject(build)) } }
    var dlg by remember { mutableStateOf<String?>(null) }
    val c = Hearth.colors
    val claude = st.engines.firstOrNull { it.id == "claude-code" }
    Column(Modifier.fillMaxSize()) {
        AppHeader(p.name, onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("Profile") {
                TextRow("Name", p.name) { dlg = "name" }
                AccentRow(accents[id] ?: look.accent) { a -> scope.launch { container.profiles.setAccent(id, a) } }
            }
            SettingsSection("Engine") {
                InfoRow("Engine", "Hearth")
                if (claude != null) InfoRow("Claude Code", if (claude.available) "Available" else "Not set up on the server")
                val models = st.models
                ChoiceRow("Model", p.model?.let { m -> models.firstOrNull { it.id == m.modelId }?.name ?: m.modelId } ?: "Server default") { dlg = "model" }
                ChoiceRow("Thinking", p.thinking ?: "Server default") { dlg = "thinking" }
            }
            SettingsSection("Context") {
                val def = p.autocompactPercent == null
                ToggleRow("Auto-compact at the default", def, { on -> patch { if (on) put("autocompactPercent", JsonNull) else put("autocompactPercent", Profile.DEFAULT_AUTOCOMPACT) } }, second = "${Profile.DEFAULT_AUTOCOMPACT}%")
                if (!def) AutocompactSlider(p.autocompactPercent!!) { v -> patch { put("autocompactPercent", v) } }
            }
            SettingsSection("Permissions") {
                ChoiceRow("Shell", p.permissions.shell.label) { dlg = "shell" }
                ToggleRow("Files", p.permissions.files, { v -> patch { put("permissions", buildJsonObject { put("files", v) }) } })
                ToggleRow("Home devices", p.permissions.devices, { v -> patch { put("permissions", buildJsonObject { put("devices", v) }) } })
                ToggleRow("Weather", p.permissions.weather, { v -> patch { put("permissions", buildJsonObject { put("weather", v) }) } })
                ToggleRow("Web", p.permissions.web, { v -> patch { put("permissions", buildJsonObject { put("web", v) }) } })
            }
            SettingsSection("Knowledge folders") {
                p.knowledgeDirs.forEach { d -> TextRow(d.substringAfterLast('/').ifBlank { d }, "") { dlg = "dir:$d" } }
                ActionRow("Add folder", { dlg = "dir+" })
            }
            SettingsSection("Notifications") {
                ToggleRow("Notify for this profile", p.notifications.enabled, { v -> patch { put("notifications", buildJsonObject { put("enabled", v) }) } })
                ChoiceRow("Quiet hours", p.notifications.quiet?.let { "${it.from} to ${it.to}" } ?: "Off") { dlg = "quiet" }
            }
            if (p.template != "personal" && p.id != "personal") SettingsSection(null) { ActionRow("Delete profile", { dlg = "delete" }, destructive = true) }
            st.error?.let { Text(it, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
            Spacer(Modifier.height(24.dp))
        }
    }
    when (val d = dlg) {
        "name" -> EditDialog("Name", p.name, { if (it.isNotBlank()) patch { put("name", it.trim()) } }, { dlg = null })
        "model" -> PickerDialog("Model", listOf<Pair<String?, String>>(null to "Server default") + st.models.map { it.id to it.name }, p.model?.modelId,
            { id2 -> patch { if (id2 == null) put("model", JsonNull) else put("model", buildJsonObject { put("provider", st.models.first { it.id == id2 }.provider); put("modelId", id2) }) } }) { dlg = null }
        "thinking" -> PickerDialog("Thinking", listOf<Pair<String?, String>>(null to "Server default") + THINKING_LEVELS.map { it to it }, p.thinking, { v -> patch { if (v == null) put("thinking", JsonNull) else put("thinking", v) } }) { dlg = null }
        "shell" -> PickerDialog("Shell", ShellMode.entries.map { it to it.label }, p.permissions.shell, { m -> patch { put("permissions", buildJsonObject { put("shell", m.wire) }) } }) { dlg = null }
        "dir+" -> EditDialog("Folder path", "", { v -> if (v.isNotBlank()) patch { put("knowledgeDirs", JsonArray((p.knowledgeDirs + v.trim()).map(::JsonPrimitive))) } }, { dlg = null }, placeholder = "/path/on/the/server")
        "quiet" -> EditDialog("Quiet hours (HH:MM-HH:MM, empty = off)", p.notifications.quiet?.let { "${it.from}-${it.to}" }.orEmpty(), { v ->
            val m = Regex("""^\s*(\d{2}:\d{2})\s*-\s*(\d{2}:\d{2})\s*$""").find(v)
            if (v.isBlank()) patch { put("notifications", buildJsonObject { put("quietHours", JsonNull) }) }
            else if (m != null) patch { put("notifications", buildJsonObject { put("quietHours", buildJsonObject { put("from", m.groupValues[1]); put("to", m.groupValues[2]) }) }) }
        }, { dlg = null })
        "delete" -> ConfirmDialog("Delete ${p.name}?", "Its conversations and memory stay on the server; the profile is archived.", "Delete", { scope.launch { if (container.profiles.archive(id)) onBack() } }, { dlg = null })
        else -> if (d != null && d.startsWith("dir:")) { val dir = d.removePrefix("dir:"); EditDialog("Folder path", dir, { v -> if (v.isNotBlank()) patch { put("knowledgeDirs", JsonArray(p.knowledgeDirs.map { if (it == dir) v.trim() else it }.map(::JsonPrimitive))) } }, { dlg = null }, onRemove = { patch { put("knowledgeDirs", JsonArray(p.knowledgeDirs.filter { it != dir }.map(::JsonPrimitive))) } }) }
    }
}

@Composable
private fun AutocompactSlider(value: Int, onDone: (Int) -> Unit) {
    val c = Hearth.colors
    var v by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text("Compact at ${v.toInt()}%", style = HearthType.rowTitle, color = c.text)
        Slider(v, { v = it }, onValueChangeFinished = { onDone(v.toInt()) }, valueRange = 20f..95f,
            colors = SliderDefaults.colors(thumbColor = c.accent, activeTrackColor = c.accent, inactiveTrackColor = c.track))
    }
}

/** Settings › Server details: version, engines, models, recent errors. */
@Composable
fun ServerDetailsScreen(container: AppContainer, onBack: () -> Unit) {
    val st by container.profiles.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { container.profiles.loadServer() }
    val i = st.info
    Column(Modifier.fillMaxSize()) {
        AppHeader("Server", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("Version") {
                InfoRow("Server", i?.version ?: "—")
                i?.piVersion?.let { InfoRow("Engine", it) }
                i?.uptimeSeconds?.let { InfoRow("Running for", uptime(it)) }
            }
            SettingsSection("Engines") {
                (if (st.engines.isNotEmpty()) st.engines else i?.engines.orEmpty()).forEach { e -> InfoRow(e.name, if (e.available) "Available" else (e.reason ?: "Not available")) }
            }
            SettingsSection("Models") {
                InfoRow("Listed", st.models.size.toString())
                st.models.take(8).forEach { m -> InfoRow(m.name, m.contextWindow?.let { dev.dickey.hearth.feature.chat.ChatLogic.shortTokens(it) + " window" } ?: "") }
                ActionRow("Refresh models", { scope.launch { container.profiles.refreshModels() } })
            }
            SettingsSection("Recent errors") {
                val errs = i?.errors.orEmpty()
                if (errs.isEmpty()) InfoRow("Errors", "None")
                else errs.takeLast(10).forEach { Text(it, style = HearthType.caption, color = Hearth.colors.textSecondary, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

fun uptime(s: Long): String = when { s < 3600 -> "${s / 60} min"; s < 86400 -> "${s / 3600} h ${(s % 3600) / 60} min"; else -> "${s / 86400} d ${(s % 86400) / 3600} h" }

/** Settings › Providers: where the models come from. Tap one to edit it; Add provider makes a custom OpenAI-compatible one. */
@Composable
fun ProvidersScreen(container: AppContainer, onBack: () -> Unit, onOpen: (String) -> Unit, onAdd: () -> Unit) {
    val st by container.profiles.state.collectAsState()
    LaunchedEffect(Unit) { container.profiles.loadProviders() }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Providers", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            if (st.providers.isEmpty()) StateBlock(if (st.error != null) st.error.orEmpty() else "No providers on this server")
            else SettingsSection(null) { st.providers.forEach { p -> OpenRow(p.name, providerStatus(p), second = providerFetched(p), onClick = { onOpen(p.id) }) } }
            if (st.providers.isNotEmpty()) SettingsSection(null) { ActionRow("Add provider", onAdd) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** One provider: edit it. Built-ins change only their key and the switch; custom ones also name and address, and can be deleted. */
@Composable
fun ProviderEditScreen(container: AppContainer, id: String, onBack: () -> Unit) {
    val st by container.profiles.state.collectAsState()
    val scope = rememberCoroutineScope()
    val p = st.providers.firstOrNull { it.id == id }
    var dlg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    // A save can wait on the provider (the server fetches its list; up to 15 s): say so.
    fun save(block: suspend () -> Unit) { busy = true; scope.launch { try { block() } finally { busy = false } } }
    LaunchedEffect(Unit) { container.profiles.refresh(); if (st.providers.isEmpty()) container.profiles.loadProviders() }   // fresh profiles: the delete warning names who defaults to it
    if (p == null) { Column(Modifier.fillMaxSize()) { AppHeader("Provider", onBack = onBack); StateBlock("Not found") }; return }
    Column(Modifier.fillMaxSize()) {
        AppHeader(p.name, onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection(null) {
                InfoRow("Status", if (busy) "Updating…" else providerStatus(p))
                InfoRow("Models", providerFetched(p))
                ToggleRow("Enabled", p.enabled, { v -> save { container.profiles.setProvider(p.id, enabled = v) } })
            }
            SettingsSection("Connection") {
                if (p.builtin) { InfoRow("Name", p.name); if (p.baseUrl.isNotBlank()) InfoRow("Address", p.baseUrl) }
                else { TextRow("Name", p.name) { dlg = "name" }; TextRow("Address", p.baseUrl.ifBlank { "Not set" }) { dlg = "url" } }
                // The key field is empty and masked; a saved key is never read back.
                ChoiceRow("API key", p.keyHint ?: "Not set") { dlg = "key" }
            }
            if (!p.builtin) SettingsSection(null) { ActionRow("Delete provider", { dlg = "delete" }, destructive = true) }
            st.error?.let { Text(it, style = HearthType.body, color = Hearth.colors.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
            Spacer(Modifier.height(24.dp))
        }
    }
    when (dlg) {
        "name" -> EditDialog("Name", p.name, { if (it.isNotBlank()) save { container.profiles.setProvider(p.id, name = it.trim()) } }, { dlg = null })
        "url" -> EditDialog("Address", p.baseUrl, { if (it.isNotBlank()) save { container.profiles.setProvider(p.id, baseUrl = it.trim()) } }, { dlg = null }, placeholder = "https://host/v1")
        "key" -> EditDialog("${p.name} key", "", { v -> if (v.isNotBlank()) save { container.profiles.setProvider(p.id, apiKey = v.trim()) } }, { dlg = null },
            onRemove = if (p.keyHint != null) ({ save { container.profiles.setProvider(p.id, apiKey = "") } }) else null, secret = true, placeholder = "Paste key")
        "delete" -> ConfirmDialog("Delete ${p.name}?", deleteWarning(p.name, container.profiles.profilesUsing(p.id)), "Delete", { scope.launch { if (container.profiles.deleteProvider(p.id)) onBack() } }, { dlg = null })
    }
}

/** What the delete dialog says: which profiles default to this provider's models, if any. */
fun deleteWarning(provider: String, profiles: List<String>): String = when (profiles.size) {
    0 -> "Its models leave the list. A conversation using one stops working at its next turn."
    1 -> "${profiles[0]} defaults to one of its models and will need a new one. A conversation using one stops working at its next turn."
    else -> profiles.dropLast(1).joinToString(", ") + " and " + profiles.last() + " default to its models and will need new ones. A conversation using one stops working at its next turn."
}

/** Add a custom OpenAI-compatible provider: name, address, optional key. */
@Composable
fun ProviderAddScreen(container: AppContainer, onBack: () -> Unit) {
    val st by container.profiles.state.collectAsState()
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }; var url by remember { mutableStateOf("") }; var key by remember { mutableStateOf("") }
    var dlg by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { container.profiles.clearError() }
    val ok = name.isNotBlank() && validUrl(url)
    Column(Modifier.fillMaxSize()) {
        AppHeader("Add provider", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("OpenAI-compatible") {
                TextRow("Name", name.ifBlank { "Required" }) { dlg = "name" }
                TextRow("Address", url.ifBlank { "https://host/v1" }) { dlg = "url" }
                ChoiceRow("API key", if (key.isBlank()) "Optional" else "•".repeat(8)) { dlg = "key" }
            }
            SettingsSection(null) { ActionRow(if (busy) "Adding…" else "Add", { if (ok && !busy) { busy = true; scope.launch { val p = container.profiles.addProvider(name, url, key); busy = false; if (p != null) onBack() } } }, second = if (ok) null else "Needs a name and an http(s) address") }
            st.error?.let { Text(it, style = HearthType.body, color = Hearth.colors.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
        }
    }
    when (dlg) {
        "name" -> EditDialog("Name", name, { name = it.trim() }, { dlg = null })
        "url" -> EditDialog("Address", url, { url = it.trim() }, { dlg = null }, placeholder = "https://host/v1")
        "key" -> EditDialog("API key", "", { key = it.trim() }, { dlg = null }, secret = true, placeholder = "Paste key")
    }
}

fun validUrl(s: String): Boolean = Regex("^https?://[^\\s/]+.*$", RegexOption.IGNORE_CASE).matches(s.trim())

/** "3 models · fetched 12 min ago". */
fun providerFetched(p: ProviderInfo): String = (if (p.modelCount == 1) "1 model" else "${p.modelCount} models") + " · fetched " + ModelFormat.ago(p.fetchedAt)

fun providerStatus(p: ProviderInfo): String = when {
    !p.enabled -> "Off"
    p.status == "no_key" -> "No key"
    p.status == "error" -> p.error?.takeIf { it.isNotBlank() }?.take(60) ?: "Error"
    else -> "OK"
}
