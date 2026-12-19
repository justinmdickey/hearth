package dev.dickey.hearth.feature.activity

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.StepText
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.Dot
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.RunDot
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay

object ActivityLogic {
    /** The steps of the run in progress, or of the last one: everything after the newest message from the person (or an automation). */
    fun lastRun(t: Transcript?): List<StepItem> {
        val items = t?.items ?: return emptyList()
        val from = items.indexOfLast { it is UserItem && !it.queued } + 1
        return items.drop(from).filterIsInstance<StepItem>()
    }

    /** "14 min · 23 steps", or "3 steps" when no times are known. */
    fun summary(steps: List<StepItem>, now: Long): String {
        val start = steps.mapNotNull { it.startedAt }.minOrNull()
        val end = if (steps.any { it.status == StepStatus.Running }) now else steps.mapNotNull { it.endedAt ?: it.startedAt }.maxOrNull()
        val n = if (steps.size == 1) "1 step" else "${steps.size} steps"
        if (start == null || end == null) return n
        val sec = ((end - start) / 1000).coerceAtLeast(0)
        return "${if (sec < 60) "$sec s" else "${sec / 60} min"} · $n"
    }

    fun time(s: StepItem, now: Long): String? {
        val start = s.startedAt ?: return null
        val sec = (((s.endedAt ?: now) - start) / 1000).coerceAtLeast(0)
        return if (sec < 60) "$sec s" else "${sec / 60} min"
    }
}

@Composable
fun ActivityContent(transcript: Transcript?, now: Long) {
    val c = Hearth.colors
    val steps = ActivityLogic.lastRun(transcript)
    val live = transcript?.running == true
    Column(Modifier.fillMaxSize()) {
        AppHeader("Activity", live = live)
        if (steps.isEmpty()) {
            StateBlock(if (live) "Starting" else "Nothing yet")
            return@Column
        }
        Text(ActivityLogic.summary(steps, now), style = HearthType.caption, color = c.textSecondary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        LazyColumn(Modifier.fillMaxSize()) {
            items(steps, key = { it.key }) { s -> StepLine(s, ActivityLogic.time(s, now)) }
        }
    }
}

@Composable
private fun StepLine(s: StepItem, time: String?) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        when (s.status) {
            StepStatus.Running -> RunDot()
            StepStatus.Done -> HIcon(HIcons.Check, null, c.textMuted, 16.dp)
            StepStatus.Failed -> Dot(c.error)
            StepStatus.Stopped -> Dot(c.textMuted)
        }
        Text(StepText.title(s), style = HearthType.body, color = if (s.status == StepStatus.Running) c.text else c.textSecondary,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (s.status == StepStatus.Failed) Text("Failed", style = HearthType.caption, color = c.error)
        else if (time != null) Text(time, style = HearthType.caption, color = c.textMuted)
    }
}

@Composable
fun ActivityScreen(container: AppContainer) {
    val t by container.runView.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(t?.running) { while (t?.running == true) { now = System.currentTimeMillis(); delay(1000) } }
    ActivityContent(t, now)
}
