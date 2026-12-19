package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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

/** "Hearth wants to …" with Allow and Deny. Once answered it stays in the chat as one quiet line. */
@Composable
fun ApprovalCardView(card: ApprovalCard, onAllow: () -> Unit, onDeny: () -> Unit) {
    val c = Hearth.colors
    val pending = card.status == ApprovalStatus.Pending
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.surface).border(1.dp, if (pending) c.accent else c.hairline, RoundedCornerShape(12.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Hearth wants to", style = HearthType.captionHeading, color = c.textMuted)
        Text(card.summary.replaceFirstChar { it.uppercase() }, style = HearthType.title, color = c.text)
        if (card.detail.isNotBlank()) Text(
            card.detail, style = HearthType.code, color = c.textSecondary, maxLines = 6, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.raised).padding(12.dp),
        )
        if (pending) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            TextAction("Deny", onDeny, color = c.textSecondary)
            PillButton("Allow", onAllow)
        } else Text(
            when (card.status) { ApprovalStatus.Allowed -> "Allowed"; ApprovalStatus.Denied -> "Denied, not run"; else -> "Expired, not run" },
            style = HearthType.label, color = if (card.status == ApprovalStatus.Allowed) c.success else c.textSecondary,
        )
    }
}
