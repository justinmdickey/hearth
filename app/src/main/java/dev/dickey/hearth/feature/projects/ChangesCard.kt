package dev.dickey.hearth.feature.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.model.ChangedFile
import dev.dickey.hearth.model.ShipRun
import dev.dickey.hearth.model.ShipStep
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.RunDot
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

class CardActions(
    val onDiff: () -> Unit = {}, val onFile: (ChangedFile) -> Unit = {}, val onCheck: (CheckAction) -> Unit = {}, val onFix: () -> Unit = {},
    val onShip: () -> Unit = {}, val onInstall: (String) -> Unit = {}, val onOutput: (String) -> Unit = {},
)

/** The one card under a project chat: what changed, whether it is checked, and Ship. It shows the project as it is now. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChangesCard(ui: CardUi, a: CardActions, now: Long = System.currentTimeMillis(), checksBusy: Boolean = false) {
    val c = Hearth.colors
    when (ui.kind) {
        CardUi.Kind.Hidden -> {}
        CardUi.Kind.Line -> Text(ui.line.orEmpty(), style = HearthType.caption, color = c.textMuted, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
        CardUi.Kind.NoRepo -> ProjectCard { Caption("Changes", Modifier.padding(horizontal = 16.dp)); Text(ui.line.orEmpty(), style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
        CardUi.Kind.Ship -> ui.run?.let { ShipCard(it, a, now) }
        CardUi.Kind.Working, CardUi.Kind.Changes -> ProjectCard(Modifier.semantics { contentDescription = ui.spoken }) {
            val off = ui.saved != null
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Caption("Changes", Modifier.semantics { heading() })
                Text(ui.header, style = HearthType.caption, color = c.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.weight(1f).padding(start = 12.dp))
            }
            if (ui.kind == CardUi.Kind.Working) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RunDot()
                    Column { Text("Working in these files", style = HearthType.body, color = c.text); Text("updates when it stops", style = HearthType.caption, color = c.textMuted) }
                }
            } else {
                ui.files.forEach { f ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(role = Role.Button, onClickLabel = "Open the changes") { a.onFile(f) }.padding(horizontal = 16.dp).semantics(mergeDescendants = true) { contentDescription = ChangesLogic.spokenFile(f) },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(ChangesLogic.shortPath(f.path), style = HearthType.code, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        ChangesLogic.tag(f)?.let { Tag(it) }
                        Text(ChangesLogic.counts(f), style = HearthType.caption, color = c.textMuted, maxLines = 1)
                    }
                }
                if (ui.more > 0) Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(role = Role.Button, onClick = a.onDiff).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (ui.files.isEmpty()) ProjectLogic.files(ui.more) else if (ui.more == 1) "1 more file" else "${ui.more} more files", style = HearthType.body, color = c.textSecondary, modifier = Modifier.weight(1f))
                    HIcon(HIcons.Chevron, null, c.textMuted, size = 18.dp)
                }
                Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).heightIn(min = 1.dp).background(c.hairline))
                ui.check?.let { line ->
                    FlowRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.padding(vertical = 8.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                            StateText(line)
                            ui.checkDetail?.let { Text(it, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(start = 16.dp)) }
                        }
                        ui.checkAction?.let { act -> TextAction(if (act == CheckAction.Run && checksBusy) "Starting\u2026" else act.label, { a.onCheck(act) }, enabled = !off && !checksBusy) }
                    }
                    if (ui.failures.isNotEmpty()) Column(Modifier.padding(start = 32.dp, end = 16.dp, bottom = 6.dp)) {
                        ui.failures.forEach { Text(it, style = HearthType.caption, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        if (ui.moreFailures > 0) Text("and ${ui.moreFailures} more", style = HearthType.caption, color = c.textMuted)
                    }
                }
                ui.testBuild?.let { t ->
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                        StateText(StateLine(t.text, t.tone), Modifier.weight(1f))
                        if (t.installUrl != null) TextAction("Install", { a.onInstall(t.installUrl) }, enabled = !off)
                    }
                }
            }
            if (ui.saved != null) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(ui.saved, style = HearthType.caption, color = c.textSecondary); Text("connecting\u2026", style = HearthType.caption, color = c.textMuted)
            }
            // Buttons: Ship is the only filled one. On a narrow or large-font screen they stack, Ship first.
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ui.ship) ActButton("Ship", a.onShip, Modifier.semantics { contentDescription = if (off) "Ship, not available: saved copy" else "Ship. Opens the plan first; nothing happens yet." }, enabled = !off)
                if (ui.setUpShipping) PlainButton("Set up shipping", a.onShip, enabled = !off)
                if (ui.fix) PlainButton("Fix the checks", a.onFix, enabled = !off)
                PlainButton("View diff", a.onDiff, enabled = !off)
            }
            ui.note?.let { Text(it, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
        }
    }
}

/** A small word on a file row: New, Deleted, Renamed, Not text. */
@Composable
fun Tag(text: String) {
    val c = Hearth.colors
    Text(text, style = HearthType.caption, color = c.textSecondary, maxLines = 1, modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(c.track).padding(horizontal = 6.dp, vertical = 1.dp))
}

/** The mark of one ship step: tick, live ring, cross, or an empty circle. */
@Composable
fun StepMark(s: ShipStep) {
    val c = Hearth.colors
    Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
        when (s.status) {
            "done" -> HIcon(HIcons.Check, null, c.success, size = 18.dp)
            "running" -> androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), color = c.accentText, strokeWidth = 2.dp)
            "failed" -> HIcon(HIcons.Close, null, c.error, size = 18.dp)
            else -> Box(Modifier.size(14.dp).border(1.5.dp, c.textMuted, CircleShape))
        }
    }
}

/** A ship run where the Changes card was: every step with its true state, and what to do when it did not finish. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShipCard(run: ShipRun, a: CardActions, now: Long = System.currentTimeMillis()) {
    val c = Hearth.colors
    val ui = ChangesLogic.shipCard(run, now)
    ProjectCard {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.Center) {
            Row(Modifier.semantics(mergeDescendants = true) { heading(); liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToneDot(ui.tone); Caption(ui.caption)
            }
            Text(ui.right, style = HearthType.caption, color = c.textSecondary)
        }
        Column(Modifier.padding(top = 6.dp)) {
            ui.steps.forEachIndexed { i, (s, word) ->
                val spoken = "Step ${i + 1} of ${ui.steps.size}: ${s.title}, " + when (s.status) { "done" -> "done"; "running" -> "in progress, $word"; "failed" -> "failed"; else -> word.ifEmpty { "not started" }.lowercase() }
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).semantics(mergeDescendants = true) { contentDescription = spoken }, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StepMark(s)
                        Text(s.title, style = HearthType.body, color = if (s.status == "done" || s.status == "running" || s.status == "failed") c.text else c.textSecondary)
                    }
                    if (word.isNotEmpty() && s.status != "done") Text(word, style = HearthType.caption, color = if (s.status == "failed") c.error else c.textMuted, modifier = Modifier.padding(start = 30.dp))
                }
            }
        }
        ui.bad?.let { bad ->
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.errorTint).padding(12.dp)) {
                Text(bad, style = HearthType.body, color = c.text)
                ui.excerpt?.let { Text(it, style = HearthType.code, color = c.textSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp)) }
            }
        }
        ui.neutral?.let { Text(it, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.raised).padding(12.dp)) }
        if (ui.again || ui.output != null) FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ui.again) ActButton("Ship again", a.onShip, Modifier.semantics { contentDescription = "Ship again. Opens a new plan first; nothing happens yet." })
            ui.output?.let { PlainButton("Show output", { a.onOutput(it) }) }
        }
    }
}

/** The line above the message box while a ship runs: "Shipping · 2 min · Stop". */
@Composable
fun ShipLine(run: ShipRun, now: Long, stopping: Boolean, onStop: () -> Unit) {
    val c = Hearth.colors
    val (text, canStop) = ChangesLogic.shipLine(run, now) ?: return
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RunDot()
        Text(text, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.weight(1f))
        if (canStop) Box(Modifier.alpha(if (stopping) 0.5f else 1f)) { TextAction("Stop", onStop, Modifier.semantics { contentDescription = "Stop shipping after the current step." }, enabled = !stopping) }
    }
}
