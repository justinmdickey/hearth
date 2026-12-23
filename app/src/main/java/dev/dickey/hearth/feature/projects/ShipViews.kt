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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.model.ShipRun
import dev.dickey.hearth.model.ShipStep
import dev.dickey.hearth.ui.components.ActionRow
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.RunDot
import dev.dickey.hearth.ui.components.SettingsSection
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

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

/** A ship run on the project page: every step with its true state, Stop while it runs, and what to do when it did not finish. [notice] = a stop that did not work. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShipPart(run: ShipRun, now: Long, stopping: Boolean, notice: String?, onStop: () -> Unit, onShip: () -> Unit, onOutput: (String) -> Unit) {
    val c = Hearth.colors
    val ui = ChangesLogic.shipCard(run, now)
    SettingsSection("Shipping") {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ToneDot(ui.tone)
            Text(ui.caption, style = HearthType.rowTitle, color = if (ui.tone == Tone.Bad) c.error else c.text, modifier = Modifier.weight(1f))
            Text(ui.right, style = HearthType.caption, color = c.textSecondary)
        }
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
        ui.bad?.let { bad ->
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.errorTint).padding(12.dp)) {
                Text(bad, style = HearthType.body, color = c.text)
                ui.excerpt?.let { Text(it, style = HearthType.code, color = c.textSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp)) }
            }
        }
        ui.neutral?.let { Text(it, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
        if (ChangesLogic.shipLine(run, now)?.second == true) Box(Modifier.padding(start = 4.dp)) { StopAction(stopping, onStop) }
        if (run.running && notice != null) Text(notice, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        if (ui.again) ActionRow("Ship again", onShip, second = "Opens a new plan first; nothing happens yet")
        ui.output?.let { ActionRow("Show output", { onOutput(it) }) }
        if (!ui.again && ui.output == null) Box(Modifier.size(8.dp))
    }
}

/** The quiet line above the message box of a project chat; all of it opens the project page. */
@Composable
fun ChatLine(ui: ChatLineUi, onOpen: () -> Unit) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Open the project", onClick = onOpen).padding(start = 16.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(buildAnnotatedString {
            append(ui.text)
            if (ui.bad != null) { if (ui.text.isNotEmpty()) append(" · "); withStyle(SpanStyle(color = c.error)) { append(ui.bad) } }
        }, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.weight(1f))
        HIcon(HIcons.Chevron, null, c.textMuted, size = 18.dp)
    }
}

@Composable
private fun StopAction(stopping: Boolean, onStop: () -> Unit) =
    Box(Modifier.alpha(if (stopping) 0.5f else 1f)) { TextAction("Stop", onStop, Modifier.semantics { contentDescription = "Stop shipping after the current step." }, enabled = !stopping) }

/** The line above the message box while a ship runs: "Shipping · 2 min · Stop". The text opens the project page, Stop is its own target. */
@Composable
fun ShipLine(run: ShipRun, now: Long, stopping: Boolean, onOpen: () -> Unit, onStop: () -> Unit) {
    val c = Hearth.colors
    val (text, canStop) = ChangesLogic.shipLine(run, now) ?: return
    Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Open the project", onClick = onOpen).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RunDot()
            Text(text, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.weight(1f))
        }
        if (canStop) StopAction(stopping, onStop)
    }
}
