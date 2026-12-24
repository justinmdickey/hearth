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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.feature.inbox.Taps
import dev.dickey.hearth.feature.inbox.target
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
 * box, which fades at the bottom and says how many lines are left; Allow works at once. Text the server cut can only be denied.
 */
@Composable
fun ApprovalCardView(card: ApprovalCard, onAllow: () -> Unit, onDeny: () -> Unit, onAlways: () -> Unit = {}) {
    val c = Hearth.colors
    val pending = card.status == ApprovalStatus.Pending
    val shown = remember(card.detail) { ApprovalText.visible(card.detail) }
    val scroll = rememberScrollState()
    var lines by remember { mutableStateOf<TextLayoutResult?>(null) }
    val pad = with(LocalDensity.current) { 12.dp.toPx() }
    // maxValue is Int.MAX_VALUE until the text has been measured.
    val scrolls = scroll.maxValue in 1 until Int.MAX_VALUE
    val below by remember(pad) { derivedStateOf { lines?.let { l -> if (scroll.maxValue !in 1 until Int.MAX_VALUE) 0 else (0 until l.lineCount).count { l.getLineBottom(it) + pad > scroll.value + scroll.viewportSize + 1f } } ?: 0 } }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.surface).border(1.dp, if (pending) c.accent else c.hairline, RoundedCornerShape(12.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(ApprovalText.heading(card), style = HearthType.captionHeading, color = c.textMuted)
        Text(ApprovalText.title(card), style = HearthType.title, color = c.text)
        if (card.connector?.destructive == true) Text(dev.dickey.hearth.feature.profiles.ConnectorLogic.DELETES, style = HearthType.body, color = c.warning)
        if (card.detail.isNotEmpty()) {
            val box = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.raised)
            if (pending) Box(box.heightIn(max = APPROVAL_TEXT_MAX).testTag("approval-text").bottomFade(below > 0, c.raised).verticalScroll(scroll).padding(12.dp)) {
                Text(shown, style = HearthType.code, color = c.text, onTextLayout = { lines = it })
            } else Text(shown, style = HearthType.code, color = c.textSecondary, maxLines = 6, overflow = TextOverflow.Ellipsis, modifier = box.padding(12.dp))
        }
        if (pending) {
            val hold = ApprovalText.hold(card)
            if (hold != null) Text(hold, style = HearthType.caption, color = c.warning)
            // The line keeps its place at the end of the text, so the buttons never move while it scrolls.
            else if (scrolls) Text(if (below > 0) ApprovalText.more(below) else "", style = HearthType.caption, color = c.textSecondary)
            val may = ApprovalText.mayAllow(card) && !card.busy
            // Allow acts only on a card that has been still for a moment: one that appears or moves under a finger is not answered by it.
            // Deny needs no such care.
            val clock = LocalTapClock.current; val window = LocalWindowInfo.current
            val taps = Taps(clock.uptime, clock.landed) { window.isWindowFocused }
            val asked = remember(card.id, card.detail, card.connector) { Triple(card.id, card.detail, card.connector) }
            val allow = taps.target(asked, act = onAllow); val always = taps.target(asked, act = onAlways)
            // Three buttons go onto a second line in large type.
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextAction("Deny", onDeny, color = c.textSecondary, enabled = !card.busy)
                if (ApprovalText.mayAlways(card)) TextAction("Always allow", always.onClick, always.modifier, enabled = may)
                PillButton("Allow", allow.onClick, allow.modifier, enabled = may)
            }
        } else Text(
            when (card.status) { ApprovalStatus.Allowed -> "Allowed"; ApprovalStatus.Denied -> "Denied, not run"; else -> "Expired, not run" },
            style = HearthType.label, color = if (card.status == ApprovalStatus.Allowed) c.success else c.textSecondary,
        )
    }
}

/** The bottom edge of a box whose text goes on below it: it fades into [to], the box's own color. */
internal fun Modifier.bottomFade(on: Boolean, to: Color) = if (!on) this else drawWithContent {
    drawContent()
    val h = 32.dp.toPx().coerceAtMost(size.height)
    drawRect(Brush.verticalGradient(listOf(to.copy(alpha = 0f), to), startY = size.height - h, endY = size.height), topLeft = Offset(0f, size.height - h), size = Size(size.width, h))
}

/** About twelve lines of the exact text before it scrolls. */
private val APPROVAL_TEXT_MAX = 252.dp
