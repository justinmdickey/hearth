package dev.dickey.hearth.feature.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.dickey.hearth.model.ChangedFile
import dev.dickey.hearth.model.CheckStatus
import dev.dickey.hearth.model.FileDiff
import dev.dickey.hearth.model.ProjectChanges
import dev.dickey.hearth.model.ProjectChecks
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.LoadLine
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.block
import dev.dickey.hearth.ui.components.groupPart
import dev.dickey.hearth.ui.components.groupRow
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** A header with a second line under the title. */
@Composable
fun TwoLineHeader(title: String, subtitle: String?, onBack: () -> Unit, mono: Boolean = false) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconTap(HIcons.Back, "Back", c.text, onBack)
        Column(Modifier.weight(1f).padding(end = 16.dp).semantics(mergeDescendants = true) { heading() }) {
            Text(title, style = if (mono) HearthType.title.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace) else HearthType.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) Text(subtitle, style = HearthType.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** "The files changed while you were reading" with Reload. Nothing reloads by itself, so the text never jumps under the thumb. */
@Composable
private fun ChangedBanner(working: Boolean, onReload: () -> Unit) = Notice("The files changed while you were reading" + if (working) ". Hearth is still working in this project." else ".", Modifier.padding(horizontal = 16.dp, vertical = 6.dp), tone = Tone.Act, actions = listOf("Reload" to onReload))

data class ChangesListUi(
    val project: String, val shown: ProjectChanges? = null, val loading: Boolean = false, val problem: String? = null,
    /** A newer set of changes exists than the one shown. */
    val moved: Boolean = false, val working: Boolean = false, val source: String? = null,
)

@Composable
fun ChangesListScreen(ui: ChangesListUi, onBack: () -> Unit, onFile: (ChangedFile) -> Unit, onReload: () -> Unit) {
    val c = Hearth.colors
    val ch = ui.shown
    Column(Modifier.fillMaxSize()) {
        TwoLineHeader("Changes", ch?.takeIf { it.isRepo }?.let { ChangesLogic.listSubtitle(ui.project, it.totals) } ?: ui.project, onBack)
        LoadLine(ui.loading)
        when {
            ch == null && ui.problem != null -> StateBlock("Couldn\u2019t load the changes\n" + ui.problem, action = "Try again", onAction = onReload)
            ch == null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { repeat(3) { Box(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(12.dp)).background(c.surface)) } }
            !ch.isRepo -> StateBlock("This project\u2019s folder keeps no history, so Hearth can\u2019t show what changed or ship it.")
            ch.files.isEmpty() -> StateBlock("No changes")
            else -> {
                val files = ChangesLogic.order(ch.files)
                LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 8.dp, bottom = 16.dp)) {
                    if (ui.moved) item { ChangedBanner(ui.working, onReload) }
                    if (ui.problem != null) item { Notice("Couldn\u2019t load the changes: " + ui.problem, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), tone = Tone.Quiet, actions = listOf("Try again" to onReload)) }
                    items(files.size, key = { files[it].path }) { i ->
                        val f = files[i]
                        GroupRow(
                            ChangesLogic.fileName(f.path), Modifier.groupRow(i, files.size).semantics(mergeDescendants = true) { contentDescription = ChangesLogic.spokenFile(f) },
                            second = ChangesLogic.fileLine(f), secondOverflow = TextOverflow.StartEllipsis, titleLines = 1, titleStyle = HearthType.code.copy(fontSize = HearthType.rowTitle.fontSize), onClick = { onFile(f) },
                            trailing = {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ChangesLogic.tag(f)?.let { Tag(it) }
                                    Text(ChangesLogic.counts(f), style = HearthType.body, color = c.textSecondary, maxLines = 1)
                                }
                            },
                        )
                    }
                    if (ch.truncated) item { Text("Showing the first ${ChangesLogic.num(ch.files.size)} of ${ChangesLogic.num(ch.totals.files)} files.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp)) }
                    val others = ch.worktrees.filter { !it.current && it.path != "." }
                    if (others.isNotEmpty()) item {
                        Column(Modifier.padding(horizontal = 28.dp, vertical = 8.dp)) {
                            Caption("Also in this project")
                            others.forEach { Text("A second working copy · " + ChangesLogic.fileName(it.path), style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp)) }
                            Text("Its changes are not in this list, and Ship does not send them.", style = HearthType.caption, color = c.textMuted)
                        }
                    }
                    ChangesLogic.footer(ch.base, ch.at, ui.source)?.let { item { Text(it, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 28.dp, vertical = 12.dp)) } }
                }
            }
        }
    }
}

data class ChangeFileUi(
    val file: ChangedFile?, val diff: FileDiff? = null, val loading: Boolean = false, val problem: String? = null,
    val moved: Boolean = false, val working: Boolean = false,
    /** Where this file is in the list ("3 of 5") and its neighbours' names. */
    val index: Int = 0, val count: Int = 1, val previous: String? = null, val next: String? = null,
    /** The file is no longer among the changes. */
    val gone: Boolean = false,
)

@Composable
fun ChangeFileScreen(ui: ChangeFileUi, onBack: () -> Unit, onReload: () -> Unit, onStep: (Int) -> Unit) {
    val c = Hearth.colors
    val f = ui.file
    val d = ui.diff
    val pieces = androidx.compose.runtime.remember(d?.diff) { d?.let { ChangesLogic.pieces(it.diff) }.orEmpty() }
    var unfolded by rememberSaveable(f?.path) { mutableStateOf(false) }
    var longOpen by rememberSaveable(f?.path) { mutableStateOf(emptyList<Int>()) }
    Column(Modifier.fillMaxSize()) {
        val lines = pieces.count { it is DiffPiece.Line }
        TwoLineHeader(f?.let { ChangesLogic.fileName(it.path) } ?: "Changes", f?.let { ChangesLogic.fileSubtitle(it, if (d != null && (it.status == "added" || it.status == "untracked" || it.status == "deleted")) lines else null) }, onBack, mono = true)
        LoadLine(ui.loading)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                ui.gone || f == null -> StateBlock("This file no longer has changes.", action = "Back to the list", onAction = onBack)
                d == null && ui.problem != null -> StateBlock("Couldn\u2019t load the changes\n" + ui.problem, action = "Try again", onAction = onReload)
                d == null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { repeat(8) { Box(Modifier.fillMaxWidth(if (it % 3 == 0) 0.9f else 0.6f).height(14.dp).clip(RoundedCornerShape(4.dp)).background(c.surface)) } }
                else -> {
                    val isNew = f.status == "added" || f.status == "untracked"
                    val deleted = f.status == "deleted"
                    val changed = ChangesLogic.changedLines(pieces)
                    val folded = !unfolded && (deleted || (!isNew && changed > ChangesLogic.BIG_FILE))
                    LazyColumn(Modifier.fillMaxSize()) {
                        if (ui.moved) item { ChangedBanner(ui.working, onReload) }
                        if (f.status == "renamed" && f.oldPath != null) item { Label("Renamed · it was ${f.oldPath}") }
                        when {
                            d.binary || f.binary -> item { Folded("Not text", "${ChangesLogic.fileName(f.path)} changed, but it is a picture or another file with nothing to read line by line.", null) {} }
                            f.status == "renamed" && pieces.isEmpty() -> item { Text("Renamed only. Nothing inside changed.", style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(16.dp)) }
                            deleted && folded -> item { Folded("Deleted", "This file is gone. Its ${ChangesLogic.lineCount(lines)} are folded.", "Show what was removed") { unfolded = true } }
                            folded -> item { Folded("A very large change", "${ChangesLogic.num(changed)} lines changed in this file. It is folded so the others stay quick to read.", "Show the changes") { unfolded = true } }
                            pieces.isEmpty() -> item { Text("Nothing to show for this file.", style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(16.dp)) }
                            else -> {
                                if (isNew) item { Label("New file · every line is new") }
                                items(pieces.size) { i ->
                                    when (val p = pieces[i]) {
                                        is DiffPiece.Place -> if (!isNew) Label(p.label)
                                        is DiffPiece.Gap -> Text(p.label, style = HearthType.caption, color = c.textMuted, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp))
                                        is DiffPiece.Line -> DiffLineRow(p, plain = isNew, open = i in longOpen) { longOpen = longOpen + i }
                                    }
                                }
                            }
                        }
                        if (d.truncated) item { Text("The rest of this file is too long to show on the phone. The numbers at the top count all of it.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(16.dp)) }
                    }
                }
            }
        }
        if (ui.count > 1) androidx.compose.material3.HorizontalDivider(color = c.hairline)
        if (ui.count > 1) Row(Modifier.fillMaxWidth().background(c.surface).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { if (ui.previous != null) Row(Modifier.clickable(role = Role.Button) { onStep(-1) }.heightIn(min = 52.dp).padding(horizontal = 12.dp).semantics(mergeDescendants = true) { contentDescription = "Previous file, ${ui.previous}" }, verticalAlignment = Alignment.CenterVertically) {
                HIcon(HIcons.Back, null, c.textSecondary, size = 18.dp); Text(ui.previous, style = HearthType.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 4.dp))
            } }
            Text("${ui.index + 1} of ${ui.count}", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 8.dp).semantics { contentDescription = "File ${ui.index + 1} of ${ui.count}" })
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { if (ui.next != null) Row(Modifier.clickable(role = Role.Button) { onStep(1) }.heightIn(min = 52.dp).padding(horizontal = 12.dp).semantics(mergeDescendants = true) { contentDescription = "Next file, ${ui.next}" }, verticalAlignment = Alignment.CenterVertically) {
                Text(ui.next, style = HearthType.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).padding(end = 4.dp)); HIcon(HIcons.Chevron, null, c.textSecondary, size = 18.dp)
            } }
        }
    }
}

@Composable
private fun Label(text: String) = Text(text, style = HearthType.caption, color = Hearth.colors.textSecondary, modifier = Modifier.fillMaxWidth().background(Hearth.colors.surface).padding(horizontal = 16.dp, vertical = 6.dp).semantics { heading() })

@Composable
private fun Folded(title: String, body: String, action: String?, onAction: () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(GROUP_SIDE).groupPart(first = true, last = true).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = HearthType.rowTitle, color = c.text)
        Text(body, style = HearthType.body, color = c.textSecondary)
        if (action != null) PlainButton(action, onAction, Modifier.padding(top = 6.dp))
    }
}

/** One line of a file: a +/− column, then the text, wrapped. Added and removed lines are tinted and said as such. */
@Composable
private fun DiffLineRow(l: DiffPiece.Line, plain: Boolean, open: Boolean, onOpen: () -> Unit) {
    val c = Hearth.colors
    val tinted = !plain && l.sign != ' '
    val bg = if (!tinted) Color.Transparent else if (l.sign == '+') c.success.copy(alpha = 0.12f) else c.error.copy(alpha = 0.12f)
    val long = l.text.length > ChangesLogic.LONG_LINE && !open
    val text = if (long) l.text.take(ChangesLogic.LONG_LINE) else l.text
    val indent = l.text.takeWhile { it == ' ' || it == '\t' }.fold(0) { n, ch -> n + if (ch == '\t') 4 else 1 }.coerceAtMost(24)
    Row(Modifier.fillMaxWidth().background(bg).padding(end = 12.dp).semantics(mergeDescendants = true) { contentDescription = if (plain) l.text else ChangesLogic.spokenLine(l) }) {
        if (!plain) Text(if (l.sign == '+') "+" else if (l.sign == '-') "\u2212" else "", style = HearthType.code, color = if (l.sign == '+') c.success else c.error, modifier = Modifier.width(26.dp).padding(start = 10.dp)) else Box(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            // Soft wrap; continuation lines hang two characters further in than the line's own indent (a monospace letter is 0.6 em wide).
            // The indent is made of spaces that do not break, or a long first word would drop to the next line and leave this one empty.
            Text(text.replace("\t", "    ").let { t -> val lead = t.length - t.trimStart(' ').length; "\u00A0".repeat(lead) + t.substring(lead) }.ifEmpty { " " }, style = HearthType.code.copy(textIndent = androidx.compose.ui.text.style.TextIndent(restLine = ((indent + 2) * 0.6f).em)), color = if (tinted) c.text else c.textSecondary)
            if (long) PlainButton("Show ${ChangesLogic.num(l.text.length - ChangesLogic.LONG_LINE)} more characters", onOpen)
        }
    }
}

// ---- checks

class ChecksActions(val onBack: () -> Unit = {}, val onRun: () -> Unit = {}, val onAccept: (kind: String, command: String) -> Unit = { _, _ -> }, val onAgents: () -> Unit = {}, val onInstall: (String) -> Unit = {}, val onRetry: () -> Unit = {})

/** A project's checks in full: the state in words, the exact command, what failed, and the output. A command from AGENTS.md runs only after the person has read it. */
@Composable
fun ChecksScreen(project: String, checks: ProjectChecks?, loading: Boolean, notice: String?, busy: Boolean, acceptBusy: Boolean, offline: Boolean, a: ChecksActions) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize()) {
        TwoLineHeader("Checks", project, a.onBack)
        LoadLine(loading)
        if (checks == null) { if (loading) StateBlock("Reading the checks") else StateBlock(notice ?: "Couldn\u2019t read the checks.", action = "Try again", onAction = a.onRetry); return@Column }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            notice?.let { Notice(it, Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp), tone = Tone.Quiet) }
            val reason = checks.reason ?: when { checks.stale -> "stale"; checks.source == "none" -> "not_set_up"; else -> null }
            val line = when (checks.status) {
                CheckStatus.Passed -> StateLine("Checks passed", Tone.Good); CheckStatus.Failed -> StateLine("Checks failed", Tone.Bad); CheckStatus.Running -> StateLine("Checks running", Tone.Live)
                CheckStatus.Unknown -> when (reason) {
                    "not_set_up" -> StateLine("No checks set up"); "not_accepted" -> StateLine("Waiting for your OK", Tone.Act); "stale" -> StateLine("Not checked since the last change")
                    "ci_not_seen", "ci_no_run" -> StateLine("Checked by the repo, after it is sent"); else -> StateLine("Checks not run yet")
                }
            }
            Part(null) {
                StateText(line)
                checks.summary?.takeIf { it.isNotBlank() }?.let { Text(it, style = HearthType.body, color = c.textSecondary) }
                if (checks.status == CheckStatus.Unknown && checks.lastStatus == CheckStatus.Passed) Text("They passed before the latest change.", style = HearthType.body, color = c.textSecondary)
                checks.finishedAt?.takeIf { checks.status == CheckStatus.Passed || checks.status == CheckStatus.Failed }?.let { Text("Finished ${ProjectLogic.day(it)} at ${ProjectLogic.clock(it)}", style = HearthType.caption, color = c.textMuted) }
                if (checks.source == "none") { Text("Nothing is tested before shipping. To add a check, put the exact command in a code block under a \u201cChecks\u201d heading in AGENTS.md.", style = HearthType.body, color = c.textSecondary); PlainButton("Open AGENTS.md", a.onAgents) }
                else if (checks.source == "ci") Text("This repo runs its own checks after changes are sent to it. Hearth reads the result; it does not run them here.", style = HearthType.body, color = c.textSecondary)
            }
            if (checks.source != "none" && checks.source != "ci" && !checks.command.isNullOrBlank()) Part(if (checks.accepted == false) "AGENTS.md says to check with" else "What runs") {
                CommandBox(checks.command)
                if (checks.accepted == false) {
                    Text("Hearth has not run this. It comes from the project\u2019s AGENTS.md, which may be somebody else\u2019s text. It runs on your server, inside this project\u2019s folder, only after you say so here, and it asks again if the text changes.", style = HearthType.body, color = c.textSecondary)
                    PlainButton("Allow this command", { a.onAccept("checks", checks.command) }, enabled = !offline, busy = acceptBusy)
                } else PlainButton(if (checks.status == CheckStatus.Running) "Running" else "Run checks", a.onRun, enabled = !offline && checks.status != CheckStatus.Running, busy = busy)
            }
            if (checks.failures.isNotEmpty()) SettingsSection("What failed") { checks.failures.forEach { Text(it, style = HearthType.body, color = c.text, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) } }
            checks.testBuild?.let { t ->
                val row = ChangesLogic.testBuild(t)
                val ask = t.accepted == false && !t.command.isNullOrBlank()
                if (row != null || ask) Part("Test build".takeIf { t.status != "unknown" || ask }) {
                    if (row != null) Row(verticalAlignment = Alignment.CenterVertically) { StateText(StateLine(row.text, row.tone), Modifier.weight(1f)); if (row.installUrl != null) PlainButton("Install", { a.onInstall(row.installUrl) }) }
                    if (ask) {
                        CommandBox(t.command.orEmpty())
                        Text("Hearth has not run this either. It builds a test build after the checks pass, once you say it may.", style = HearthType.body, color = c.textSecondary)
                        PlainButton("Allow this command", { a.onAccept("testBuild", t.command.orEmpty()) }, enabled = !offline, busy = acceptBusy)
                    }
                }
            }
            if (checks.output.isNotBlank()) SettingsSection("Output") { Text(checks.output.trimEnd(), style = HearthType.code, color = c.text, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) }
        }
    }
}

/** One group of the checks page: what is in it is one thing, so there are no lines inside. */
@Composable
private fun Part(label: String?, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) =
    SettingsSection(label) { Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content) }

@Composable
private fun CommandBox(text: String) = Text(text, style = HearthType.code, color = Hearth.colors.text, modifier = Modifier.fillMaxWidth().block().padding(12.dp))
