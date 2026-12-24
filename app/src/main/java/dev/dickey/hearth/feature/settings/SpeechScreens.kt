package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.SttConfig
import dev.dickey.hearth.data.SttModelsState
import dev.dickey.hearth.data.TtsConfig
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.HDialog
import dev.dickey.hearth.ui.components.HField
import dev.dickey.hearth.ui.components.InfoRow
import dev.dickey.hearth.ui.components.LoadLine
import dev.dickey.hearth.ui.components.OpenRow
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.StatusDot
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import dev.dickey.hearth.voice.Connected
import dev.dickey.hearth.voice.EndpointCheck
import dev.dickey.hearth.voice.EndpointDraft
import dev.dickey.hearth.voice.EndpointModels
import dev.dickey.hearth.voice.FoundModels
import dev.dickey.hearth.voice.PickOption
import dev.dickey.hearth.voice.SpeechKind
import dev.dickey.hearth.voice.SpeechPage
import dev.dickey.hearth.voice.SpeechService
import dev.dickey.hearth.voice.SttChoice
import dev.dickey.hearth.voice.SttModelLogic
import kotlinx.coroutines.launch

/** [ownAddress]: a speech address of the phone's own is set. [custom]: it is offered. [canAdd]: this server can be given a provider for speech. [profile]: whose choice this is, when there is more than one. */
data class SttUi(
    val state: SttModelsState = SttModelsState(), val chosen: SttChoice = SttChoice.Default, val ownAddress: Boolean = false, val custom: Boolean = false,
    val canAdd: Boolean = false, val profile: String? = null,
    /** A provider that was added for this page a moment ago, and what went wrong when it was switched on. */
    val added: String? = null, val addedProblem: String? = null, val refreshing: Boolean = false,
)

class SttActions(
    val onPick: (SttChoice) -> Unit = {}, val onAdd: () -> Unit = {}, val onAddedSeen: () -> Unit = {}, val onRetry: () -> Unit = {}, val onRefresh: () -> Unit = {}, val onBack: () -> Unit = {},
)

/** A service, and one of its models. [form]: the fields of an address kept on the phone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SttContent(ui: SttUi, a: SttActions, form: @Composable () -> Unit = {}) {
    val c = Hearth.colors
    val list = ui.state.list
    var custom by rememberSaveable { mutableStateOf(false) }
    // What is open: "" nothing, "service", or "model:<name of the service>".
    var open by rememberSaveable { mutableStateOf("") }
    var line by rememberSaveable { mutableStateOf<String?>(null) }
    val service = if (custom) SpeechService.Custom else SpeechPage.serviceOf(ui.chosen)
    fun take(ch: SttChoice) { custom = false; line = null; a.onPick(ch) }
    fun pick(s: SpeechService) { line = null; when (val n = SpeechPage.picked(s, list, ui.ownAddress)) { is SpeechPage.Next.Take -> take(n.choice); SpeechPage.Next.AskModel -> open = "model:${s.name}"; SpeechPage.Next.Form -> custom = true } }
    // Back from "Add provider": its model is picked if it has one, else the person chooses.
    LaunchedEffect(ui.added, list) {
        val name = ui.added ?: return@LaunchedEffect
        if (list == null) return@LaunchedEffect
        val s = SpeechService.Provider(name)
        val said = ui.addedProblem ?: SpeechPage.addedLine(name, list)
        if (SpeechPage.models(list, s).isNotEmpty()) pick(s) else if (SpeechPage.unmarked(list, s).isNotEmpty()) open = "model:$name"
        line = said
        a.onAddedSeen()
    }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Speech to text", onBack = a.onBack)
        LoadLine(ui.state.loading && !ui.refreshing)
        PullToRefreshBox(isRefreshing = ui.refreshing, onRefresh = a.onRefresh, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (ui.profile != null) Text("For ${ui.profile}", style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 28.dp, vertical = 4.dp))
                if (ui.state.problem != null) Row(Modifier.fillMaxWidth().padding(start = 28.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(ui.state.problem, style = HearthType.body, color = c.error, modifier = Modifier.weight(1f)); TextAction("Try again", a.onRetry)
                }
                SettingsSection(null) {
                    OpenRow("Service", service.name) { open = "service" }
                    val live = SpeechPage.models(list, service)
                    if (service is SpeechService.Provider || (service == SpeechService.Hearth && (live.isNotEmpty() || ui.chosen is SttChoice.Model)))
                        OpenRow("Model", (ui.chosen as? SttChoice.Model)?.label ?: SpeechPage.DEFAULT_MODEL, second = if ((ui.chosen as? SttChoice.Model)?.live == true) "Live" else null) { open = "model:${service.name}" }
                    if (ui.canAdd) OpenRow("Add provider", onClick = a.onAdd)
                }
                (line ?: list?.unreachable?.takeIf { it.isNotEmpty() }?.let { "Can\u2019t reach ${it.joinToString(", ")} right now." })?.let {
                    Text(it, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite })
                }
                if (service == SpeechService.Custom) form()
                Spacer(Modifier.height(24.dp))
            }
        }
    }
    if (open == "service") {
        val all = SpeechPage.services(list, ui.custom)
        // Offline the chosen one still shows, though the list could not be read.
        val shown = if (service in all) all else all + service
        val unmarked = SpeechPage.unmarkedServices(list).filter { it !in shown }
        SpeechPicker("Service", shown.map { PickOption(it, it.name) }, unmarked.map { PickOption(it, it.name) }, "Show all services", { it == service }, { open = ""; if (it != service) pick(it) }) { open = "" }
    } else if (open.startsWith("model:")) {
        val s = SpeechPage.services(list, false).plus(SpeechPage.unmarkedServices(list)).firstOrNull { it.name == open.removePrefix("model:") } ?: service
        val known = SpeechPage.models(list, s); val rest = SpeechPage.unmarked(list, s)
        val kept = (ui.chosen as? SttChoice.Model)?.takeIf { k -> SpeechPage.serviceOf(k) == s && (known + rest).none { it.id == k.id } }
        val first = (if (s == SpeechService.Hearth) listOf(PickOption<SttChoice>(SttChoice.Default, SpeechPage.DEFAULT_MODEL)) else emptyList()) + listOfNotNull(kept?.let { PickOption<SttChoice>(it, it.label) })
        SpeechPicker(if (s == SpeechService.Hearth) "Model" else s.name, first + SpeechPage.options(known, known + rest), SpeechPage.options(rest, known + rest), "Show all models", { SpeechPage.same(it, ui.chosen) }, { open = ""; take(it) }) { open = "" }
    }
}

/** A picker for lists of any length: search when it is long, and [more] behind a row that says so ([moreLabel]). */
@Composable
fun <T> SpeechPicker(title: String, options: List<PickOption<T>>, more: List<PickOption<T>>, moreLabel: String, selected: (T) -> Boolean, onPick: (T) -> Unit, onDismiss: () -> Unit) {
    val c = Hearth.colors
    // Nothing else to show, or what is chosen is among them: open from the start.
    var all by rememberSaveable { mutableStateOf(options.isEmpty() || more.any { selected(it.value) }) }
    var q by rememberSaveable { mutableStateOf("") }
    val whole = if (all) options + more else options
    val shown = remember(whole, q) { SpeechPage.search(whole, q) }
    HDialog(title, onDismiss, confirm = {}, body = {
        if (whole.size > SttModelLogic.SEARCH_FROM) SearchField(q) { q = it }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp).semantics { contentDescription = "Options" }) {
            items(shown) { o ->
                val on = selected(o.value)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(on, role = Role.RadioButton) { onPick(o.value) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(on, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = c.accentText, unselectedColor = c.textSecondary))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(o.label, style = HearthType.rowTitle, color = c.text)
                        if (o.second != null) Text(o.second, style = HearthType.caption, color = c.textMuted)
                    }
                }
            }
            if (shown.isEmpty()) item("none") { Text("No matches", style = HearthType.body, color = c.textMuted, modifier = Modifier.padding(vertical = 16.dp)) }
            if (!all && more.isNotEmpty()) item("more") { TextAction(moreLabel, { all = true }) }
        }
    })
}

@Composable
private fun SearchField(q: String, onChange: (String) -> Unit) {
    val c = Hearth.colors
    BasicTextField(
        q, onChange, singleLine = true, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText),
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).semantics { contentDescription = "Search models" },
        decorationBox = { inner ->
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(c.surface).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                if (q.isEmpty()) Text("Search models", style = HearthType.rowTitle, color = c.textMuted); inner()
            }
        },
    )
}

/** A speech address kept on this phone. [found] and [voices]: what it offers; [asked]: it was asked, so without a list the names are typed. */
data class EndpointUi(
    val address: String = "", val key: String = "", val keySaved: Boolean = false, val model: String = "", val voice: String? = null,
    val found: FoundModels? = null, val voices: List<String>? = null, val asked: Boolean = false,
    val saved: Boolean = false, val ok: Boolean? = null, val checking: Boolean = false, val error: String? = null,
    /** More than one model and none chosen yet: the picker opens. */
    val choose: Boolean = false,
)

class EndpointActions(
    val onAddress: (String) -> Unit = {}, val onKey: (String) -> Unit = {}, val onModel: (String) -> Unit = {}, val onVoice: (String) -> Unit = {},
    /** Picked from a list: tried and saved at once. */
    val onPickModel: (String) -> Unit = {}, val onPickVoice: (String) -> Unit = {}, val onChosen: () -> Unit = {},
    val onConnect: () -> Unit = {}, val onRemove: () -> Unit = {},
)

/** Address and key; the models (and voices) come from the address itself. The same for both speech pages. */
@Composable
fun EndpointForm(ui: EndpointUi, a: EndpointActions) {
    val c = Hearth.colors
    var open by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(ui.choose) { if (ui.choose) { open = "model"; a.onChosen() } }
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.padding(start = 12.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(if (ui.saved) ui.ok else null)
                Text(if (ui.checking) "Checking\u2026" else if (!ui.saved) "Not set" else if (ui.ok == true) "Connected" else "Saved", style = HearthType.body, color = c.textSecondary)
            }
            HField(ui.address, a.onAddress, "Address", placeholder = "https://speech.example.com/v1")
            HField(ui.key, a.onKey, "API key", placeholder = if (ui.keySaved) "Saved" else "Optional", secret = true)
            // Only an address that has no list needs a name typed.
            if (ui.asked && ui.found == null) HField(ui.model, a.onModel, "Model")
            if (ui.asked && ui.voice != null && ui.voices == null && (ui.found == null || ui.saved)) HField(ui.voice, a.onVoice, "Voice")
        }
        val rows = ui.found != null || (ui.saved && !ui.asked)
        if (rows) SettingsSection(null) {
            if (ui.found == null) InfoRow("Model", ui.model)
            else OpenRow("Model", ui.model.takeIf { it in ui.found.all } ?: "Choose") { open = "model" }
            if (ui.voices != null && ui.voice != null) OpenRow("Voice", ui.voice) { open = "voice" }
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            PillButton(if (ui.checking) "Checking\u2026" else "Connect", a.onConnect, enabled = !ui.checking && ui.address.isNotBlank())
            if (ui.saved) TextAction("Remove", a.onRemove, enabled = !ui.checking)
        }
        if (ui.error != null) Text(ui.error, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 28.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (open == "model" && ui.found != null) SpeechPicker("Model", ui.found.fit.map { PickOption(it, it) }, ui.found.rest.map { PickOption(it, it) }, "Show all models", { it == ui.model }, { open = ""; a.onPickModel(it) }) { open = "" }
    if (open == "voice" && ui.voices != null) SpeechPicker("Voice", ui.voices.map { PickOption(it, it) }, emptyList(), "", { it == ui.voice }, { open = ""; a.onPickVoice(it) }) { open = "" }
}

/** The form with its state. [saved] is what the phone keeps; [save] null = remove it. */
@Composable
private fun EndpointPart(container: AppContainer, kind: SpeechKind, saved: EndpointDraft, save: suspend (EndpointDraft?) -> Unit) {
    val scope = rememberCoroutineScope()
    val isSaved = saved.address.isNotBlank()
    var ui by remember { mutableStateOf(EndpointUi(saved.address, "", saved.key.isNotBlank(), saved.model, saved.voice, saved = isSaved)) }
    // What it offers now, each time the page opens.
    LaunchedEffect(Unit) {
        if (!isSaved) return@LaunchedEffect
        val seen = EndpointCheck.offers(container.http, saved, kind)
        // Typed over or tried meanwhile: that says more.
        if (!ui.checking && !ui.asked && ui.address == saved.address && ui.key.isEmpty()) ui = seen.fold({ (found, voices) -> ui.copy(found = found, voices = voices, asked = true) }, { ui.copy(asked = true, ok = false, error = it.message) })
    }
    fun connect(model: String = ui.model, voice: String? = ui.voice) {
        if (ui.checking) return
        val d = EndpointDraft(ui.address.trim(), EndpointCheck.key(ui.address, ui.key, saved), model.trim(), voice?.trim())
        ui = ui.copy(checking = true, error = null, model = model, voice = voice)
        scope.launch {
            when (val r = EndpointCheck.connect(container.http, d, kind)) {
                is Connected.Works -> {
                    save(r.draft)
                    ui = EndpointUi(r.draft.address, "", r.draft.key.isNotBlank(), r.draft.model, r.draft.voice, r.found, r.voices, asked = true, saved = true, ok = true)
                }
                is Connected.Choose -> ui = ui.copy(checking = false, found = r.found, asked = true, choose = true)
                is Connected.Failed -> ui = ui.copy(checking = false, ok = false, error = r.line, found = r.found, voices = r.voices, asked = r.reached)
            }
        }
    }
    fun other(address: String = ui.address, key: String = ui.key) { ui = ui.copy(address = address, key = key, found = null, voices = null, asked = false, error = null, ok = null) }
    EndpointForm(ui.copy(saved = isSaved, keySaved = saved.key.isNotBlank() && ui.address.trim() == saved.address), EndpointActions(
        onAddress = { other(address = it) }, onKey = { other(key = it) }, onModel = { ui = ui.copy(model = it) }, onVoice = { ui = ui.copy(voice = it) },
        onPickModel = { connect(model = it) }, onPickVoice = { connect(voice = it) }, onChosen = { ui = ui.copy(choose = false) },
        onConnect = { connect() }, onRemove = { scope.launch { save(null); ui = EndpointUi(voice = saved.voice?.let { EndpointCheck.VOICE }) } },
    ))
}

/** Speech to text in Settings, for the profile on screen. A server that takes no model leaves only the address of one's own. */
@Composable
fun SttScreen(container: AppContainer, onAdd: () -> Unit, onBack: () -> Unit) {
    val s = container.settings
    val f = container.projects.state.collectAsState().value.features
    val profiles by container.profiles.state.collectAsState()
    val active = profiles.active
    val own by s.stt.collectAsState(null)
    val saved = own ?: return
    val form: @Composable () -> Unit = {
        EndpointPart(container, SpeechKind.ToText, EndpointDraft(saved.address, saved.apiKey, saved.model)) { d ->
            s.setStt(d?.let { SttConfig(it.address, it.model, it.key) } ?: SttConfig())
            // Connecting an address is choosing it, for the profile on screen.
            if (d != null && container.voiceModels() == true) container.sttModels.choose(active, SttChoice.Own)
        }
    }
    if (!f.voiceModels) { Column(Modifier.fillMaxSize()) { AppHeader("Speech to text", onBack = onBack); Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { form() } }; return }
    val state by container.sttModels.state.collectAsState()
    val stored by remember(active) { container.sttModels.choice(active) }.collectAsState(null)
    val added by container.sttModels.added.collectAsState()
    var pulled by remember { mutableStateOf(false) }
    LaunchedEffect(active) { container.sttModels.load(active) }
    SttContent(
        SttUi(if (state.profile == (active ?: "personal")) state else SttModelsState(loading = true), SttModelLogic.effective(true, stored, saved.enabled, f.voiceTranscribe), saved.enabled,
            // One way to add an address: on the server, for all devices. This phone's own stays for whoever has one, and for a server without it.
            custom = saved.enabled || !f.voiceTranscribe, canAdd = f.voiceTranscribe,
            profile = profiles.current?.name?.takeIf { profiles.available == true && profiles.profiles.count { p -> !p.archived } > 1 },
            added = added?.name, addedProblem = added?.problem, refreshing = pulled),
        SttActions(onPick = { container.scope.launch { container.sttModels.choose(active, it) } }, onAdd = onAdd, onAddedSeen = { container.sttModels.added.value = null },
            onRetry = { container.scope.launch { container.sttModels.load(active) } },
            onRefresh = { pulled = true; container.scope.launch { try { container.sttModels.load(active, refresh = true) } finally { pulled = false } } }, onBack = onBack),
        form,
    )
}

@Composable
fun TtsScreen(container: AppContainer, onBack: () -> Unit) {
    val s = container.settings
    val own by s.tts.collectAsState(null)
    val saved = own ?: return
    Column(Modifier.fillMaxSize()) {
        AppHeader("Text to speech", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            EndpointPart(container, SpeechKind.ToSpeech, EndpointDraft(saved.address, saved.apiKey, saved.model, saved.voice)) { d ->
                s.setTts(d?.let { TtsConfig(it.address, it.model, it.voice.orEmpty(), it.key) } ?: TtsConfig())
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}
