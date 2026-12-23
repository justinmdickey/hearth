package dev.dickey.hearth.feature.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.RunDot
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** The colour of a line of state. Only "act" and "live" use the accent. */
@Composable
fun toneColor(t: Tone): Color = Hearth.colors.let { c -> when (t) { Tone.Quiet -> c.textSecondary; Tone.Act, Tone.Live -> c.accentText; Tone.Bad -> c.error; Tone.Good -> c.textSecondary } }

/** The mark in front of a line of state: a pulsing dot while live, a green or red dot for an outcome, nothing when quiet. */
@Composable
fun ToneDot(t: Tone) {
    val c = Hearth.colors
    when (t) {
        Tone.Live -> RunDot()
        Tone.Good -> Box(Modifier.size(8.dp).background(c.success, CircleShape))
        Tone.Bad -> Box(Modifier.size(8.dp).background(c.error, CircleShape))
        Tone.Act -> Box(Modifier.size(8.dp).background(c.accent, CircleShape))
        Tone.Quiet -> Box(Modifier.size(8.dp).border(1.5.dp, c.textMuted, CircleShape))
    }
}

/** A dot and a sentence, read as one thing by TalkBack. */
@Composable
fun StateText(line: StateLine, modifier: Modifier = Modifier, dot: Boolean = true, maxLines: Int = 2) {
    Row(modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (dot) ToneDot(line.tone)
        Text(line.text, style = HearthType.body, color = if (line.tone == Tone.Good) Hearth.colors.text else toneColor(line.tone), maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

/** The square folder mark of a project. */
@Composable
fun FolderTile(dashed: Boolean = false, size: Int = 36) {
    val c = Hearth.colors
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(10.dp)).then(if (dashed) Modifier.border(1.5.dp, c.hairline, RoundedCornerShape(10.dp)) else Modifier.background(c.surface)), contentAlignment = Alignment.Center) {
        HIcon(if (dashed) HIcons.Plus else HIcons.Folder, null, if (dashed) c.textSecondary else c.textSecondary, size = 20.dp)
    }
}

@Composable
fun Caption(text: String, modifier: Modifier = Modifier) = Text(text.uppercase(), style = HearthType.settingsLabel, color = Hearth.colors.textMuted, modifier = modifier)

/** A raised card with a hairline, the container of Changes, Ship and Handoff in a chat. */
@Composable
fun ProjectCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val c = Hearth.colors
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.surface).border(1.dp, c.hairline, RoundedCornerShape(16.dp)).padding(vertical = 12.dp), content = content)
}

/** The one filled button: Ship, and nothing else. Off = grey, and says so to TalkBack. */
@Composable
fun ActButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false) {
    val c = Hearth.colors
    Box(
        modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(if (enabled) c.accent else c.track)
            .clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick).semantics { if (busy) stateDescription = "Working" }.padding(horizontal = 20.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (busy) androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), color = if (enabled) c.onAccent else c.textSecondary, strokeWidth = 2.dp)
            Text(label, style = HearthType.label, color = if (enabled) c.onAccent else c.textSecondary, textAlign = TextAlign.Center)
        }
    }
}

/** Every button that is not Ship: an outlined pill. [busy] shows a small wheel and holds further taps. */
@Composable
fun PlainButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false) {
    val c = Hearth.colors
    Box(
        modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).border(1.dp, c.hairline, RoundedCornerShape(24.dp)).alpha(if (enabled) 1f else 0.5f)
            .clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick).semantics { if (busy) stateDescription = "Working" }.padding(horizontal = 20.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (busy) androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), color = c.textSecondary, strokeWidth = 2.dp)
            Text(label, style = HearthType.label, color = c.text, textAlign = TextAlign.Center)
        }
    }
}

/** A tinted box for something that went wrong or needs a decision: what happened, then what to do. */
@Composable
fun Notice(text: String, modifier: Modifier = Modifier, tone: Tone = Tone.Bad, actions: List<Pair<String, () -> Unit>> = emptyList()) {
    val c = Hearth.colors
    val bg = when (tone) { Tone.Bad -> c.errorTint; Tone.Good -> c.successTint; Tone.Act, Tone.Live -> c.warningTint; Tone.Quiet -> c.raised }
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(bg).padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = if (actions.isEmpty()) 10.dp else 0.dp).semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }) {
        Text(text, style = HearthType.body, color = c.text, modifier = Modifier.padding(end = 8.dp))
        if (actions.isNotEmpty()) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            actions.forEach { (l, f) -> dev.dickey.hearth.ui.components.TextAction(l, f) }
        }
    }
}

/** A project's row in the side menu: folder mark, name, and one line of state. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ProjectRow(p: dev.dickey.hearth.model.Project, current: Boolean, now: Long, today: java.time.LocalDate, onClick: () -> Unit, onLongClick: () -> Unit, second: String? = null) {
    val c = Hearth.colors
    val line = second?.let { StateLine(it) } ?: ProjectLogic.stateLine(p, now, today)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp)).background(if (current) c.accentMuted else Color.Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "Project options", role = Role.Button).semantics(mergeDescendants = true) { contentDescription = "Project ${p.name}, ${line.text}" }.padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FolderTile()
        Column(Modifier.weight(1f)) {
            Text(p.name, style = HearthType.rowTitle.copy(fontWeight = if (line.tone == Tone.Act) androidx.compose.ui.text.font.FontWeight.Bold else androidx.compose.ui.text.font.FontWeight.Normal), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (line.tone == Tone.Live) RunDot()
                Text(line.text, style = HearthType.caption, color = if (line.tone == Tone.Quiet || line.tone == Tone.Good) c.textMuted else toneColor(line.tone), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
fun NewProjectRow(onClick: () -> Unit) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FolderTile(dashed = true)
        Text("New project", style = HearthType.rowTitle, color = c.textSecondary)
    }
}
