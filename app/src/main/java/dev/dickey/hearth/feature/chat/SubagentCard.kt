package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.components.groupPart
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/**
 * The subagent card (design mockup treatment B): status dot, description title, elapsed in the meta slot,
 * a live step line while running, the result behind a chevron when done, and an error plus a Retry action when failed.
 * A status only reaches this card when [SubagentCardLogic.renderable] accepts it; everything else is a plain step.
 */
object SubagentCardLogic {
    /** A card renders only for a fully-shaped status; anything else keeps today's plain step row. */
    fun renderable(s: SubagentStatus?): Boolean = s != null && s.description.isNotBlank()

    /** mm:ss, tabular-looking, from a duration in milliseconds; null when there is no time to show. */
    fun mmss(ms: Long?): String? {
        val total = ms?.let { (it / 1000).coerceAtLeast(0) } ?: return null
        return "${total / 60}:${"%02d".format(total % 60)}"
    }

    /** The right-aligned meta: state word plus duration, matching the mockup ("Done · 6:32", running "2:14"). */
    fun meta(s: SubagentStatus): String {
        val t = mmss(s.elapsedMs)
        return when (s.state) {
            SubagentState.Running -> t ?: "Running"
            SubagentState.Queued -> "Queued"
            SubagentState.Done -> if (t != null) "Done · $t" else "Done"
            SubagentState.Failed -> if (t != null) "Failed · $t" else "Failed"
        }
    }
}

@Composable
fun SubagentCardView(status: SubagentStatus, onRetry: () -> Unit) = SubagentPart(status, onRetry, Modifier.groupPart(first = true, last = true))

/** The same without a card around it, for a group it is a row of. */
@Composable
fun SubagentPart(status: SubagentStatus, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    var open by remember(status.callId) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SubagentDot(status.state)
            Text(status.description, style = HearthType.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(SubagentCardLogic.meta(status), style = HearthType.caption, color = c.textMuted)
        }
        when (status.state) {
            SubagentState.Running -> if (status.step != null) {
                Text(status.step, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(start = 16.dp))
            }
            SubagentState.Done -> if (status.result != null) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = !open }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Result", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(start = 16.dp))
                    HIcon(if (open) HIcons.ChevronDown else HIcons.Chevron, null, c.textMuted, size = 16.dp)
                }
                if (open) Text(status.result, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.padding(start = 28.dp).border(0.dp, c.hairline).padding(start = 12.dp))
            }
            SubagentState.Failed -> {
                Text(status.error ?: "The subagent failed.", style = HearthType.body, color = c.error, modifier = Modifier.padding(start = 16.dp))
                Row(Modifier.fillMaxWidth().padding(start = 4.dp)) { TextAction("Retry", onRetry, color = c.accentText) }
            }
            SubagentState.Queued -> {}
        }
    }
}

@Composable
private fun SubagentDot(state: SubagentState) {
    val c = Hearth.colors
    val fill = when (state) {
        SubagentState.Running -> c.accentText
        SubagentState.Done -> c.success
        SubagentState.Failed -> c.error
        SubagentState.Queued -> androidx.compose.ui.graphics.Color.Transparent
    }
    Box(
        Modifier.size(8.dp).clip(CircleShape).background(fill)
            .then(if (state == SubagentState.Queued) Modifier.border(1.5.dp, c.textMuted, CircleShape) else Modifier),
    )
}