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

/** Settings › Providers: where the models come from. The key is typed once; afterwards only its last four letters are shown. */
@Composable
fun ProvidersScreen(container: AppContainer, onBack: () -> Unit) {
    val st by container.profiles.state.collectAsState()
    val scope = rememberCoroutineScope()
    var keyFor by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { container.profiles.loadProviders() }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Providers", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            if (st.providers.isEmpty()) StateBlock(if (st.error != null) st.error.orEmpty() else "No providers on this server")
            st.providers.forEach { p ->
                SettingsSection(p.name) {
                    InfoRow("Status", providerStatus(p))
                    ToggleRow("Enabled", p.enabled, { v -> scope.launch { container.profiles.setProvider(p.id, enabled = v) } })
                    ChoiceRow("API key", p.keyHint ?: "Not set") { keyFor = p.id }
                }
            }
            st.error?.let { if (st.providers.isNotEmpty()) Text(it, style = HearthType.body, color = Hearth.colors.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
            Spacer(Modifier.height(24.dp))
        }
    }
    keyFor?.let { id ->
        val p = st.providers.firstOrNull { it.id == id }
        // The field starts empty and is masked: a saved key is never read back. Remove clears it on the server.
        EditDialog("${p?.name ?: "Provider"} key", "", { v -> if (v.isNotBlank()) scope.launch { container.profiles.setProvider(id, apiKey = v.trim()) } }, { keyFor = null },
            onRemove = if (p?.keyHint != null) ({ scope.launch { container.profiles.setProvider(id, apiKey = "") } }) else null, secret = true, placeholder = "Paste key")
    }
}

fun providerStatus(p: ProviderInfo): String = when {
    !p.enabled -> "Off"
    p.status == "no_key" -> "No key"
    p.status == "error" -> p.error?.takeIf { it.isNotBlank() }?.take(60) ?: "Error"
    else -> if (p.modelCount == 1) "OK · 1 model" else "OK · ${p.modelCount} models"
}
