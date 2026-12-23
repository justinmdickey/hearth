package dev.dickey.hearth.feature.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.model.ProjectDraft
import dev.dickey.hearth.model.RepoItem
import dev.dickey.hearth.model.RepoSource
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.HSwitch
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import java.time.LocalDate

/** "New project": the two ways in, and the way back to archived ones. */
@Composable
fun NewProjectContent(onRepo: () -> Unit, onIdea: () -> Unit, onArchived: () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Text("New project", style = HearthType.title, color = c.text, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        Choice(HIcons.Download, "Add a repo", "One you already have on GitHub or Forgejo", onRepo)
        Choice(HIcons.Chat, "Start from an idea", "Talk it through first; make the project when it\u2019s real", onIdea)
        Box(Modifier.padding(horizontal = 12.dp)) { TextAction("Archived projects", onArchived, color = c.textSecondary) }
    }
}

@Composable
private fun Choice(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, second: String, onClick: () -> Unit) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(c.surface), contentAlignment = Alignment.Center) { HIcon(icon, null, c.textSecondary, size = 22.dp) }
        Column(Modifier.weight(1f)) {
            Text(title, style = HearthType.rowTitle, color = c.text)
            Text(second, style = HearthType.body, color = c.textSecondary)
        }
        HIcon(HIcons.Chevron, null, c.textMuted, size = 18.dp)
    }
}

/**
 * "Add a repo". [picked] null = the search list; set = the confirmation with what will happen.
 * [problem] is a failed search, [addProblem] a failed add; both keep what was typed and picked.
 */
data class AddRepoUi(
    val query: String = "", val loading: Boolean = false, val sources: List<RepoSource> = emptyList(), val repos: List<RepoItem> = emptyList(), val searched: Boolean = false,
    val problem: String? = null, val picked: RepoItem? = null, val name: String = "", val adding: Boolean = false, val addProblem: String? = null,
    val profileName: String = "", val today: LocalDate = LocalDate.now(),
)

class AddRepoActions(
    val onQuery: (String) -> Unit = {}, val onRetry: () -> Unit = {}, val onPick: (RepoItem) -> Unit = {}, val onUnpick: () -> Unit = {}, val onName: (String) -> Unit = {},
    val onAdd: () -> Unit = {}, val onCancel: () -> Unit = {}, val onOpenProject: (String) -> Unit = {},
)

@Composable
fun AddRepoContent(ui: AddRepoUi, a: AddRepoActions) {
    val c = Hearth.colors
    val picked = ui.picked
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Text(if (picked == null) "Add a repo" else "Add ${picked.name}?", style = HearthType.title, color = c.text, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (picked == null) {
            SheetField(ui.query, a.onQuery, "Search your repos", icon = true)
            Text(ui.sources.filter { it.status == "ok" }.joinToString(" and ") { it.name }.ifEmpty { "GitHub and Forgejo" }, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp))
            ProjectLogic.sourceNotes(ui.sources).forEach { Text(it, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp)) }
            Column(Modifier.heightIn(min = 160.dp, max = 360.dp).verticalScroll(rememberScrollState())) {
                when {
                    ui.problem != null -> Notice(ui.problem, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), actions = listOf("Try again" to a.onRetry))
                    ui.loading && ui.repos.isEmpty() -> Row(Modifier.padding(horizontal = 24.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), color = c.accentText, strokeWidth = 2.dp); Text("Looking for repos", style = HearthType.body, color = c.textSecondary)
                    }
                    ui.searched && ui.repos.isEmpty() -> Text(
                        if (ui.sources.isNotEmpty() && ui.sources.none { it.status == "ok" }) "No repos to show: no login works for this profile yet." else if (ui.query.isBlank()) "No repos found" else "No repos match \u201c${ui.query.trim()}\u201d",
                        style = HearthType.body, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp))
                }
                ui.repos.forEach { r ->
                    val taken = r.projectId != null
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = { if (taken) a.onOpenProject(r.projectId!!) else a.onPick(r) }).padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(r.name, style = HearthType.rowTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (taken) "Already a project here · open it" else ProjectLogic.repoLine(r, ui.today), style = HearthType.caption, color = c.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        HIcon(HIcons.Chevron, null, c.textMuted, size = 18.dp)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.End) { TextAction("Cancel", a.onCancel, color = c.textSecondary) }
        } else {
            Text(ProjectLogic.repoLine(picked, ui.today), style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp))
            Spacer(Modifier.height(12.dp))
            Text("NAME", style = HearthType.settingsLabel, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
            SheetField(ui.name, a.onName, "Project name")
            Found("Downloads its own copy into " + ui.profileName + " / " + ProjectLogic.slug(ui.name.ifBlank { picked.name }).ifEmpty { picked.name })
            Found("If it has an AGENTS.md, Claude and the local models follow it")
            Found("The copy on ${ProjectLogic.sourceName(picked.source)} is not touched until you ship")
            if (ui.addProblem != null) Notice(ui.addProblem, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), actions = if (ui.adding) emptyList() else listOf("Try again" to a.onAdd))
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PlainButton("Back", a.onUnpick, Modifier.weight(1f), enabled = !ui.adding)
                PlainButton(if (ui.adding) "Adding" else "Add project", a.onAdd, Modifier.weight(1f), enabled = ProjectLogic.nameProblem(ui.name) == null, busy = ui.adding)
            }
        }
    }
}

@Composable
private fun Found(text: String) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        HIcon(HIcons.Check, null, c.textSecondary, size = 18.dp)
        Text(text, style = HearthType.body, color = c.textSecondary, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun SheetField(value: String, onChange: (String) -> Unit, hint: String, icon: Boolean = false) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(c.surface).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (icon) HIcon(HIcons.Search, null, c.textMuted, size = 18.dp)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) Text(hint, style = HearthType.rowTitle, color = c.textMuted)
            BasicTextField(value, onChange, singleLine = true, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText), modifier = Modifier.fillMaxWidth().semantics { contentDescription = hint })
        }
    }
}

/** "Make this a project" from a chat. [draft] null while the server reads the chat (up to half a minute). */
data class MakeProjectUi(
    val drafting: Boolean = true, val draft: ProjectDraft? = null, val draftProblem: String? = null, val name: String = "", val agentsMd: String = "",
    val createRepo: Boolean = false, val creating: Boolean = false, val problem: String? = null, val copyFiles: Boolean = false,
)

class MakeProjectActions(val onName: (String) -> Unit = {}, val onRepo: (Boolean) -> Unit = {}, val onFiles: (Boolean) -> Unit = {}, val onCreate: () -> Unit = {}, val onCancel: () -> Unit = {}, val onRetryDraft: () -> Unit = {})

@Composable
fun MakeProjectContent(ui: MakeProjectUi, a: MakeProjectActions) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        Text("Make this a project", style = HearthType.title, color = c.text, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        if (ui.drafting) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 20.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp), color = c.accentText, strokeWidth = 2.dp)
                Column { Text("Reading the chat", style = HearthType.rowTitle, color = c.text); Text("Drafting a name and a first AGENTS.md. This can take half a minute.", style = HearthType.body, color = c.textSecondary) }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.End) { TextAction("Cancel", a.onCancel, color = c.textSecondary) }
            return@Column
        }
        if (ui.draftProblem != null) Notice("Couldn't draft from the chat: ${ui.draftProblem} You can still create it and write AGENTS.md yourself.", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), tone = Tone.Quiet, actions = listOf("Try the draft again" to a.onRetryDraft))
        Text("NAME", style = HearthType.settingsLabel, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
        SheetField(ui.name, a.onName, "Project name")
        ProjectLogic.nameProblem(ui.name)?.takeIf { ui.name.isNotEmpty() }?.let { Text(it, style = HearthType.caption, color = c.error, modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp)) }
        val label = ui.draft?.let { ProjectLogic.folderPreview(it.folderLabel, it.name, ui.name) }
        if (!label.isNullOrBlank()) Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Folder it will make", style = HearthType.body, color = c.textSecondary, modifier = Modifier.weight(1f))
            Text(label, style = HearthType.code, color = c.text, modifier = Modifier.weight(1f, fill = false))
        }
        Text("FIRST AGENTS.MD", style = HearthType.settingsLabel, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
        Text(ui.agentsMd.ifBlank { "Empty. Write it on the project page." }, style = HearthType.code, color = c.textSecondary, maxLines = 8, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(12.dp)).background(c.surface).padding(12.dp))
        Text(if (ui.draft?.drafted == "model") "Drafted from this chat. You can edit it on the project page." else "No model was free to read the chat, so this AGENTS.md is a blank starter. You can fill it in now or later.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp))
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Switch, onClick = { a.onRepo(!ui.createRepo) }).padding(horizontal = 24.dp, vertical = 8.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Also create a GitHub repo", style = HearthType.rowTitle, color = c.text)
                Text(if (ui.createRepo) "It will be private." else "Off: the project stays on your server.", style = HearthType.body, color = c.textSecondary)
            }
            HSwitch(ui.createRepo)
        }
        val made = ui.draft?.filesCount ?: 0
        if (made > 0) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Switch, onClick = { a.onFiles(!ui.copyFiles) }).padding(horizontal = 24.dp, vertical = 8.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Bring the ${ProjectLogic.files(made)} this chat made", style = HearthType.rowTitle, color = c.text)
                    Text(if (ui.copyFiles) "Copied into the project. The originals stay where they are." else "Off: the project starts in a new, empty folder. The files stay where they are.", style = HearthType.body, color = c.textSecondary)
                }
                HSwitch(ui.copyFiles)
            }
            val skipped = ui.draft?.filesSkipped.orEmpty()
            if (ui.copyFiles && skipped.isNotEmpty()) Text("Left out because they look like secrets: " + skipped.joinToString(", "), style = HearthType.caption, color = c.textSecondary, modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp))
            if (ui.draft?.filesComplete == false) Text("This chat also ran commands, which may have made files the server can\u2019t see. Those are not brought along.", style = HearthType.caption, color = c.textSecondary, modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp))
        }
        if (ui.problem != null) Notice(ui.problem, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PlainButton("Cancel", a.onCancel, Modifier.weight(1f), enabled = !ui.creating)
            PlainButton(if (ui.creating) "Creating" else "Create project", a.onCreate, Modifier.weight(1f), enabled = ProjectLogic.nameProblem(ui.name) == null, busy = ui.creating)
        }
    }
}
