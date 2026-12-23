package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.model.ApprovalStatus
import dev.dickey.hearth.ui.components.Dot
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** A small line under the header while something needs a yes or no. */
@Composable
fun WaitingBanner() {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().background(c.accentMuted).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Dot(c.accentText)
        Text("Waiting for you", style = HearthType.label, color = c.text)
    }
}

/**
 * "Hearth wants to …" with Allow and Deny. Once answered it stays in the chat as one quiet line.
 * The box holds the exact text that runs: monospace, line breaks kept, hidden characters written out. Long text scrolls inside the
 * box, and Allow stays grey until the end has been on screen. Text the server cut can only be denied.
 */
@Composable
fun ApprovalCardView(card: ApprovalCard, onAllow: () -> Unit, onDeny: () -> Unit, onAlways: () -> Unit = {}) {
    val c = Hearth.colors
    val pending = card.status == ApprovalStatus.Pending
    val shown = remember(card.detail) { ApprovalText.visible(card.detail) }
    val scroll = rememberScrollState()
    var endSeen by rememberSaveable(card.id) { mutableStateOf(card.detail.isEmpty()) }
    // maxValue is Int.MAX_VALUE until the text has been measured: nothing counts as seen before that.
    if (pending && !endSeen) LaunchedEffect(scroll.value, scroll.maxValue) { if (scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue) endSeen = true }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.surface).border(1.dp, if (pending) c.accent else c.hairline, RoundedCornerShape(12.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(ApprovalText.heading(card), style = HearthType.captionHeading, color = c.textMuted)
        Text(ApprovalText.title(card), style = HearthType.title, color = c.text)
        if (card.connector?.destructive == true) Text(dev.dickey.hearth.feature.profiles.ConnectorLogic.DELETES, style = HearthType.body, color = c.warning)
        if (card.detail.isNotEmpty()) {
            val box = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.raised)
            if (pending) Box(box.heightIn(max = APPROVAL_TEXT_MAX).testTag("approval-text").verticalScroll(scroll).padding(12.dp)) {
                Text(shown, style = HearthType.code, color = c.text)
            } else Text(shown, style = HearthType.code, color = c.textSecondary, maxLines = 6, overflow = TextOverflow.Ellipsis, modifier = box.padding(12.dp))
        }
        if (pending) {
            // The hint waits until the text is known to scroll, so a short command never flashes it.
            ApprovalText.hold(card, endSeen)?.takeIf { card.truncated || scroll.maxValue in 1 until Int.MAX_VALUE }?.let { Text(it, style = HearthType.caption, color = if (card.truncated) c.warning else c.textSecondary) }
            val may = ApprovalText.mayAllow(card, endSeen) && !card.busy
            // Three buttons go onto a second line in large type.
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextAction("Deny", onDeny, color = c.textSecondary, enabled = !card.busy)
                if (ApprovalText.mayAlways(card)) TextAction("Always allow", onAlways, enabled = may)
                PillButton("Allow", onAllow, enabled = may)
            }
        } else Text(
            when (card.status) { ApprovalStatus.Allowed -> "Allowed"; ApprovalStatus.Denied -> "Denied, not run"; else -> "Expired, not run" },
            style = HearthType.label, color = if (card.status == ApprovalStatus.Allowed) c.success else c.textSecondary,
        )
    }
}

/** About twelve lines of the exact text before it scrolls. */
private val APPROVAL_TEXT_MAX = 252.dp
