package dev.dickey.hearth.feature.profiles

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import dev.dickey.hearth.ui.components.HField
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
import dev.dickey.hearth.data.Appearance
import dev.dickey.hearth.data.ProfileAccents
import dev.dickey.hearth.data.ProfileEngines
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

/** Thinking levels per model (1.13): the server lists what each model supports. Without a list, a model that reasons gets Off and High. */
object ThinkingLevels {
    fun of(m: dev.dickey.hearth.model.ModelInfo?): List<String> = when {
        m == null -> listOf("off", "high")   // the server default model: its levels are not known here
        m.thinkingLevels.isNotEmpty() -> m.thinkingLevels
        m.reasoning -> listOf("off", "high")
        else -> emptyList()
    }
    private val LADDER = listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")
    /** The supported level closest to [level], lower on a tie (the rule the server uses). */
    fun nearest(levels: List<String>, level: String): String {
        if (level in levels) return level
        val at = LADDER.indexOf(level).takeIf { it >= 0 } ?: return levels.firstOrNull() ?: level
        return levels.minByOrNull { l -> val d = Math.abs(LADDER.indexOf(l) - at); d * 2 + if (LADDER.indexOf(l) > at) 1 else 0 } ?: level
    }
}

/** What a permission is called, in the order the profile page shows them. */
/** The switch "Ask before risky commands": shown only when the server has it and the profile can run the shell or write files. */
object RiskyAsks {
    const val TITLE = "Ask before risky commands"
    const val SECOND = "sudo, rm -r, writes outside the workspace"
    fun value(p: Profile): Boolean? = p.askRisky?.takeIf { p.permissions.shell != dev.dickey.hearth.model.ShellMode.Off || p.permissions.files }
}

@Composable
fun RiskyAsksRow(on: Boolean, onChange: (Boolean) -> Unit) { ToggleRow(RiskyAsks.TITLE, on, onChange, second = RiskyAsks.SECOND, secondLines = 2) }

private val PERMISSION_ROWS = listOf("devices" to "Home devices", "web" to "Web", "files" to "Files", "shell" to "Shell", "weather" to "Weather")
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
                    OpenRow(p.name, if (p.id == st.active) "Active" else null, second = p.model?.modelId ?: "Server default model", onClick = { onOpen(p.id) })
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
fun ProfileDetailScreen(container: AppContainer, id: String, onBack: () -> Unit, go: (String) -> Unit = {}) {
    // 1.29: a server with per-profile switches. An older one keeps the Engine section as it was.
    val feats by container.projects.state.collectAsState()
    val byAccess = feats.features.profileAccess
    val accessAll by container.providerAccess.state.collectAsState()
    LaunchedEffect(id, byAccess) { if (byAccess) { container.providerAccess.load(id); container.profiles.loadAllowed(id) } }
    val st by container.profiles.state.collectAsState()
    val scope = rememberCoroutineScope()
    val p = st.profiles.firstOrNull { it.id == id }
    LaunchedEffect(Unit) { container.profiles.loadServer(); container.profiles.loadModelsFor(id) }
    if (p == null) { Column(Modifier.fillMaxSize()) { AppHeader("Profile", onBack = onBack); StateBlock("Not found") }; return }
    val profileAccents by container.profiles.accents.collectAsState()
    val appearance by container.settings.appearance.collectAsState(Appearance())
    val defaultAccent = ProfileAccents.defaultFor(p, appearance.accent)
    val currentAccent = profileAccents[id] ?: defaultAccent
    fun patch(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) { scope.launch { container.profiles.patch(id, buildJsonObject(build)) } }
    var dlg by remember { mutableStateOf<String?>(null) }
    val c = Hearth.colors
    val claude = st.engines.firstOrNull { it.id == "claude-code" }
    Column(Modifier.fillMaxSize()) {
        AppHeader(p.name, onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection("Profile") {
                TextRow("Name", p.name) { dlg = "name" }
                AccentRow(currentAccent, { scope.launch { container.profiles.setAccent(id, it) } }, label = "Color")
                if (profileAccents.containsKey(id)) ActionRow("Default color", { scope.launch { container.profiles.setAccent(id, null) } }, second = defaultAccent.label)
                if (byAccess) { OpenRow("Instructions") { go("profile/$id/instructions") }; OpenRow("Brain") { go("brain") } }
                if (feats.features.widgets) OpenRow(dev.dickey.hearth.feature.live.LiveLogic.TITLE) { go(dev.dickey.hearth.feature.live.liveRoute(id)) }
            }
            if (byAccess) {
                val all = container.profiles.allowedFor(st, id).orEmpty()
                val info = all.firstOrNull { it.ref == p.model }
                val onClaude = p.model?.provider == ProfileEngines.CLAUDE || (p.model == null && p.engine == ProfileEngines.CLAUDE)
                val levels = if (onClaude) dev.dickey.hearth.feature.chat.EffortLogic.profileLevels(info) else ThinkingLevels.of(info)
                AccessSections(
                    accessAll[id] ?: dev.dickey.hearth.data.AccessState(loading = true), p.name,
                    p.model?.let { m -> ModelFormat.shortModelName(m.modelId, info?.name) } ?: "Server default",
                    if (levels.size > 1) (p.thinking?.takeIf { !(onClaude && it == "auto") }?.let { ThinkingLevels.nearest(levels, it) } ?: "Server default") else null,
                    System.currentTimeMillis(),
                    AccessActions(
                        onDefault = { dlg = "model" }, onThinking = { dlg = "thinking" },
                        onOpen = { pr -> go(if (pr.kind == "claude") "profile/$id/claude" else "provider/${pr.id}") },
                        onSwitch = { pr, v -> switchProvider(container, id, p.name, pr, v) },
                        onAdd = { go("provideradd") }, onRetry = { scope.launch { container.providerAccess.load(id, refresh = true) } },
                    ),
                )
            } else SettingsSection("Engine") {
                val onClaude = p.engine == ProfileEngines.CLAUDE
                ChoiceRow("Engine", if (onClaude) "Claude Code" else "Hearth") { dlg = "engine" }
                if (claude != null && !claude.available && !onClaude) InfoRow("Claude Code", claude.reason?.takeIf { it.isNotBlank() } ?: "Not set up on the server")
                // 1.15: the server's list for this profile's engine; the built-in Claude four only on an older server.
                val models = container.profiles.modelsFor(st, p)
                ChoiceRow("Model", p.model?.let { m -> models.firstOrNull { it.id == m.modelId }?.let(ModelFormat::title) ?: ModelFormat.shortModelName(m.modelId, null) } ?: "Server default") { dlg = "model" }
                // Only the levels the chosen model supports. A model that does not think has no row.
                val info = models.firstOrNull { it.id == p.model?.modelId }
                val levels = if (onClaude) dev.dickey.hearth.feature.chat.EffortLogic.profileLevels(info) else ThinkingLevels.of(info)
                if (levels.size > 1) ChoiceRow("Thinking", p.thinking?.takeIf { !(onClaude && it == "auto") }?.let { ThinkingLevels.nearest(levels, it) } ?: "Server default") { dlg = "thinking" }
            }
            SettingsSection("Permissions") {
                PERMISSION_ROWS.forEach { (key, label) ->
                    val level = p.levels[key] ?: when { key == "shell" -> if (p.permissions.shell == dev.dickey.hearth.model.ShellMode.Off) "off" else "allow"; else -> if (p.permissions.let { when (key) { "files" -> it.files; "devices" -> it.devices; "weather" -> it.weather; else -> it.web } }) "allow" else "off" }
                    ChoiceRow(label, level.replaceFirstChar { it.uppercase() }) { dlg = "perm:$key" }
                }
                if (p.permissions.shell != dev.dickey.hearth.model.ShellMode.Off) ChoiceRow("Shell reach", p.permissions.shell.label) { dlg = "shell" }
                RiskyAsks.value(p)?.let { on -> RiskyAsksRow(on) { v -> patch { put("askRisky", v) } } }
            }
            SettingsSection("Knowledge folders") {
                p.knowledgeDirs.forEach { d -> TextRow(d.substringAfterLast('/').ifBlank { d }, "") { dlg = "dir:$d" } }
                ActionRow("Add folder", { dlg = "dir+" })
            }
            SettingsSection("Notifications") {
                ToggleRow("Notify for this profile", p.notifications.enabled, { v -> patch { put("notifications", buildJsonObject { put("enabled", v) }) } })
                OpenRow("Quiet hours", p.notifications.quiet?.let { "${it.from} to ${it.to}" } ?: "Off", second = "Reminders still make a sound".takeIf { feats.features.reminders && p.notifications.quiet != null }) { dlg = "quiet" }
            }
            if (p.template != "personal" && p.id != "personal") SettingsSection(null) { ActionRow("Delete profile", { dlg = "delete" }, destructive = true) }
            st.error?.let { Text(it, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
            Spacer(Modifier.height(24.dp))
        }
    }
    when (val d = dlg) {
        "name" -> EditDialog("Name", p.name, { if (it.isNotBlank()) patch { put("name", it.trim()) } }, { dlg = null })
        "engine" -> PickerDialog("Engine", buildList { add(ProfileEngines.HEARTH to "Hearth"); if (claude?.available == true || p.engine == ProfileEngines.CLAUDE) add(ProfileEngines.CLAUDE to "Claude Code") }, p.engine.takeIf { it == ProfileEngines.CLAUDE } ?: ProfileEngines.HEARTH,
            { e -> if (e != p.engine) scope.launch { container.profiles.setEngine(id, e) } }) { dlg = null }
        "model" -> {
            val recent by container.settings.recentModelsFor(st.active).collectAsState(emptyList())
            val allowedList = if (byAccess) container.profiles.allowedFor(st, id)?.takeIf { it.isNotEmpty() } else null
            val models = allowedList ?: container.profiles.modelsFor(st, p)
            // The profile's own model first, then the ones used lately.
            val recents = (listOfNotNull(p.model) + recent.mapNotNull { k -> k.split("|").takeIf { it.size == 2 }?.let { ModelRef(it[0], it[1]) } }).distinct()
            ModelSheet(models = models, providerNames = st.providers.associate { it.id to it.name } + (ProfileEngines.CLAUDE to "Claude Code"), current = p.model, recent = recents, profileName = null, picked = null, defaulted = false,
                // 1.29: the default model may be on either engine; the profile's engine follows it, so new chats start where the model runs.
                onPick = { m -> dlg = null; patch { put("model", buildJsonObject { put("provider", m.provider); put("modelId", m.id) }); if (allowedList != null) put("engine", if (m.provider == ProfileEngines.CLAUDE) ProfileEngines.CLAUDE else ProfileEngines.HEARTH) }; if (byAccess) scope.launch { container.providerAccess.load(id) } },
                onMakeDefault = {}, onDismiss = { dlg = null }, error = st.error, onClear = { dlg = null; patch { put("model", JsonNull) } }, allowed = allowedList != null)
        }
        "thinking" -> PickerDialog("Thinking", listOf<Pair<String?, String>>(null to "Server default") + (if (p.engine == ProfileEngines.CLAUDE) dev.dickey.hearth.feature.chat.EffortLogic.profileLevels(container.profiles.modelsFor(st, p).firstOrNull { it.id == p.model?.modelId }) else ThinkingLevels.of(st.models.firstOrNull { it.id == p.model?.modelId })).map { it to it }, p.thinking, { v -> patch { if (v == null) put("thinking", JsonNull) else put("thinking", v) } }) { dlg = null }
        "shell" -> PickerDialog("Shell", ShellMode.entries.map { it to it.label }, p.permissions.shell, { m -> patch { put("permissions", buildJsonObject { put("shell", m.wire) }) } }) { dlg = null }
        "dir+" -> EditDialog("Folder path", "", { v -> if (v.isNotBlank()) patch { put("knowledgeDirs", JsonArray((p.knowledgeDirs + v.trim()).map(::JsonPrimitive))) } }, { dlg = null }, placeholder = "/path/on/the/server")
        "quiet" -> EditDialog("Quiet hours (HH:MM-HH:MM, empty = off)", p.notifications.quiet?.let { "${it.from}-${it.to}" }.orEmpty(), { v ->
            val m = Regex("""^\s*(\d{2}:\d{2})\s*-\s*(\d{2}:\d{2})\s*$""").find(v)
            if (v.isBlank()) patch { put("notifications", buildJsonObject { put("quietHours", JsonNull) }) }
            else if (m != null) patch { put("notifications", buildJsonObject { put("quietHours", buildJsonObject { put("from", m.groupValues[1]); put("to", m.groupValues[2]) }) }) }
        }, { dlg = null })
        "delete" -> ConfirmDialog("Delete ${p.name}?", "Its conversations and memory stay on the server; the profile is archived.", "Delete", { scope.launch { if (container.profiles.archive(id)) onBack() } }, { dlg = null })
        else -> if (d != null && d.startsWith("perm:")) {
            val key = d.removePrefix("perm:")
            val cur = p.levels[key]
            PickerDialog(PERMISSION_ROWS.first { it.first == key }.second, listOf("allow" to "Allow", "ask" to "Ask", "off" to "Off"), cur ?: "allow", { lv -> patch { put("permissionLevels", buildJsonObject { put(key, lv) }) } }) { dlg = null }
        } else if (d != null && d.startsWith("dir:")) { val dir = d.removePrefix("dir:"); EditDialog("Folder path", dir, { v -> if (v.isNotBlank()) patch { put("knowledgeDirs", JsonArray(p.knowledgeDirs.map { if (it == dir) v.trim() else it }.map(::JsonPrimitive))) } }, { dlg = null }, removeStep = { back -> dev.dickey.hearth.feature.shell.AskSheet(dev.dickey.hearth.ui.components.Asks.folder(dir, p.name), { dlg = null; patch { put("knowledgeDirs", JsonArray(p.knowledgeDirs.filter { it != dir }.map(::JsonPrimitive))) } }, back) }) }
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
            else SettingsSection(null) { ProviderOrder.sorted(st.providers, { it.id }, { it.name }).forEach { p -> OpenRow(p.name, providerStatus(p), second = providerFetched(p), onClick = { onOpen(p.id) }, leading = { ProviderLogo(p.id, p.name) }) } }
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
            removeStep = if (p.keyHint != null) ({ back -> dev.dickey.hearth.feature.shell.AskSheet(dev.dickey.hearth.ui.components.Asks.providerKey(p.name), { dlg = null; save { container.profiles.setProvider(p.id, apiKey = "") } }, back) }) else null, secret = true, placeholder = "Paste key")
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
/** What came of adding a provider. [line] is what to show; [kept] = the server still has it although it does not answer. */
data class ProviderAdded(val how: ProviderAddLogic.Outcome, val line: String? = null, val kept: Boolean = false, val provider: ProviderInfo? = null)

/** Adding a provider: what the server's answer means, and the words for it. Pure. */
object ProviderAddLogic {
    enum class Outcome { Added, KeyRejected, Unreachable, Failed }
    const val LEAD = "Any service that speaks the OpenAI format: OpenAI, OpenRouter, or your own."
    const val HELP = "The key is kept on the server and never shown again."
    const val NEEDS = "Needs a name and an http(s) address"
    fun ready(name: String, url: String) = name.isNotBlank() && validUrl(url)
    fun checking(name: String) = "Asking ${name.trim()} for its list of models. This can take 15 seconds."
    /** The server tried the key once: 401 or 403 is the key, anything else is the address or the service. */
    fun outcome(p: ProviderInfo): Outcome = when {
        p.status != "error" -> Outcome.Added
        Regex("\\bHTTP (401|403)\\b").containsMatchIn(p.error.orEmpty()) -> Outcome.KeyRejected
        else -> Outcome.Unreachable
    }
    fun line(how: Outcome, name: String, noKey: Boolean, removed: Boolean): String? = when (how) {
        Outcome.Added, Outcome.Failed -> null
        Outcome.KeyRejected -> (if (noKey) "$name needs a key. Paste one and try again." else "$name didn\u2019t accept this key. Check it and paste it again.") +
            if (removed) " Nothing was added." else " It is in the list without a working key: open it there to change the key."
        Outcome.Unreachable -> "Nothing answered at that address. Check it, or try again when the service is up." +
            if (removed) " Nothing was added." else " It is in the list, and will work once the address answers."
    }
}

data class ProviderAddUi(val name: String = "", val url: String = "", val key: String = "", val busy: Boolean = false, val problem: String? = null, val keyWrong: Boolean = false, val addressWrong: Boolean = false)

/** The three fields on the page itself; a refusal keeps everything typed and marks the field to fix. */
@Composable
fun ProviderAddContent(ui: ProviderAddUi, onName: (String) -> Unit, onUrl: (String) -> Unit, onKey: (String) -> Unit, onAdd: () -> Unit, keyFocus: androidx.compose.ui.focus.FocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }) {
    val c = Hearth.colors
    val ok = ProviderAddLogic.ready(ui.name, ui.url)
    var keyFocused by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(ProviderAddLogic.LEAD, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 4.dp, vertical = 12.dp))
        HField(ui.name, onName, "Name", enabled = !ui.busy)
        Spacer(Modifier.height(10.dp))
        HField(ui.url, onUrl, "Address", placeholder = "https://example.com/v1", wrong = ui.addressWrong, enabled = !ui.busy)
        Spacer(Modifier.height(10.dp))
        // The key shows while it is being typed or pasted, and is covered once the field is left.
        HField(ui.key, onKey, "API key", Modifier.focusRequester(keyFocus).onFocusChanged { keyFocused = it.isFocused }, placeholder = "Optional", secret = !keyFocused, wrong = ui.keyWrong, enabled = !ui.busy)
        Text(if (ui.busy) ProviderAddLogic.checking(ui.name) else ProviderAddLogic.HELP, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp).semantics { if (ui.busy) liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        if (ui.problem != null && !ui.busy) Text(ui.problem, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp).semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        Spacer(Modifier.height(8.dp))
        dev.dickey.hearth.feature.projects.PlainButton(if (ui.busy) "Checking the key\u2026" else "Add provider", onAdd, Modifier.fillMaxWidth(), enabled = ok, busy = ui.busy)
        if (!ok) Text(ProviderAddLogic.NEEDS, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun ProviderAddScreen(container: AppContainer, /** What else belongs to adding it here, before the page closes. */ onAdded: suspend (ProviderInfo) -> Unit = {}, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var ui by remember { mutableStateOf(ProviderAddUi()) }
    val keyFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { container.profiles.clearError() }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Add provider", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            ProviderAddContent(ui,
                onName = { ui = ui.copy(name = it, problem = null) }, onUrl = { ui = ui.copy(url = it, problem = null, addressWrong = false) }, onKey = { ui = ui.copy(key = it, problem = null, keyWrong = false) },
                onAdd = {
                    if (!ui.busy && ProviderAddLogic.ready(ui.name, ui.url)) {
                        val asked = ui; ui = ui.copy(busy = true, problem = null, keyWrong = false, addressWrong = false)
                        // Not tied to the page: leaving while the server checks must not leave a half-added provider behind.
                        container.scope.launch {
                            val r = container.profiles.addProviderChecked(asked.name, asked.url, asked.key)
                            if (r.how == ProviderAddLogic.Outcome.Added) r.provider?.let { onAdded(it) }
                            scope.launch {
                                if (r.how == ProviderAddLogic.Outcome.Added || r.kept) { if (r.how == ProviderAddLogic.Outcome.Added) onBack() else ui = ui.copy(busy = false, problem = r.line) }
                                else {
                                    ui = ui.copy(busy = false, problem = r.line, keyWrong = r.how == ProviderAddLogic.Outcome.KeyRejected, addressWrong = r.how == ProviderAddLogic.Outcome.Unreachable)
                                    if (r.how == ProviderAddLogic.Outcome.KeyRejected) runCatching { keyFocus.requestFocus() }
                                }
                            }
                        }
                    }
                }, keyFocus = keyFocus)
        }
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
