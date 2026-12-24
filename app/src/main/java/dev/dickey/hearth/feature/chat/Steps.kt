package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.RunDot
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay

/**
 * A stretch of work as one line in the chat: what happens now, then what was done. A tap opens its steps in a sheet, a tap on the number
 * that failed opens them at the first of those. Subagents at work keep their cards under the line.
 */
@Composable
fun WorkLine(group: Row.Working, onOpen: (StepsOpen) -> Unit, onSendText: (String) -> Unit = {}) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface).clickable(role = Role.Button, onClickLabel = "Show steps") { onOpen(StepsOpen(group)) }.heightIn(min = 48.dp).padding(start = 16.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (group.state == WorkState.Live) { RunDot(); Box(Modifier.padding(start = 10.dp)) }
            Text(StepsLogic.headline(group), style = HearthType.body, color = c.textSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
            StepsLogic.errors(group)?.let { TextAction(it, { onOpen(StepsOpen(group, StepsLogic.failures(group).first(), unfold = true)) }, color = c.error) } ?: Box(Modifier.padding(start = 12.dp))
            HIcon(HIcons.Chevron, null, c.textMuted, size = 16.dp)
        }
        StepsLogic.going(group).forEach { SubagentCardView(it, onRetry = { onSendText(it.description) }) }
    }
}

/** The steps of [open], as the chat has them now. [waits]: something in the chat waits for the person, and where a tap on that goes. */
@Composable
fun StepsSheet(open: StepsOpen, group: Row.Working, now: Long, waits: (() -> Unit)? = null, onSendText: (String) -> Unit = {}, speaking: String? = null, onSpeak: (String, String) -> Unit = { _, _ -> }, onClose: () -> Unit) {
    val chat = LocalOpenChat.current
    // A link to an older chat opens behind the sheet: it goes first.
    HSheet(onClose, full = true) { CompositionLocalProvider(LocalOpenChat provides { onClose(); chat(it) }) { StepsContent(open, group, now, waits, onSendText, speaking, onSpeak) } }
}

@Composable
fun StepsContent(open: StepsOpen, group: Row.Working, now: Long, waits: (() -> Unit)? = null, onSendText: (String) -> Unit = {}, speaking: String? = null, onSpeak: (String, String) -> Unit = { _, _ -> }) {
    val c = Hearth.colors
    val live = group.state == WorkState.Live
    var unfolded by remember(open.id) { mutableStateOf(if (open.unfold && open.at != null) setOf(open.at) else emptySet()) }
    var whole by remember(open.id) { mutableStateOf(emptySet<String>()) }
    val cells = remember(group, unfolded, whole) { StepsLogic.cells(group, unfolded, whole) }
    val list = androidx.compose.runtime.key(open.id) { rememberLazyListState() }
    /** Where to go next, and how often that was asked: the same place twice is two jumps. */
    var goal by remember(open.id) { mutableStateOf(open.at?.let { it to 0 }) }
    var tinted by remember(open.id) { mutableStateOf<String?>(null) }
    // The newest step is kept in sight while the work goes on, until the person moves the list or opens something in it.
    var follow by remember(open.id) { mutableStateOf(live && open.at == null) }
    var moving by remember { mutableStateOf(false) }
    val near = with(LocalDensity.current) { 24.dp.toPx() }
    val calm = LocalReplyEnv.current.reduceMotion
    LaunchedEffect(list) { snapshotFlow { if (list.isScrollInProgress && !moving) Glide.left(list) <= near else null }.collect { if (it != null) follow = it } }
    LaunchedEffect(open.id) {
        if (follow) { withFrameNanos { }; val n = list.layoutInfo.totalItemsCount; if (n > 0) list.scrollToItem(n - 1, 100_000) }
        fun more() = follow && list.canScrollForward && !(list.isScrollInProgress && !moving)
        snapshotFlow { more() }.collect {
            while (more()) {
                moving = true
                try { if (Glide.far(list)) list.scrollToItem(list.layoutInfo.totalItemsCount - 1, 100_000) else Glide.run(list, calm) { follow } } finally { moving = false }
                withFrameNanos { }
            }
        }
    }
    LaunchedEffect(goal) {
        val to = goal?.first ?: return@LaunchedEffect
        val at = cells.indexOfFirst { it.item == to }
        if (at >= 0) { moving = true; try { list.scrollToItem(at) } finally { moving = false }; tinted = to; delay(1600); tinted = null }
    }
    fun toggle(key: String) { follow = false; unfolded = if (key in unfolded) unfolded - key else unfolded + key }
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 8.dp)) {
            Text(StepsLogic.TITLE, style = HearthType.title, color = c.text, modifier = Modifier.semantics { heading() })
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(StepsLogic.headline(group), style = HearthType.body, color = c.textSecondary, modifier = Modifier.weight(1f))
                val failed = StepsLogic.failures(group)
                // Opened at the first one, the next tap goes to the second.
                var next by remember(open.id) { mutableStateOf(if (open.unfold) 1 else 0) }
                if (failed.isNotEmpty()) TextAction("${failed.size} failed", {
                    val key = failed[next % failed.size]; next++
                    follow = false; unfolded = unfolded + key; goal = key to (goal?.second ?: 0) + 1
                }, color = c.error)
            }
        }
        if (waits != null) Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface).clickable(role = Role.Button, onClick = waits).heightIn(min = 48.dp).padding(start = 16.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(StepsLogic.WAITS, style = HearthType.rowTitle, color = c.accentText, modifier = Modifier.weight(1f))
            HIcon(HIcons.Chevron, null, c.textMuted, size = 16.dp)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = list, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            items(cells.size) { i ->
                val cell = cells[i]
                val top = i == 0; val end = i == cells.lastIndex
                val shape = RoundedCornerShape(topStart = if (top) 14.dp else 0.dp, topEnd = if (top) 14.dp else 0.dp, bottomStart = if (end) 14.dp else 0.dp, bottomEnd = if (end) 14.dp else 0.dp)
                Column(Modifier.fillMaxWidth().clip(shape).background(c.surface).then(if (tinted == cell.item && (cell is StepCell.Step || cell is StepCell.Note || cell is StepCell.Unnamed)) Modifier.background(c.accentMuted) else Modifier)) {
                    if (!top && cells[i - 1].item != cell.item) HorizontalDivider(color = c.hairline)
                    when (cell) {
                        is StepCell.Step -> StepHead(cell.step, cell.open, now, frozen = !live) { toggle(cell.item) }
                        is StepCell.Sub -> SubagentCardView(cell.status, onRetry = { onSendText(cell.status.description) })
                        // A note between steps: readable as text, with room around it.
                        is StepCell.Note -> Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) { AssistantBlock(cell.note, {}, last = false, canRetry = false, speaking = speaking == cell.item, onSpeak = { onSpeak(cell.item, cell.note.text) }) }
                        is StepCell.Unnamed -> Text(ChatLogic.unnamedLine(cell.count), style = HearthType.body, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp))
                        is StepCell.Thought -> Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) { SoftPlainText(cell.step.output.orEmpty(), live && cell.step.status == StepStatus.Running, HearthType.body, c.textSecondary) }
                        is StepCell.PartHead -> PartHead(cell.part)
                        is StepCell.PartLines -> PartLines(cell)
                        is StepCell.ShowAll -> TextAction("Show all", { follow = false; whole = whole + StepsLogic.whole(cell.item, cell.n) }, Modifier.padding(start = 4.dp))
                        is StepCell.Empty -> Text(cell.words, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp))
                    }
                }
            }
        }
    }
}

/** What a step did, how long it took, and what it was about. */
@Composable
private fun StepHead(s: StepItem, open: Boolean, now: Long, frozen: Boolean, onToggle: () -> Unit) {
    val c = Hearth.colors
    // Work that is not known to go on: no live color, no timer.
    val running = s.status == StepStatus.Running && !frozen
    val about = remember(s) { StepsLogic.about(s) }
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle).semantics { stateDescription = if (open) "Open" else "Closed" }.heightIn(min = 56.dp).padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.Center) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(remember(s) { StepsLogic.rowTitle(s) }, style = HearthType.rowTitle, color = when { s.status == StepStatus.Failed -> c.error; running -> c.accentText; s.status == StepStatus.Stopped -> c.textMuted; else -> c.text }, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            (if (running) StepText.elapsed(s, now) else StepsLogic.took(s))?.let { Text(it, style = HearthType.caption, color = c.textMuted) }
            HIcon(if (open) HIcons.ChevronDown else HIcons.Chevron, null, c.textMuted, size = 16.dp)
        }
        if (about != null) Text(about, style = HearthType.code, color = c.textMuted, maxLines = if (open) 6 else 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 24.dp))
    }
}

@Composable
private fun PartHead(p: StepPart) {
    val c = Hearth.colors; val clip = LocalClipboardManager.current
    Row(Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)).background(c.raised).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(when (p) { is StepPart.Words -> p.name; is StepPart.Change -> p.file ?: "Change" }, style = HearthType.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (p is StepPart.Change) {
            Text("+${p.lines.count { it.kind == DiffKind.Add }}", style = HearthType.caption, color = c.success)
            Text("\u2212${p.lines.count { it.kind == DiffKind.Del }}", style = HearthType.caption, color = c.error, modifier = Modifier.padding(start = 8.dp))
        }
        IconTap(HIcons.Copy, when (p) { is StepPart.Words -> "Copy ${p.name.lowercase()}"; is StepPart.Change -> "Copy change" }, c.textSecondary, { clip.setText(AnnotatedString(p.copy)) })
    }
}

@Composable
private fun PartLines(cell: StepCell.PartLines) {
    val c = Hearth.colors
    val r = if (cell.last) 8.dp else 0.dp
    Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = if (cell.last) 12.dp else 0.dp).fillMaxWidth().clip(RoundedCornerShape(bottomStart = r, bottomEnd = r)).background(c.raised).padding(bottom = if (cell.last) 12.dp else 0.dp)) {
        // Nothing that is hidden in a command stays hidden.
        if (!cell.change) Text(remember(cell.lines) { ApprovalText.visible(cell.lines.joinToString("\n") { it.text }) }, style = HearthType.code, color = c.text, modifier = Modifier.padding(horizontal = 12.dp))
        else Column(Modifier.fillMaxWidth()) {
            cell.lines.forEach { l ->
                val (back, ink) = when (l.kind) { DiffKind.Add -> c.success.copy(alpha = 0.12f) to c.text; DiffKind.Del -> c.error.copy(alpha = 0.12f) to c.text; else -> Color.Transparent to c.textSecondary }
                val spoken = when (l.kind) { DiffKind.Add -> "Added: " + l.text.drop(1); DiffKind.Del -> "Removed: " + l.text.drop(1); else -> null }
                Text(ApprovalText.visible(l.text).ifEmpty { " " }, style = HearthType.code, color = ink, modifier = Modifier.fillMaxWidth().background(back).padding(horizontal = 12.dp, vertical = 1.dp).then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier))
            }
        }
    }
}
