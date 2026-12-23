package dev.dickey.hearth.feature.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.model.ShipPlan
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

class ShipSheetActions(
    val onCancel: () -> Unit = {}, val onShip: () -> Unit = {}, val onCommands: (Boolean) -> Unit = {}, val onAskVersion: (Boolean) -> Unit = {},
    val onVersion: (String) -> Unit = {}, val onPlan: (String?) -> Unit = {}, val onAgents: () -> Unit = {},
)

/** The sheet between "Ship" and anything happening: exactly what will run, in order. Also every way a plan can be refused. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ShipSheetContent(project: String, s: ShipSheetUi, a: ShipSheetActions) {
    val c = Hearth.colors
    val plan = s.plan
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        @Composable fun title(t: String) = Text(t, style = HearthType.title, color = c.text, modifier = Modifier.semantics { heading() })
        @Composable fun buttons(content: @Composable () -> Unit) = FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        when {
            s.loading -> {
                title("Ship $project?")
                Text("Working out the exact steps", style = HearthType.body, color = c.textSecondary, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                repeat(3) { Box(Modifier.fillMaxWidth(if (it == 1) 0.6f else 0.85f).height(18.dp).clip(RoundedCornerShape(6.dp)).background(c.surface)) }
                buttons { ActButton("Ship", {}, enabled = false); PlainButton("Cancel", a.onCancel) }
            }
            s.noPlan != null -> {
                title("No safe way to ship yet")
                Text("Hearth only ships with exact steps, and this project doesn\u2019t give them:", style = HearthType.body, color = c.textSecondary)
                Notice(s.noPlan, tone = Tone.Quiet)
                Text("Nothing was changed.", style = HearthType.body, color = c.textSecondary)
                buttons { PlainButton("Open AGENTS.md", a.onAgents); PlainButton("Close", a.onCancel) }
            }
            s.stale != null -> {
                title("This plan is out of date")
                Notice(s.stale, tone = Tone.Act)
                plan?.let { Steps(it, false, greyed = true) }
                Text("A new plan is made from the files as they are now.", style = HearthType.body, color = c.textSecondary)
                buttons { PlainButton("Make a new plan", { a.onPlan(plan?.version) }); PlainButton("Cancel", a.onCancel) }
            }
            plan == null -> {
                title(if (s.busy != null) "Can\u2019t ship yet" else "Ship $project?")
                Notice(s.busy ?: s.problem ?: "Couldn\u2019t make a plan.")
                buttons { if (s.busy == null) PlainButton("Try again", { a.onPlan(s.version.ifBlank { null }) }); PlainButton("Close", a.onCancel) }
            }
            s.askVersion -> {
                title(if (s.versionNeeded) "Which version is this?" else "Change version")
                if (s.versionNeeded) Text("This project has never shipped, so there is no last version to count up from.", style = HearthType.body, color = c.textSecondary)
                OutlinedTextField(s.version, a.onVersion, label = { Text("Version") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth(), textStyle = HearthType.body)
                Text("Three numbers with dots, such as 1.0.0.", style = HearthType.caption, color = c.textMuted)
                buttons { PlainButton("Show the plan", { a.onPlan(s.version) }, enabled = ChangesLogic.versionOk(s.version)); PlainButton("Cancel", { if (s.versionNeeded) a.onCancel() else a.onAskVersion(false) }) }
            }
            s.blocked -> {
                title("Can\u2019t ship yet")
                if (s.busy != null) Notice(s.busy)
                plan.blockers.forEach { Notice(it.message) }
                Steps(plan, s.commands, greyed = true)
                Text("This is what Ship will do once that is sorted.", style = HearthType.caption, color = c.textMuted)
                buttons { PlainButton("Close", a.onCancel) }
            }
            else -> {
                title("Ship $project?")
                Text("Hearth will do exactly this, in order:", style = HearthType.body, color = c.textSecondary)
                Steps(plan, s.commands, greyed = false)
                plan.alreadyDone.forEach { (t, why) -> Text("Already done: $t. $why", style = HearthType.caption, color = c.textMuted) }
                plan.warnings.forEach { Notice(it, tone = Tone.Act) }
                s.problem?.let { Notice(it) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (plan.steps.any { !it.command.isNullOrBlank() || it.files.isNotEmpty() }) TextAction(if (s.commands) "Hide commands" else "Show commands", { a.onCommands(!s.commands) })
                    TextAction("Change version", { a.onAskVersion(true) })
                }
                Text("Nothing else is touched. You can stop it between steps.", style = HearthType.caption, color = c.textMuted)
                buttons {
                    val label = plan.version?.let { "Ship $it" } ?: "Ship"
                    ActButton(label, a.onShip, Modifier.semantics { contentDescription = (plan.version?.let { "Ship version $it" } ?: "Ship") + ". Starts now." }, busy = s.starting)
                    PlainButton("Cancel", a.onCancel)
                }
            }
        }
    }
}

@Composable
private fun Steps(plan: ShipPlan, commands: Boolean, greyed: Boolean) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().alpha(if (greyed) 0.55f else 1f).clip(RoundedCornerShape(14.dp)).background(c.surface).padding(vertical = 6.dp)) {
        plan.steps.forEachIndexed { i, st ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp).semantics(mergeDescendants = true) { contentDescription = "Step ${i + 1} of ${plan.steps.size}: ${st.title}" + if (commands && !st.command.isNullOrBlank()) ". Command: ${st.command}" else "" }) {
                Text("${i + 1}", style = HearthType.body, color = c.textMuted, modifier = Modifier.width(24.dp))
                Column(Modifier.weight(1f)) {
                    Text(st.title, style = HearthType.body, color = c.text)
                    if (commands) {
                        if (!st.command.isNullOrBlank()) Text(st.command, style = HearthType.code, color = c.textSecondary, modifier = Modifier.padding(top = 2.dp))
                        else if (st.kind == "wait") Text("No command: Hearth watches until it ends.", style = HearthType.caption, color = c.textMuted)
                        if (st.files.isNotEmpty()) Text(st.files.joinToString("\n"), style = HearthType.code, color = c.textMuted, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
        }
        if (plan.steps.isEmpty()) Text("The plan has no steps.", style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(14.dp))
    }
}
