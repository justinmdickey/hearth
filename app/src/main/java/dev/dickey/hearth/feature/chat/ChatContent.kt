package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.ConnectionLine
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.HeaderAction
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

data class ComposerState(
    val text: String = "",
    val attachments: List<ImageData> = emptyList(),
    val dictating: Boolean = false,
    val dictationAvailable: Boolean = false,
    /** One `error` line under the composer ("Too large", "Couldn't transcribe"). */
    val notice: String? = null,
)

class ChatActions(
    val onText: (String) -> Unit = {}, val onSend: () -> Unit = {}, val onStop: () -> Unit = {}, val onAttach: () -> Unit = {},
    val onRemoveAttachment: (Int) -> Unit = {}, val onVoiceMode: () -> Unit = {}, val onDictate: () -> Unit = {},
    val onRetry: () -> Unit = {}, val onApprove: (id: String, allow: Boolean) -> Unit = { _, _ -> },
)

@Composable
fun ChatContent(connection: String?, chat: ChatState, now: Long, composer: ComposerState, a: ChatActions) {
    val c = Hearth.colors
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var expanded by remember { mutableStateOf(emptySet<String>()) }
    val rows = remember(chat.transcript, chat.history, chat.awayKey, expanded, chat.approvals, chat.freshAt) { ChatLogic.rows(chat.transcript, chat.awayKey, expanded, chat.history, chat.approvals, chat.freshAt) }
    // Everything above the current conversation's "New" line is history: drawn muted.
    val freshIndex = rows.indexOfLast { it is Row.Fresh && it.key == "fresh" }
    Column(Modifier.fillMaxSize()) {
        AppHeader("Hearth", live = chat.transcript.running)
        ConnectionLine(connection)
        if (chat.waiting) WaitingBanner()
        val list = rememberLazyListState()
        val tail = rows.lastOrNull().let { r -> (r as? Row.Message)?.item.let { (it as? AssistantItem)?.text?.length ?: 0 } }
        var opened by remember { mutableStateOf(false) }
        // True while the list sits at the bottom. Only a scroll (the person's or ours) changes it, so a resize (keyboard) does not unpin.
        var pinned by remember { mutableStateOf(true) }
        LaunchedEffect(list) { snapshotFlow { list.isScrollInProgress to !list.canScrollForward }.collect { (moving, atEnd) -> if (moving) pinned = atEnd } }
        val sentKey = (rows.lastOrNull { it is Row.Message && it.item is UserItem && it.item.automation == null } as? Row.Message)?.item?.key
        // Reads the list's own item count, not `rows`: the effects below outlive the composition that created them, and a captured `rows` goes stale.
        suspend fun toBottom() { val n = list.layoutInfo.totalItemsCount; if (n > 0) { list.scrollToItem(n - 1, scrollOffset = 100_000); pinned = true } }
        LaunchedEffect(rows.size, tail, chat.attached) {
            if (rows.isEmpty()) return@LaunchedEffect
            if (!opened && (chat.attached || chat.transcript.items.isNotEmpty())) { val at = ChatLogic.openIndex(rows); list.scrollToItem(at); if (at == rows.size - 1) toBottom(); opened = true }
            else if (opened && pinned) toBottom()
        }
        // Sending always lands at the bottom, even if the person had scrolled up.
        LaunchedEffect(sentKey) { if (opened && sentKey != null && sentKey.startsWith("u:local:")) { pinned = true; toBottom() } }
        // The keyboard (or a taller composer) changes the list's height: stay pinned to the bottom.
        LaunchedEffect(list) { snapshotFlow { list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset }.collect { if (opened && pinned) toBottom() } }
        // The keyboard itself: follow its inset every frame of the animation, so the last line never slips under it.
        val imeBottom = androidx.compose.foundation.layout.WindowInsets.Companion.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current)
        LaunchedEffect(imeBottom) { if (opened && pinned) toBottom() }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(rows.size, key = { rows[it].key }) { i ->
                Box(Modifier.alpha(if (i < freshIndex) 0.55f else 1f)) {
                when (val r = rows[i]) {
                    is Row.Away -> AwayDivider()
                    is Row.Fresh -> FreshDivider(r.time)
                    is Row.Folded -> FoldedRow(ChatLogic.foldedLabel(r.steps.size)) { expanded = expanded + r.key }
                    is Row.Approval -> ApprovalCardView(r.card, { a.onApprove(r.card.id, true) }, { a.onApprove(r.card.id, false) })
                    is Row.Queued -> UserBubble(UserItem("q", r.text, queued = true))
                    is Row.Message -> when (val it = r.item) {
                        is UserItem -> if (it.automation != null) AutomationNote(it.automation) else UserBubble(it)
                        is AssistantItem -> AssistantBlock(it, a.onRetry)
                        is StepItem -> StepRowView(it, now)
                        is CompactItem -> CompactMarker(it)
                    }
                }
                }
            }
            }
            if (!pinned && opened && rows.isNotEmpty()) Box(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp).clip(CircleShape).background(c.raised).border(1.dp, c.hairline, CircleShape)
                    .clickable(onClickLabel = "Jump to latest") { scope.launch { pinned = true; toBottom() } }.padding(horizontal = 16.dp, vertical = 8.dp),
            ) { Text("Jump to latest", style = HearthType.label, color = c.text) }
        }
        Composer(composer, chat.transcript.running, a)
    }
}

@Composable
fun Composer(s: ComposerState, running: Boolean, a: ChatActions) {
    val c = Hearth.colors
    val slot = ChatLogic.slot(s.text.isNotBlank(), s.attachments.isNotEmpty(), running, s.dictationAvailable)
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val suggestions = SlashCommands.suggest(s.text)
        if (suggestions.isNotEmpty()) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.raised)) {
            suggestions.forEach { cmd ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { a.onText(cmd.primary) }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(cmd.primary, style = HearthType.label, color = c.accentText)
                    Text(cmd.hint, style = HearthType.body, color = c.textSecondary)
                }
            }
        }
        if (s.attachments.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            s.attachments.forEachIndexed { i, img ->
                Box {
                    ImageThumb(img, Modifier.size(56.dp), radius = 6)
                    Box(Modifier.align(Alignment.TopEnd).size(22.dp).clip(CircleShape).background(c.scrim).clickable { a.onRemoveAttachment(i) }, contentAlignment = Alignment.Center) {
                        HIcon(HIcons.Close, "Remove photo", c.text, size = 14.dp)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(c.surface), verticalAlignment = Alignment.Bottom) {
            IconTap(HIcons.Plus, "Add photo", c.textSecondary, a.onAttach)
            Box(Modifier.weight(1f).heightIn(min = 48.dp).padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                if (s.text.isEmpty()) Text(if (s.dictating) "Listening" else "Message", style = HearthType.rowTitle, color = c.textMuted)
                BasicTextField(
                    s.text, a.onText, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText),
                    maxLines = 6, modifier = Modifier.fillMaxWidth(),
                )
            }
            IconTap(HIcons.Wave, "Voice mode", c.text, a.onVoiceMode)
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                when (slot) {
                    ChatLogic.Slot.Send -> Box(Modifier.size(34.dp).clip(CircleShape).background(c.accent).clickable(onClickLabel = "Send", onClick = a.onSend), contentAlignment = Alignment.Center) { HIcon(HIcons.Send, "Send", c.onAccent, size = 20.dp) }
                    ChatLogic.Slot.Stop -> Box(Modifier.size(34.dp).clip(CircleShape).background(c.text).clickable(onClickLabel = "Stop", onClick = a.onStop), contentAlignment = Alignment.Center) { HIcon(HIcons.Stop, "Stop", c.background, size = 20.dp) }
                    ChatLogic.Slot.Mic -> IconTap(HIcons.Mic, if (s.dictating) "Stop dictation" else "Dictate", if (s.dictating) c.accentText else c.textSecondary, a.onDictate)
                    ChatLogic.Slot.None -> {}
                }
            }
        }
        if (s.notice != null) Text(s.notice, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 12.dp))
    }
}
