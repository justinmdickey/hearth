package dev.dickey.hearth.feature.projects

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.feature.shell.SheetItem
import dev.dickey.hearth.feature.shell.whenLabel
import dev.dickey.hearth.model.GitInfo
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.model.ProjectState
import dev.dickey.hearth.ui.components.ActionRow
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.ConfirmDialog
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.HeaderAction
import dev.dickey.hearth.ui.components.LoadLine
import dev.dickey.hearth.ui.components.RunDot
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.components.ToggleRow
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import java.time.LocalDate

/** Everything the project page draws. [project] null = not loaded (then [problem] says why, or it is still loading). */
data class ProjectPageUi(
    val project: Project?, val chats: List<ChatSummary> = emptyList(), val git: GitInfo? = null, val loading: Boolean = false, val problem: String? = null,
    /** The first lines of AGENTS.md, when read. */
    val agentsPreview: String? = null, val now: Long = System.currentTimeMillis(), val today: LocalDate = LocalDate.now(),
    /** What can be done with the changes, or the ship run that is going on or did not finish. */
    val offer: ShipOffer = ShipOffer(), val offline: Boolean = false,
    /** The title of the chat "Fix the checks" is sent to; null = no chat, so it is not offered. */
    val fixIn: String? = null,
    /** A stop was asked for and not answered yet; and one line when it did not work. */
    val stopping: Boolean = false, val shipNotice: String? = null,
    /** The project was made but its repo was not: the server's sentence. [repoBusy] while it is tried again. */
    val repoProblem: String? = null, val repoBusy: Boolean = false,
    /** The auto ship switch; null = not offered here. */
    val autoShip: AutoShipUi? = null,
)

/** [busy] while the server is asked; [notice] when it did not work. */
data class AutoShipUi(val busy: Boolean = false, val notice: String? = null)

class ProjectPageActions(
    val onBack: () -> Unit = {}, val onRetry: () -> Unit = {}, val onAgents: () -> Unit = {}, val onOpenChat: (String) -> Unit = {}, val onNewChat: () -> Unit = {},
    val onChanges: () -> Unit = {}, val onChecks: () -> Unit = {}, val onMore: () -> Unit = {}, val onRestore: () -> Unit = {}, val onArchive: () -> Unit = {}, val onRetryClone: () -> Unit = {}, val onRemove: () -> Unit = {},
    val onRetryRepo: () -> Unit = {}, val onShip: () -> Unit = {}, val onFix: () -> Unit = {}, val onOutput: (String) -> Unit = {}, val onStop: () -> Unit = {},
    /** The switch, with the release files as they are on screen. */
    val onAutoShip: (Boolean, dev.dickey.hearth.model.ReleaseFiles?) -> Unit = { _, _ -> }, val onResume: (dev.dickey.hearth.model.ReleaseFiles) -> Unit = {},
)

/** The project page: AGENTS.md, its chats, what changed, checks, where it lives. What changed goes above the chats when there is something to act on. */
@Composable
fun ProjectPage(ui: ProjectPageUi, a: ProjectPageActions) {
    val c = Hearth.colors
    val p = ui.project
    Column(Modifier.fillMaxSize()) {
        AppHeader(p?.name ?: "Project", onBack = a.onBack, actions = if (p != null) listOf(HeaderAction(HIcons.More, "Project options", onClick = a.onMore)) else emptyList())
        LoadLine(ui.loading)
        if (p == null) {
            if (ui.problem != null) StateBlock(ui.problem, action = "Try again", onAction = a.onRetry) else if (!ui.loading) StateBlock("This project is no longer here")
            return@Column
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (ui.problem != null) Notice(ui.problem, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), tone = Tone.Quiet, actions = listOf("Try again" to a.onRetry))
            if (p.archived) Notice("This project is archived. Its files are untouched, and nothing can run in it until it is restored.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), tone = Tone.Quiet, actions = listOf("Restore" to a.onRestore))
            ClonePart(p, a)
            if (ui.repoProblem != null && p.repo == null && !p.archived) Notice(ProjectLogic.repoNotMade(ui.repoProblem, ui.repoBusy), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), tone = Tone.Act,
                actions = if (ui.repoBusy) emptyList() else listOf("Try again" to a.onRetryRepo))

            ui.offer.run?.let { ShipPart(it, ui.now, ui.stopping, ui.shipNotice, a.onStop, a.onShip, a.onOutput) }

            // Until the files are on the server there is no AGENTS.md to read or write, and nothing to chat in.
            if (ProjectLogic.hasFiles(p)) SettingsSection("AGENTS.md") {
                Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Read and edit AGENTS.md", onClick = a.onAgents).padding(horizontal = 16.dp, vertical = 10.dp)) {
                    if (!ui.agentsPreview.isNullOrBlank()) Text(ui.agentsPreview, style = HearthType.code, color = c.textSecondary, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(c.surface).padding(12.dp))
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (p.agents.exists) "Read and edit" else "Write one", style = HearthType.rowTitle, color = c.text)
                            Text(if (p.agents.exists) "Claude and the local models both follow it" else "There is no AGENTS.md yet. Claude and the local models both follow it.", style = HearthType.body, color = c.textSecondary)
                        }
                        if (p.agents.exists) Text("${p.agents.lines} lines", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 8.dp))
                        HIcon(HIcons.Chevron, null, c.textMuted, size = 18.dp)
                    }
                }
            }

            val changesFirst = (p.changes?.files ?: 0) > 0 || ui.offer.run != null
            if (changesFirst) ChangesPart(p, ui, a)

            if (ProjectLogic.hasFiles(p) || ui.chats.isNotEmpty()) SettingsSection("Chats") {
                if (ui.chats.isEmpty()) Text(if (ui.loading) "Loading" else "No chats yet", style = HearthType.body, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                ui.chats.forEach { chat -> PageChatRow(chat, ui.today) { a.onOpenChat(chat.id) } }
                if (ProjectLogic.canNewChat(p)) ActionRow("New chat", a.onNewChat)
            }

            if (!changesFirst) ChangesPart(p, ui, a)

            SettingsSection("Where it lives") {
                val repo = p.repo
                if (repo != null) PageRow(ProjectLogic.sourceName(repo.source), value = repo.fullName.substringAfterLast('/') + if (repo.private) " · private" else " · public")
                else PageRow("Repo", value = "None", second = "It stays on your server")
                PageRow("Folder", value = p.folderLabel.ifBlank { p.slug })
            }
        }
    }
}

/** What changed, its checks, and what can be done with it. */
@Composable
private fun ChangesPart(p: Project, ui: ProjectPageUi, a: ProjectPageActions) {
    val c = Hearth.colors
    // Nothing to show until the files are on the server; an archived project runs no checks.
    if (ProjectLogic.hasFiles(p) || p.lastShipped != null) SettingsSection("Changes") {
        if (ProjectLogic.hasFiles(p)) PageRow(ProjectLogic.changesLine(p.changes), value = p.changes?.takeIf { it.files > 0 }?.let { "+${it.additions} −${it.deletions}" }, enabled = (p.changes?.files ?: 0) > 0, onClick = a.onChanges)
        val word = ProjectLogic.checksWord(p.checks)
        if (ProjectLogic.showsChecks(p)) Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClickLabel = "Open checks", onClick = a.onChecks).padding(horizontal = 16.dp, vertical = 8.dp).semantics(mergeDescendants = true) { contentDescription = "Checks, ${word.text}" }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Checks", style = HearthType.rowTitle, color = c.text)
                p.checks.summary?.let { Text(it, style = HearthType.body, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            }
            ToneDot(word.tone)
            Text(word.text, style = HearthType.body, color = if (word.tone == Tone.Bad) c.error else c.textSecondary)
            HIcon(HIcons.Chevron, null, c.textMuted, size = 18.dp)
        }
        if (!ui.offline) {
            if (ui.offer.ship) ActionRow("Ship", a.onShip, second = "Shows the plan first")
            if (ui.offer.setUpShipping) ActionRow("Set up shipping", a.onShip)
            if (ui.offer.fix && ui.fixIn != null) ActionRow("Fix the checks", a.onFix, second = "Sends what failed to \u201c${ui.fixIn}\u201d")
        }
        ui.offer.note?.let { Text(it, style = HearthType.body, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
        ui.autoShip?.let { AutoShipPart(p, it, ui.offline, a) }
        p.lastShipped?.let { PageRow("Last shipped", value = it.version + " · " + ProjectLogic.day(it.at, ui.today)) }
    }
}

/** The auto ship switch and, when a release file changed, what paused it and Resume. */
@Composable
private fun AutoShipPart(p: Project, auto: AutoShipUi, offline: Boolean, a: ProjectPageActions) {
    val can = !offline && !auto.busy
    ToggleRow("Auto ship", p.autoShip, { a.onAutoShip(it, p.releaseFiles) }, enabled = can, second = "Ships by itself when AGENTS.md says so and the checks pass", secondLines = 4)
    ProjectLogic.autoShipPaused(p)?.let { t -> Notice(t, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), tone = Tone.Act, actions = p.releaseFiles?.takeIf { can }?.let { f -> listOf("Resume" to { a.onResume(f) }) }.orEmpty()) }
    auto.notice?.let { Text(it, style = HearthType.body, color = Hearth.colors.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }) }
}

@Composable
private fun ClonePart(p: Project, a: ProjectPageActions) {
    val c = Hearth.colors
    val clone = p.clone ?: return
    if (clone.failed) {
        Notice("Couldn\u2019t download ${p.repo?.fullName?.substringAfterLast('/') ?: p.name}. " + (clone.message ?: "The server didn\u2019t say why.") + " Nothing else was touched.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), actions = listOf("Remove" to a.onRemove, "Try again" to a.onRetryClone))
    } else {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).semantics(mergeDescendants = true) {}) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RunDot()
                Text("Downloading " + (p.repo?.fullName?.substringAfterLast('/') ?: p.name) + (clone.percent?.let { " · $it%" } ?: "\u2026"), style = HearthType.rowTitle, color = c.text)
            }
            Spacer(Modifier.height(8.dp))
            val pct = clone.percent
            if (pct != null) androidx.compose.material3.LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth(), color = c.accent, trackColor = c.track)
            else androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = c.accent, trackColor = c.track)
            Text("You can leave this screen. It carries on, and the side menu shows how far it is.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

/** A row of the page, laid out like every settings row: the name on the left, the value and the arrow against the right edge. */
@Composable
private fun PageRow(title: String, value: String? = null, enabled: Boolean = true, second: String? = null, onClick: (() -> Unit)? = null) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).then(if (onClick != null && enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).padding(horizontal = 16.dp, vertical = 8.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = HearthType.rowTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (second != null) Text(second, style = HearthType.body, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (value != null) {
            Spacer(Modifier.width(12.dp))
            Text(value, style = HearthType.body, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.widthIn(max = 200.dp))
        }
        if (onClick != null && enabled) { Spacer(Modifier.width(4.dp)); HIcon(HIcons.Chevron, null, c.textMuted, size = 18.dp) }
    }
}

@Composable
private fun PageChatRow(chat: ChatSummary, today: LocalDate, onClick: () -> Unit) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (chat.running) RunDot()
        Text(chat.title, style = HearthType.rowTitle.copy(fontWeight = if (chat.unread) androidx.compose.ui.text.font.FontWeight.Bold else androidx.compose.ui.text.font.FontWeight.Normal), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text(if (chat.running) "Working" else whenLabel(chat.lastAt, today), style = HearthType.caption, color = if (chat.running) c.accentText else c.textMuted, maxLines = 1)
    }
}

/** Long press on a project, or the page's ⋯: rename, archive or restore. Nothing here deletes a file. */
@Composable
fun ProjectOptionsSheet(p: Project, onPage: (() -> Unit)?, onRename: () -> Unit, onArchive: () -> Unit, onRestore: () -> Unit, onDismiss: () -> Unit, onToChats: (() -> Unit)? = null) {
    HSheet(onDismiss) {
        Column(Modifier.padding(bottom = 16.dp)) {
            Text(p.name, style = HearthType.title, color = Hearth.colors.text, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (onPage != null) SheetItem(HIcons.Folder, "Open project page", onPage)
            SheetItem(HIcons.Edit, "Rename…", onRename)
            if (onToChats != null) SheetItem(HIcons.Chat, "Turn back into chats…", onToChats, enabled = p.archived || ProjectLogic.canArchive(p), small = if (p.archived || ProjectLogic.canArchive(p)) null else "Not while it is working")
            if (p.archived) SheetItem(HIcons.Retry, "Restore", onRestore)
            else if (ProjectLogic.canArchive(p)) SheetItem(HIcons.Download, "Archive", onArchive, small = "Hides it from the list. Files and chats stay.")
            else SheetItem(HIcons.Download, "Archive", {}, enabled = false, small = "Not while it is working")
        }
    }
}

/** The yes to the release files. */
@Composable
fun AutoShipDialog(ask: AutoShipAsk, onYes: (String) -> Unit, onDismiss: () -> Unit) =
    dev.dickey.hearth.ui.components.HDialog(ProjectLogic.autoShipTitle(ask), onDismiss, text = ProjectLogic.autoShipText(ask), confirm = { TextAction(if (ask.resume) "Resume" else "Turn on", { onYes(ask.files.version) }) })

/** Before a project becomes plain chats again. Nothing is deleted, so it is asked calmly. */
@Composable
fun ToChatsDialog(p: Project, onConfirm: () -> Unit, onDismiss: () -> Unit) =
    dev.dickey.hearth.ui.components.HDialog("Turn ${p.name} back into chats?", onDismiss, text = ProjectLogic.toChatsAsk(p), confirm = { TextAction("Turn back", { onDismiss(); onConfirm() }) })

/** A full-page editor for one text (AGENTS.md, instructions). Typed text is never dropped: see [DocEditor]. Back leaves at once; the text is there next time. */
@Composable
fun DocEditorPage(
    title: String, caption: String, s: DocState, onEdit: (String) -> Unit, onSave: () -> Unit, onBack: () -> Unit, onRetry: () -> Unit,
    onKeepMine: () -> Unit, onUseTheirs: () -> Unit, onDiscard: () -> Unit, placeholder: String = "", mono: Boolean = true,
    asideText: () -> String? = { null }, onDeleteAside: () -> Unit = {},
    /** Offered while the text is empty: fill in a starting text (nothing is saved until Save). */
    starters: List<Pair<String, () -> Unit>> = emptyList(), starterBusy: Boolean = false, lead: String? = null,
) {
    val c = Hearth.colors
    var compare by remember { mutableStateOf(false) }
    var discarding by remember { mutableStateOf(false) }
    var aside by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            dev.dickey.hearth.ui.components.IconTap(HIcons.Back, "Back", c.text, onBack)
            Text(title, style = HearthType.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (s.saving) Text("Saving", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 4.dp))
            TextAction(if (s.savedOnce && !s.dirty && !s.saving) "Saved" else "Save", onSave, enabled = s.canSave)
        }
        LoadLine(s.loading || s.saving)
        if (s.loadFailed) { StateBlock(s.problem ?: "Couldn't load it", action = "Try again", onAction = onRetry); return@Column }
        Text(caption, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        val pad = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
        when {
            s.theirs != null -> Notice(
                (if (s.refused) "Not saved: this changed somewhere else." else "Changed somewhere else while you were editing.") + " Your text is safe here. Nothing has been overwritten.", pad, tone = Tone.Act,
                actions = listOf("Compare" to { compare = true }),
            )
            s.problem != null -> Notice(s.problem, pad, actions = listOf("Try again" to (if (s.base == null) onRetry else onSave)))
            s.kept == "mine" -> Notice("Saved your version. The other one is set aside.", pad, tone = Tone.Good, actions = listOf("See it" to { aside = asideText() }))
            s.kept == "saved" -> Notice("Kept the saved version. Yours is set aside.", pad, tone = Tone.Quiet, actions = listOf("See it" to { aside = asideText() }))
            s.restored -> Notice("Not saved yet. You typed this last time.", pad, tone = Tone.Quiet, actions = listOf("Discard" to { discarding = true }))
            lead != null -> Notice(lead, pad, tone = Tone.Quiet)
            starterBusy -> Notice("Writing a first draft from what is in the project. This can take half a minute.", pad, tone = Tone.Quiet)
            starters.isNotEmpty() && s.text.isEmpty() && !s.loading -> Notice("There is no text yet. They can work without it; they just start cold.", pad, tone = Tone.Quiet, actions = starters)
        }
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
            if (s.text.isEmpty() && !s.loading) Text(placeholder, style = if (mono) HearthType.code else HearthType.body, color = c.textMuted)
            BasicTextField(
                s.text, onEdit, enabled = !s.loading || s.text.isNotEmpty(), textStyle = (if (mono) HearthType.code else HearthType.body).copy(color = c.text), cursorBrush = SolidColor(c.accentText),
                modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp).semantics { contentDescription = title },
            )
        }
    }
    if (discarding) ConfirmDialog("Discard what you typed?", "The saved text comes back.", "Discard", onDiscard) { discarding = false }
    val theirs = s.theirs
    if (compare && theirs != null) TwoVersions(title, s.text, theirs.text, onKeepMine = { compare = false; onKeepMine() }, onKeepSaved = { compare = false; onUseTheirs() }) { compare = false }
    aside?.let { t ->
        dev.dickey.hearth.ui.components.HDialog("Set aside", { aside = null }, confirm = { TextAction("Delete this copy", { aside = null; onDeleteAside() }, color = c.error) }, dismissLabel = "Close", body = {
            Column {
                Text("This version was replaced. It stays on this phone until you delete it.", style = HearthType.caption, color = c.textMuted)
                Box(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) { androidx.compose.foundation.text.selection.SelectionContainer { Text(t.ifEmpty { "(empty)" }, style = HearthType.code, color = c.textSecondary) } }
            }
        })
    }
}

/** "Two versions": yours and the saved one, read only, and the choice. Nothing is merged. The one not kept is set aside. */
@Composable
fun TwoVersions(title: String, mine: String, saved: String, onKeepMine: () -> Unit, onKeepSaved: () -> Unit, onDismiss: () -> Unit) {
    val c = Hearth.colors
    var tab by remember { mutableStateOf(0) }
    androidx.compose.ui.window.Dialog(onDismiss, androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(c.background).padding(top = 8.dp)) {
            AppHeader("Two versions", onBack = onDismiss)
            Text(title, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                listOf("Yours", "Saved").forEachIndexed { i, l ->
                    Box(Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Tab, onClick = { tab = i }).semantics { selectedTab(tab == i) }, contentAlignment = Alignment.Center) {
                        Text(l, style = HearthType.label, color = if (tab == i) c.accentText else c.textSecondary)
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
                androidx.compose.foundation.text.selection.SelectionContainer { Text((if (tab == 0) mine else saved).ifEmpty { "(empty)" }, style = HearthType.code, color = c.text) }
            }
            Text("The one you don\u2019t keep is set aside, not deleted.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PlainButton("Keep the saved one", onKeepSaved, Modifier.weight(1f))
                PlainButton("Keep mine", onKeepMine, Modifier.weight(1f))
            }
        }
    }
}
private fun androidx.compose.ui.semantics.SemanticsPropertyReceiver.selectedTab(on: Boolean) { this[androidx.compose.ui.semantics.SemanticsProperties.Selected] = on }

/** The list of archived projects, each with Restore. */
@Composable
fun ArchivedProjectsPage(projects: List<Project>?, problem: String?, onBack: () -> Unit, onRestore: (Project) -> Unit, onOpen: (Project) -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        AppHeader("Archived projects", onBack = onBack)
        LoadLine(projects == null && problem == null)
        when {
            problem != null && projects == null -> StateBlock(problem)
            projects != null && projects.isEmpty() -> StateBlock("No archived projects")
            else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Archiving never deletes a file. Restore brings a project back to the side menu.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                projects.orEmpty().forEach { p ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = { onOpen(p) }).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FolderTile()
                        Column(Modifier.weight(1f)) {
                            Text(p.name, style = HearthType.rowTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(p.folderLabel, style = HearthType.caption, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        TextAction("Restore", { onRestore(p) })
                    }
                }
            }
        }
    }
}
