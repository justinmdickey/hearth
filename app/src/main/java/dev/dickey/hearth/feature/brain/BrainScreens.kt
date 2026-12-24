package dev.dickey.hearth.feature.brain

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.model.Automation
import dev.dickey.hearth.model.Fact
import dev.dickey.hearth.model.Note
import dev.dickey.hearth.model.Skill
import dev.dickey.hearth.model.Tell
import dev.dickey.hearth.ui.components.ActionRow
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.ChoiceRow
import dev.dickey.hearth.ui.components.ConfirmDialog
import dev.dickey.hearth.ui.components.EditDialog
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.GroupLabel
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.GroupSwitchRow
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.HeaderAction
import dev.dickey.hearth.ui.components.InfoRow
import dev.dickey.hearth.ui.components.OpenRow
import dev.dickey.hearth.ui.components.PickerDialog
import dev.dickey.hearth.ui.components.SearchBox
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.feature.shell.ListNow
import dev.dickey.hearth.feature.shell.NoRows
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.components.TextRow
import dev.dickey.hearth.ui.components.ToggleRow
import dev.dickey.hearth.ui.components.buttonLine
import dev.dickey.hearth.ui.components.groupRow
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The room over and under the rows of a page that is one group. */
private val LIST = androidx.compose.foundation.layout.PaddingValues(top = 12.dp, bottom = 24.dp)

// ---------------- Brain hub ----------------

@Composable
fun BrainContent(memory: Int?, knowledge: Int?, skills: Int?, onBack: () -> Unit, onOpen: (String) -> Unit, failed: Boolean = false, onRetry: () -> Unit = {}) {
    Column(Modifier.fillMaxSize()) {
        AppHeader("Brain", onBack = onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsSection(null) {
                OpenRow("Memory", memory?.toString().orEmpty()) { onOpen("memory") }
                OpenRow("Knowledge", knowledge?.toString().orEmpty()) { onOpen("knowledge") }
                OpenRow("Skills", skills?.toString().orEmpty()) { onOpen("skills") }
            }
            if (failed) NoRows(ListNow.Failed, "", "Couldn\u2019t load the Brain", onRetry)
        }
    }
}

object BrainTime {
    /** "5 min ago" from an ISO time; the raw text when it can't be read. */
    fun ago(iso: String, now: java.time.Instant = java.time.Instant.now()): String {
        val t = try { java.time.OffsetDateTime.parse(iso).toInstant() } catch (_: Exception) { try { java.time.Instant.parse(iso) } catch (_: Exception) { return iso } }
        val m = java.time.Duration.between(t, now).toMinutes().coerceAtLeast(0)
        return when { m < 1 -> "now"; m < 60 -> "$m min ago"; m < 60 * 24 -> "${m / 60} h ago"; else -> "${m / (60 * 24)} d ago" }
    }
}

/** A one-line problem from the server, pinned to the bottom; tap to dismiss. */
@Composable
fun ErrorLine(message: String?, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    if (message == null) return
    val c = Hearth.colors
    Text(message, style = HearthType.body, color = c.error, modifier = modifier.fillMaxWidth().background(c.raised).clickable(onClick = onDismiss).padding(16.dp))
}

/** Where the list of one kind stands. */
@Composable
private fun listed(r: dev.dickey.hearth.data.BrainRepository<*>): ListNow {
    val loaded by r.loaded.collectAsState(); val problem by r.problem.collectAsState()
    return ListNow.of(loaded, problem)
}

/** The line at the bottom, unless the page itself already says that the list could not be loaded. */
@Composable
private fun BoxScope.Said(r: dev.dickey.hearth.data.BrainRepository<*>) {
    val err by r.error.collectAsState(); val problem by r.problem.collectAsState()
    ErrorLine(err.takeIf { it != problem }, r::dismissError, Modifier.align(Alignment.BottomCenter))
}

@Composable
fun BrainScreen(c: AppContainer, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val m by c.memory.items.collectAsState(); val s by c.skills.items.collectAsState(); val k by c.knowledge.items.collectAsState()
    val scope = rememberCoroutineScope()
    val mn = listed(c.memory); val sn = listed(c.skills); val kn = listed(c.knowledge)
    LaunchedEffect(Unit) { c.refreshBrain() }
    // A number is only written once it is known.
    BrainContent(m.size.takeIf { mn == ListNow.Ready }, k.size.takeIf { kn == ListNow.Ready }, s.size.takeIf { sn == ListNow.Ready }, onBack, onOpen,
        failed = ListNow.Failed in listOf(mn, sn, kn), onRetry = { scope.launch { c.refreshBrain() } })
}

// ---------------- Memory ----------------

object MemoryLogic {
    /** Memories grouped by type (preference, person, project, fact, reference, then any other). */
    fun grouped(facts: List<Fact>, query: String): List<Pair<String, List<Fact>>> {
        val q = query.trim()
        val f = if (q.isEmpty()) facts else facts.filter { it.text.contains(q, ignoreCase = true) }
        val order = listOf("preference", "person", "project", "fact", "reference")
        return f.groupBy { it.group.ifBlank { "fact" } }.toList().sortedBy { (g, _) -> order.indexOf(g).let { if (it < 0) 99 else it } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryContent(facts: List<Fact>, onBack: () -> Unit, onAdd: (String) -> Unit, onEdit: (Fact, String) -> Unit, onForget: (Fact) -> Unit, onUndo: (Fact) -> Unit, startSearching: Boolean = false, listed: ListNow = ListNow.Ready, onRetry: () -> Unit = {}) {
    val c = Hearth.colors
    var searching by remember { mutableStateOf(startSearching) }
    var query by remember { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Fact?>(null) }
    var forgot by remember { mutableStateOf<Fact?>(null) }
    LaunchedEffect(forgot) { if (forgot != null) { delay(4000); forgot = null } }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Memory", onBack = onBack, actions = listOf(
            HeaderAction(HIcons.Search, "Search", if (searching) c.accentText else null) { searching = !searching; if (!searching) query = "" },
            HeaderAction(HIcons.Plus, "Add") { adding = true },
        ))
        if (searching) SearchBox(query, { query = it }, "Search", Modifier.padding(horizontal = GROUP_SIDE, vertical = 4.dp))
        Box(Modifier.weight(1f)) {
            val groups = MemoryLogic.grouped(facts, query)
            if (facts.isEmpty()) NoRows(listed, "Nothing remembered yet", "Couldn\u2019t load the memory", onRetry)
            else if (groups.isEmpty()) StateBlock("No results")
            else LazyColumn(Modifier.fillMaxSize(), contentPadding = LIST) {
                groups.forEach { (g, list) ->
                    item(key = "h:$g") { GroupLabel(g) }
                    itemsIndexed(list, key = { _, it -> it.id }) { i, f ->
                        val st = rememberSwipeToDismissBoxState()
                        LaunchedEffect(st.currentValue) { if (st.currentValue != SwipeToDismissBoxValue.Settled) { onForget(f); forgot = f } }
                        SwipeToDismissBox(st, modifier = Modifier.groupRow(i, list.size), backgroundContent = { Box(Modifier.fillMaxSize().background(c.track)) }) {
                            GroupRow(f.text, Modifier.background(c.surface), titleLines = 4, onClick = { editing = f })
                        }
                    }
                }
            }
            forgot?.let { f ->
                Row(Modifier.align(Alignment.BottomCenter).padding(12.dp).fillMaxWidth().background(c.raised, androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).buttonLine(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Forgot", style = HearthType.body, color = c.text, modifier = Modifier.weight(1f))
                    TextAction("Undo", { onUndo(f); forgot = null })
                }
            }
        }
    }
    if (adding) EditDialog("Remember", "", { if (it.isNotBlank()) onAdd(it) }, { adding = false }, singleLine = false)
    editing?.let { f -> EditDialog("Memory", f.text, { if (it.isNotBlank()) onEdit(f, it) }, { editing = null }, removeStep = { back -> dev.dickey.hearth.feature.shell.AskSheet(dev.dickey.hearth.ui.components.Asks.memory(f.text), { editing = null; onForget(f) }, back) }, singleLine = false) }
}

@Composable
fun MemoryScreen(c: AppContainer, onBack: () -> Unit) {
    val facts by c.memory.items.collectAsState(); val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { c.memory.refresh() }
    Box(Modifier.fillMaxSize()) {
        MemoryContent(facts, onBack,
            onAdd = { t -> scope.launch { c.memory.create(Fact("", t)) } },
            onEdit = { f, t -> scope.launch { c.memory.upsert(f.copy(text = t, description = "")) } },
            onForget = { f -> scope.launch { c.memory.remove(f.id) } },
            onUndo = { f -> scope.launch { c.memory.upsert(f) } }, listed = listed(c.memory), onRetry = { scope.launch { c.memory.refresh() } })
        Said(c.memory)
    }
}

// ---------------- Skills ----------------

@Composable
fun SkillsContent(skills: List<Skill>, onBack: () -> Unit, onAdd: (String) -> Unit, onSave: (Skill) -> Unit, onRemove: (Skill) -> Unit, openId: String? = null, listed: ListNow = ListNow.Ready, onRetry: () -> Unit = {}) {
    val c = Hearth.colors
    var adding by remember { mutableStateOf(false) }
    var editId by remember { mutableStateOf(openId) }
    val editing = skills.firstOrNull { it.id == editId }
    if (editing != null) { SkillEditor(editing, { editId = null }, onSave, onRemove); return }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Skills", onBack = onBack, actions = listOf(HeaderAction(HIcons.Plus, "Add") { adding = true }))
        if (skills.isEmpty()) NoRows(listed, "No skills yet", "Couldn\u2019t load the skills", onRetry)
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = LIST) {
            itemsIndexed(skills, key = { _, it -> it.id }) { i, s ->
                GroupSwitchRow(s.name, s.enabled, { onSave(s.copy(enabled = it)) }, Modifier.groupRow(i, skills.size), second = s.description.ifBlank { null }, onOpen = { editId = s.id }, secondLines = 2, titleColor = if (s.enabled) null else c.textMuted)
            }
        }
    }
    if (adding) EditDialog("Name", "", { if (it.isNotBlank()) onAdd(it) }, { adding = false })
}

@Composable
private fun SkillEditor(s: Skill, onBack: () -> Unit, onSave: (Skill) -> Unit, onRemove: (Skill) -> Unit) {
    var dlg by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        AppHeader(s.name, onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SettingsSection(null) {
                TextRow("Name", s.name) { dlg = "name" }
                TextRow("Does", s.description.ifBlank { "Not set" }) { dlg = "desc" }
                TextRow("Text", if (s.body.isBlank()) "Not set" else "Set") { dlg = "body" }
            }
            SettingsSection(null) { ActionRow("Remove", { confirm = true }, destructive = true) }
        }
    }
    when (dlg) {
        "name" -> EditDialog("Name", s.name, { if (it.isNotBlank()) onSave(s.copy(name = it)) }, { dlg = "" })
        "desc" -> EditDialog("Does", s.description, { onSave(s.copy(description = it)) }, { dlg = "" })
        "body" -> EditDialog("Text", s.body, { onSave(s.copy(body = it)) }, { dlg = "" }, singleLine = false)
    }
    if (confirm) ConfirmDialog("Remove ${s.name}?", "The skill is deleted.", "Remove", { onRemove(s); onBack() }, { confirm = false })
}

@Composable
fun SkillsScreen(c: AppContainer, onBack: () -> Unit) {
    val list by c.skills.items.collectAsState(); val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { c.skills.refresh() }
    Box(Modifier.fillMaxSize()) {
        SkillsContent(list, onBack, { n -> scope.launch { c.skills.create(Skill("", n)) } }, { scope.launch { c.skills.upsert(it) } }, { scope.launch { c.skills.remove(it.id) } }, listed = listed(c.skills), onRetry = { scope.launch { c.skills.refresh() } })
        Said(c.skills)
    }
}

// ---------------- Automations ----------------

@Composable
fun AutomationsContent(items: List<Automation>, onBack: () -> Unit, onAdd: (String) -> Unit, onSave: (Automation) -> Unit, onRemove: (Automation) -> Unit, openId: String? = null, listed: ListNow = ListNow.Ready, onRetry: () -> Unit = {}) {
    val c = Hearth.colors
    var adding by remember { mutableStateOf(false) }
    var editId by remember { mutableStateOf(openId) }
    val editing = items.firstOrNull { it.id == editId }
    if (editing != null) { AutomationEditor(editing, { editId = null }, onSave, onRemove); return }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Automations", onBack = onBack, actions = listOf(HeaderAction(HIcons.Plus, "Add") { adding = true }))
        if (items.isEmpty()) NoRows(listed, "No automations yet", "Couldn\u2019t load the automations", onRetry)
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = LIST) {
            itemsIndexed(items, key = { _, it -> it.id }) { i, a ->
                val row = Modifier.groupRow(i, items.size)
                if (a.done) GroupRow(a.name, row, second = a.whenText, titleColor = c.textMuted, onClick = { editId = a.id })
                else GroupSwitchRow(a.name, a.enabled, { onSave(a.copy(enabled = it)) }, row, second = if (a.failed) "Failed · ${a.whenText.substringAfter("· ", a.whenText)}" else a.whenText, onOpen = { editId = a.id },
                    secondLines = 2, titleColor = if (a.enabled) null else c.textMuted, secondColor = if (a.failed) c.error else null)
            }
        }
    }
    if (adding) EditDialog("Name", "", { if (it.isNotBlank()) onAdd(it) }, { adding = false })
}

@Composable
private fun AutomationEditor(a: Automation, onBack: () -> Unit, onSave: (Automation) -> Unit, onRemove: (Automation) -> Unit, onRun: (() -> Unit)? = null, onOpenChat: ((String) -> Unit)? = null, note: String? = null) {
    var dlg by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        AppHeader(a.name, onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SettingsSection(null) {
                if (!a.done) ToggleRow("On", a.enabled, { onSave(a.copy(enabled = it)) })
                TextRow("Name", a.name) { dlg = "name" }
                // Once: the server says when, and there are no days to choose.
                if (a.once) InfoRow("When", a.whenText) else TextRow("When", Schedule.parse(a.schedule)?.describe() ?: a.whenText.ifBlank { "Not set" }) { dlg = "when" }
                if (!a.remind) ChoiceRow("Tell me", a.tell.label) { dlg = "tell" }
            }
            SettingsSection(null) { TextRow(if (a.remind) "Says" else "What", a.prompt.lineSequence().firstOrNull { it.isNotBlank() }?.take(60) ?: "Not set") { dlg = "what" } }
            if (onRun != null || onOpenChat != null) SettingsSection(null) {
                if (onRun != null) ActionRow("Run now", onRun, second = note)
                if (onOpenChat != null) ActionRow("Open chat", { a.chatId?.let(onOpenChat) }, second = if (a.chatId == null) "It has no chat until its first run" else null)
            }
            SettingsSection(null) { ActionRow("Remove", { confirm = true }, destructive = true) }
        }
    }
    when (dlg) {
        "name" -> EditDialog("Name", a.name, { if (it.isNotBlank()) onSave(a.copy(name = it)) }, { dlg = "" })
        "when" -> SchedulePicker(Schedule.parse(a.schedule) ?: Schedule.DEFAULT, { onSave(a.copy(schedule = it.toCron())) }) { dlg = "" }
        "what" -> EditDialog(if (a.remind) "Says" else "What", a.prompt, { onSave(a.copy(prompt = it)) }, { dlg = "" }, singleLine = false)
        "tell" -> PickerDialog("Tell me", Tell.entries.map { it to it.label }, a.tell, { onSave(a.copy(tell = it)) }) { dlg = "" }
    }
    if (confirm) ConfirmDialog("Remove ${a.name}?", "The automation is deleted.", "Remove", { onRemove(a); onBack() }, { confirm = false })
}

/** Day and time, no cron: presets, seven equal day circles in one row, and a centred time dial. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SchedulePicker(initial: Schedule, onSave: (Schedule) -> Unit, onDismiss: () -> Unit) {
    val c = Hearth.colors
    var days by remember { mutableStateOf(initial.days) }
    val time = androidx.compose.material3.rememberTimePickerState(initial.hour, initial.minute, is24Hour = false)
    androidx.compose.ui.window.Dialog(onDismiss, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.padding(horizontal = 16.dp).widthIn(max = 420.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).background(c.raised)) {
            SchedulePickerContent(days, { days = it }, time, onCancel = onDismiss, onSave = { onSave(Schedule(days, time.hour, time.minute)); onDismiss() })
        }
    }
}

/** The dialog body, split out so it can be screenshotted. Everything sits on one 24 dp padding grid. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SchedulePickerContent(days: Set<Int>, onDays: (Set<Int>) -> Unit, time: androidx.compose.material3.TimePickerState, onCancel: () -> Unit, onSave: () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("When", style = HearthType.sectionTitle, color = c.text)
        // Presets: a small two-part segmented control.
        Row(Modifier.fillMaxWidth().height(48.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp)).background(c.block).padding(3.dp)) {
            listOf("Every day" to (1..7).toSet(), "Weekdays" to Schedule.WEEKDAYS).forEach { (l, d) ->
                val on = days == d
                Box(Modifier.weight(1f).fillMaxHeight().clip(androidx.compose.foundation.shape.RoundedCornerShape(21.dp)).background(if (on) c.accentMuted else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable(role = androidx.compose.ui.semantics.Role.RadioButton) { onDays(d) }, contentAlignment = Alignment.Center) {
                    Text(l, style = HearthType.label, color = if (on) c.accentText else c.textSecondary)
                }
            }
        }
        // Seven equal circles, always one row: single letters, spread evenly.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Schedule.NAMES.forEachIndexed { i, n ->
                val on = (i + 1) in days
                // Seven of them side by side: as wide as the dialog lets them be, and 48 dp tall under the finger.
                Box(Modifier.weight(1f).height(48.dp).semantics { contentDescription = n; selected = on }
                    .clickable(role = androidx.compose.ui.semantics.Role.Checkbox) { onDays(if ((i + 1) in days) days - (i + 1) else days + (i + 1)) }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(36.dp).clip(androidx.compose.foundation.shape.CircleShape).background(if (on) c.accentMuted else c.block), contentAlignment = Alignment.Center) {
                        Text(n.take(1), style = HearthType.label, color = if (on) c.accentText else c.textSecondary)
                    }
                }
            }
        }
        // The time dial, centred; scaled down (never up) when the dialog is narrower than its natural 328 dp.
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            val natural = 328.dp
            val k = minOf(1f, maxWidth.value / natural.value)
            Box(Modifier.layout { m, cs ->
                val p = m.measure(androidx.compose.ui.unit.Constraints(minWidth = natural.roundToPx(), maxWidth = natural.roundToPx()))
                layout((p.width * k).toInt(), (p.height * k).toInt()) { p.placeWithLayer(-((p.width - p.width * k) / 2).toInt(), 0) { scaleX = k; scaleY = k; transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f) } }
            }, contentAlignment = Alignment.TopCenter) {
                androidx.compose.material3.TimePicker(time, colors = androidx.compose.material3.TimePickerDefaults.colors(
                    clockDialColor = c.surface, selectorColor = c.accent,
                    timeSelectorSelectedContainerColor = c.accentMuted, timeSelectorSelectedContentColor = c.accentText,
                    periodSelectorSelectedContainerColor = c.accentMuted, periodSelectorSelectedContentColor = c.accentText))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextAction("Cancel", onCancel, color = c.textSecondary)
            TextAction("Save", { if (days.isNotEmpty()) onSave() }, enabled = days.isNotEmpty())
        }
    }
}

/** One automation's page: On, Name, When, Tell me, What, Run now, Open chat, Remove. */
@Composable
fun AutomationPage(c: AppContainer, id: String, onBack: () -> Unit, onOpenChat: (String) -> Unit) {
    val list by c.automations.items.collectAsState(); val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { c.automations.refresh() }
    val a = list.firstOrNull { it.id == id }
    Box(Modifier.fillMaxSize()) {
        if (a == null) { Column(Modifier.fillMaxSize()) { AppHeader("Automation", onBack = onBack); NoRows(listed(c.automations), "Not found", "Couldn\u2019t load the automation") { scope.launch { c.automations.refresh() } } } }
        else AutomationEditor(a, onBack, { scope.launch { c.automations.upsert(it) } }, { scope.launch { c.automations.remove(it.id) } },
            onRun = { scope.launch { note = "Running"; note = try { c.brainApi.runAutomation(a.id); c.automations.refresh(); "Started" } catch (e: dev.dickey.hearth.net.BrainException) { e.message } } },
            onOpenChat = onOpenChat, note = note)
        Said(c.automations)
    }
}

@Composable
fun AutomationsScreen(c: AppContainer, onBack: () -> Unit) {
    val list by c.automations.items.collectAsState(); val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { c.automations.refresh() }
    Box(Modifier.fillMaxSize()) {
        // New ones start off, every day at 8; the server needs a valid schedule and a prompt, both are edited next.
        AutomationsContent(list, onBack, { n -> scope.launch { c.automations.create(Automation("", n, schedule = "0 8 * * *", prompt = n, enabled = false)) } }, { scope.launch { c.automations.upsert(it) } }, { scope.launch { c.automations.remove(it.id) } }, listed = listed(c.automations), onRetry = { scope.launch { c.automations.refresh() } })
        Said(c.automations)
    }
}

// ---------------- Knowledge ----------------

@Composable
fun KnowledgeContent(items: List<Note>, onBack: () -> Unit, onAdd: (String) -> Unit, onSave: (Note) -> Unit, onRemove: (Note) -> Unit, openId: String? = null, listed: ListNow = ListNow.Ready, onRetry: () -> Unit = {}) {
    var adding by remember { mutableStateOf(false) }
    var editId by remember { mutableStateOf(openId) }
    val editing = items.firstOrNull { it.id == editId }
    if (editing != null) { NoteEditor(editing, { editId = null }, onSave, onRemove); return }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Knowledge", onBack = onBack, actions = listOf(HeaderAction(HIcons.Plus, "Add") { adding = true }))
        if (items.isEmpty()) NoRows(listed, "No notes yet", "Couldn\u2019t load the notes", onRetry)
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = LIST) {
            itemsIndexed(items, key = { _, it -> it.id }) { i, n -> GroupRow(n.name, Modifier.groupRow(i, items.size), second = n.description.ifBlank { null }, onClick = { editId = n.id }) }
        }
    }
    if (adding) EditDialog("Name", "", { if (it.isNotBlank()) onAdd(it) }, { adding = false })
}

@Composable
private fun NoteEditor(n: Note, onBack: () -> Unit, onSave: (Note) -> Unit, onRemove: (Note) -> Unit) {
    var dlg by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        AppHeader(n.name, onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SettingsSection(null) {
                TextRow("Name", n.name) { dlg = "name" }
                TextRow("About", n.description.ifBlank { "Not set" }) { dlg = "desc" }
                TextRow("Text", if (n.body.isBlank()) "Not set" else "Set") { dlg = "body" }
            }
            SettingsSection(null) { ActionRow("Remove", { confirm = true }, destructive = true) }
        }
    }
    when (dlg) {
        "name" -> EditDialog("Name", n.name, { if (it.isNotBlank()) onSave(n.copy(name = it)) }, { dlg = "" })
        "desc" -> EditDialog("About", n.description, { onSave(n.copy(description = it)) }, { dlg = "" })
        "body" -> EditDialog("Text", n.body, { onSave(n.copy(body = it)) }, { dlg = "" }, singleLine = false)
    }
    if (confirm) ConfirmDialog("Remove ${n.name}?", "The note is deleted.", "Remove", { onRemove(n); onBack() }, { confirm = false })
}

@Composable
fun KnowledgeScreen(c: AppContainer, onBack: () -> Unit) {
    val list by c.knowledge.items.collectAsState(); val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { c.knowledge.refresh() }
    Box(Modifier.fillMaxSize()) {
        KnowledgeContent(list, onBack, { n -> scope.launch { c.knowledge.create(Note("", n)) } }, { scope.launch { c.knowledge.upsert(it) } }, { scope.launch { c.knowledge.remove(it.id) } }, listed = listed(c.knowledge), onRetry = { scope.launch { c.knowledge.refresh() } })
        Said(c.knowledge)
    }
}
