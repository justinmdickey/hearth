package dev.dickey.hearth.feature.inbox

import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.InboxItem
import dev.dickey.hearth.data.InboxState
import dev.dickey.hearth.feature.chat.ApprovalText
import dev.dickey.hearth.feature.chat.bottomFade
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.ui.components.ConnectionLine
import dev.dickey.hearth.ui.components.Dot
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GroupLabel
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.groupPart
import dev.dickey.hearth.ui.components.rowTap
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class InboxActions(
    val onMenu: () -> Unit = {}, val onOpen: (InboxItem) -> Unit = {},
    val onAllow: (InboxItem) -> Unit = {}, val onDeny: (InboxItem) -> Unit = {},
    /** Allow this one, and this tool of the connector from now on. */
    val onAlways: (InboxItem) -> Unit = {},
    val onSettle: (InboxItem) -> Unit = {}, val onSnooze: (InboxItem, SnoozeChoice) -> Unit = { _, _ -> }, val onWake: (InboxItem) -> Unit = {},
    val onUndo: () -> Unit = {}, val onRetry: () -> Unit = {}, val onMore: () -> Unit = {}, val onNoteSeen: () -> Unit = {},
    /** One of the answers of the row's question. */
    val onAnswer: (InboxItem, String) -> Unit = { _, _ -> },
    /** "Something else": the chat, with the message box ready. */
    val onWrite: (InboxItem) -> Unit = {},
)

/** The Inbox with the app's own wiring: the list of the profile on screen, kept current while it is open. */
@Composable
fun InboxRoute(container: AppContainer, onMenu: () -> Unit, onOpenChat: (String) -> Unit, covered: Boolean = false) {
    val latest by container.inbox.state.collectAsState()
    val profiles by container.profiles.state.collectAsState()
    val questions by container.questions.state.collectAsState()
    val state = InboxLogic.withQuestions(latest.of(profiles.active), questions)
    val chats by container.chatIndex.chats.collectAsState()
    val link by container.client.state.collectAsState()
    val sendChanges by container.sendLedger.changes.collectAsState()
    val notSent = remember(sendChanges, link) { container.sendLedger.notSentChats(container.client.address) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val waiting = state.items.any { it.approval != null }
    // The clock the row texts are drawn from: every second while an approval counts down, else twice a minute.
    LaunchedEffect(waiting) { while (true) { delay(if (waiting) 1000 else 30_000); now = System.currentTimeMillis() } }
    LaunchedEffect(Unit) { container.inbox.refresh() }
    // Leaving the screen ends the wait of a held settle or snooze: it goes to the server now.
    DisposableEffect(Unit) { onDispose { container.scope.launch { container.inbox.flush() } } }
    InboxScreen(
        state, connected = link == dev.dickey.hearth.net.LinkState.Connected, notSent = InboxLogic.notSent(notSent, chats, state), now = now, covered = covered,
        a = inboxActions(container.inbox, onMenu = onMenu, onOpen = { onOpenChat(it.chat.id) }, onMore = onMenu,
            onAnswer = { item, label -> item.question?.let { q -> container.answerFromInbox(dev.dickey.hearth.model.Asked(item.chat.profileId.orEmpty(), q), label) } },
            onWrite = { container.writeIn.value = it.chat.id; onOpenChat(it.chat.id) },
            onAlways = { item -> item.approval?.connector?.let { ask -> container.inbox.answer(item, true, always = true) { container.snacks.tryEmit(dev.dickey.hearth.feature.shell.Snack(dev.dickey.hearth.feature.profiles.ConnectorLogic.alwaysSaid(ask))) } } }),
    )
}

/** The drawer's Inbox row. Null on a server without the Inbox: the drawer is then exactly the one from before. [notSent] = this phone's own rows, which the server does not count. */
fun drawerInbox(state: InboxState, current: Boolean, notSent: Int = 0, onOpen: () -> Unit): dev.dickey.hearth.feature.shell.DrawerInbox? =
    if (state.available) dev.dickey.hearth.feature.shell.DrawerInbox(state.needsYou + notSent, current, onOpen) else null

/** What the rows do, on the app's own Inbox. The one place a tap or swipe becomes a call. */
fun inboxActions(inbox: dev.dickey.hearth.data.InboxRepository, onMenu: () -> Unit = {}, onOpen: (InboxItem) -> Unit = {}, onMore: () -> Unit = {}, clock: () -> Long = { System.currentTimeMillis() }, onAnswer: (InboxItem, String) -> Unit = { _, _ -> }, onWrite: (InboxItem) -> Unit = {}, onAlways: (InboxItem) -> Unit = {}) = InboxActions(
    onMenu = onMenu, onOpen = onOpen,
    onAllow = { inbox.answer(it, true) }, onDeny = { inbox.answer(it, false) }, onAlways = onAlways,
    onSettle = { inbox.put(it, null, InboxLogic.heldLabel(null, clock())) },
    onSnooze = { item, c -> inbox.put(item, c.until, InboxLogic.heldLabel(c.until, clock())) },
    onWake = { inbox.wake(it) }, onUndo = { inbox.undo() },
    onRetry = { inbox.retry() }, onMore = onMore, onNoteSeen = { inbox.noteSeen() }, onAnswer = onAnswer, onWrite = onWrite,
)

/**
 * One list of the chats that want something from the person, for one profile. Nothing here decides: [InboxLogic] does.
 * [snoozing] opens the snooze sheet for that row at once (screenshots). [covered] = something of the app lies over the page
 * (the drawer): what comes out from under it is new to the person, like a row that moved. [landed] = when a finger came down,
 * on the clock of [uptime]: a busy app hears of it later.
 */
@Composable
fun InboxScreen(
    state: InboxState, connected: Boolean, notSent: List<ChatSummary>, now: Long, a: InboxActions,
    zone: ZoneId = ZoneId.systemDefault(), uptime: () -> Long = { android.os.SystemClock.uptimeMillis() }, landed: (PointerInputChange) -> Long = { it.uptimeMillis },
    snoozing: String? = null, covered: Boolean = false,
) {
    // Another profile is another page: no row, finger or sheet of the one before is carried over.
    androidx.compose.runtime.key(state.profile) { InboxPage(state, connected, notSent, now, a, zone, uptime, landed, snoozing, covered) }
}

@Composable
private fun InboxPage(state: InboxState, connected: Boolean, notSent: List<ChatSummary>, now: Long, a: InboxActions, zone: ZoneId, uptime: () -> Long, landed: (PointerInputChange) -> Long, snoozing: String?, covered: Boolean) {
    val c = Hearth.colors
    val offline = state.offline || !connected
    val rows = remember(state.items, state.profile, state.expired, notSent, now, zone, state.skew) { InboxLogic.rows(state.items, state.profile, state.expired, notSent, now, zone, state.skew) }
    val latest = remember(rows, state.list?.counts, state.list?.more) { InboxLogic.entries(rows, state.list?.counts ?: dev.dickey.hearth.data.InboxCounts(), state.list?.more == true) }
    val keeper = remember { RowKeeper() }
    var touching by remember { mutableStateOf(false) }
    val entries = keeper.show(latest, touching)
    var snoozeFor by remember { mutableStateOf(snoozing) }
    val window = LocalWindowInfo.current
    // What lies over the rows: the drawer, a sheet, another window.
    val taps = Taps(uptime, landed) { Triple(covered, snoozeFor != null, window.isWindowFocused) }
    Column(Modifier.fillMaxSize().background(c.background).testTag("inbox")) {
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTap(HIcons.Menu, "Menu", c.text, a.onMenu)
            Text("Inbox", style = HearthType.title, color = c.text, maxLines = 1)
        }
        if (offline && state.list != null) ConnectionLine("Offline")
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                state.list == null && state.asked && offline -> StateBlock("Couldn't reach the server", action = "Try again", onAction = a.onRetry)
                state.list == null -> QuietRing()
                entries.isEmpty() -> StateBlock("Nothing waiting")
                else -> LazyColumn(
                    // Any finger on the list holds the rows where they are. Nothing is consumed: taps and swipes still reach the rows.
                    Modifier.fillMaxSize().pointerInput(Unit) { awaitPointerEventScope { while (true) { val e = awaitPointerEvent(PointerEventPass.Initial); touching = e.changes.any { it.pressed } } } },
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    itemsIndexed(entries, key = { _, e -> e.key }) { i, e ->
                        // A section is a group: its rows from one label to the next.
                        val part = if (e is InboxEntry.Header) Modifier else Modifier.padding(horizontal = GROUP_SIDE).groupPart(i == 0 || entries[i - 1] is InboxEntry.Header, i == entries.lastIndex || entries[i + 1] is InboxEntry.Header)
                        when (e) {
                            is InboxEntry.Header -> GroupLabel(e.text)
                            is InboxEntry.More -> GroupRow("More", part, onClick = a.onMore)
                            is InboxEntry.Line -> {
                                val row = e.row
                                Box(part) {
                                    SwipeRow(row, enabled = !offline, onSwipe = { s ->
                                        when (s) { Swipe.Settle -> a.onSettle(row.item); Swipe.Snooze -> snoozeFor = row.key; Swipe.Wake -> a.onWake(row.item) }
                                    }) {
                                        RowView(row, online = !offline, busy = row.key in state.answering, taps = taps, a = a)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val held = state.held
        if (held != null) Bar(held.label, "Undo", a.onUndo)
        else state.note?.let { n ->
            LaunchedEffect(n) { delay(2200); a.onNoteSeen() }
            Bar(n, null) {}
        }
    }
    snoozeFor?.let { key ->
        val row = rows.firstOrNull { it.key == key }
        if (row == null) snoozeFor = null
        else SnoozeSheet(InboxLogic.snoozeChoices(now, zone), onPick = { snoozeFor = null; a.onSnooze(row.item, it) }, onDismiss = { snoozeFor = null })
    }
}

/** Nothing for 300 ms, then a quiet ring. Never a word. */
@Composable
private fun QuietRing() {
    var late by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(300); late = true }
    if (late) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp).testTag("inbox-loading"), color = Hearth.colors.textSecondary, strokeWidth = 2.dp) }
}

/** The line at the bottom after a settle or snooze, with Undo; or one short note. */
@Composable
private fun Bar(text: String, action: String?, onAction: () -> Unit) {
    val c = Hearth.colors
    Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp).fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).background(c.raised).padding(start = 16.dp).testTag("inbox-bar"), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = HearthType.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (action != null) Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onAction).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) { Text(action, style = HearthType.label, color = c.accentText) }
        else Spacer(Modifier.width(16.dp))
    }
}

@Composable
private fun SnoozeSheet(choices: List<SnoozeChoice>, onPick: (SnoozeChoice) -> Unit, onDismiss: () -> Unit) {
    HSheet(onDismiss) { SnoozeChoices(choices, onPick) }
}

/** What the snooze sheet holds: the title and one row per choice, the time at the right. */
@Composable
fun SnoozeChoices(choices: List<SnoozeChoice>, onPick: (SnoozeChoice) -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Text("Snooze", style = HearthType.sectionTitle, color = c.text, modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp))
        Group(Modifier.padding(horizontal = GROUP_SIDE)) { choices.forEach { ch -> GroupRow(ch.label, value = ch.at, onClick = { onPick(ch) }, chevron = false) } }
    }
}

/**
 * A row that can be swiped to settle, snooze or wake. A row with no swipe (an approval, a row the app does not know, any row
 * while offline) still takes the sideways drag and does nothing with it: a swipe is never a tap, not on the row and not on a
 * button of it.
 */
@Composable
private fun SwipeRow(row: InboxRow, enabled: Boolean, onSwipe: (Swipe) -> Unit, content: @Composable () -> Unit) {
    val right = row.swipeRight.takeIf { enabled }; val left = row.swipeLeft.takeIf { enabled }
    val c = Hearth.colors
    var x by remember { mutableFloatStateOf(0f) }
    var width by remember { mutableIntStateOf(0) }
    val drag = rememberDraggableState { d -> x = (x + d).coerceIn(if (left != null) -width.toFloat() else 0f, if (right != null) width.toFloat() else 0f) }
    Box(Modifier.fillMaxWidth().background(if (x != 0f) c.track else Color.Transparent).onSizeChanged { width = it.width }) {
        if (x > 0f && right != null) Row(Modifier.matchParentSize().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HIcon(HIcons.Check, null, c.accentText, size = 18.dp)
            Text(right.label, style = HearthType.label, color = c.accentText)
        }
        if (x < 0f && left != null) Row(Modifier.matchParentSize().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            Text(left.label, style = HearthType.label, color = c.textSecondary)
            HIcon(HIcons.Clock, null, c.textSecondary, size = 18.dp)
        }
        Box(
            Modifier.offset { IntOffset(x.roundToInt(), 0) }.background(c.surface).draggable(
                drag, Orientation.Horizontal,
                onDragStopped = { v ->
                    val far = width * 0.35f
                    val hit = when { x > far || (x > 0f && v > 1500f) -> right; x < -far || (x < 0f && v < -1500f) -> left; else -> null }
                    if (hit != null) { onSwipe(hit); x = 0f } else animate(x, 0f) { value, _ -> x = value }
                },
            ),
        ) { content() }
    }
}

/** [Taps.target] for a row: the rest of the item (a preview, a time) may change meanwhile, [act] gets it as it is then. */
@Composable
private fun Taps.target(item: InboxItem, what: Any, command: Whole? = null, act: (InboxItem) -> Unit): Target = target(what, command) { act(item) }

@Composable
private fun RowView(row: InboxRow, online: Boolean, busy: Boolean, taps: Taps, a: InboxActions) {
    val c = Hearth.colors
    val open = taps.target(row.item, row.item.chat.id, act = a.onOpen)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).then(open.modifier).rowTap(open.onClick, onClickLabel = "Open", role = null).padding(horizontal = 16.dp, vertical = 8.dp).testTag("inbox-row-" + row.key),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.padding(top = 4.dp).size(16.dp), contentAlignment = Alignment.Center) {
            when (row.kind) {
                RowKind.Approval, RowKind.NotSent, RowKind.Question, RowKind.Reminder, RowKind.Unknown -> Dot(c.warning)
                RowKind.Failed -> Dot(c.error)
                RowKind.Working -> CircularProgressIndicator(Modifier.size(12.dp), color = c.accentText, trackColor = c.track, strokeWidth = 2.dp)
                RowKind.Done -> Dot(c.accentText)
                RowKind.Snoozed -> HIcon(HIcons.Clock, null, c.textMuted, size = 16.dp)
            }
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(row.title, style = HearthType.rowTitle.copy(fontWeight = if (row.strong) FontWeight.SemiBold else FontWeight.Normal), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (row.time.isNotEmpty()) Text(row.time, style = HearthType.caption, color = c.textMuted, maxLines = 1)
            }
            if (row.second.isNotEmpty()) Text(row.second, style = HearthType.body, color = if (row.kind == RowKind.Failed) c.error else if (row.kind == RowKind.Question || row.kind == RowKind.Reminder) c.text else c.textSecondary, maxLines = if (row.kind == RowKind.Question || row.kind == RowKind.Reminder) 8 else 1, overflow = TextOverflow.Ellipsis)
            if (row.kind == RowKind.Approval) ApprovalPart(row, online, busy, taps, a)
            if (row.kind == RowKind.Question) QuestionPart(row, online, busy, taps, a)
            if (row.kind == RowKind.Unknown) Buttons { val t = taps.target(row.item, row.item.chat.id, act = a.onOpen); PillButton("Open", quiet = true, enabled = true, onClick = t.onClick, modifier = Modifier.weight(1f).testTag("open-" + row.key).then(t.modifier)); Spacer(Modifier.weight(1f)) }
        }
    }
}

/**
 * The exact text that runs, and what may be done about it from here. A text longer than the row's lines fades at the
 * bottom and says how many more there are, measured at the row's own width and font size; Allow works at once. Text that is not
 * whole gets Open instead. Allow does nothing once its text has been scrolled out of view altogether.
 */
@Composable
private fun ApprovalPart(row: InboxRow, online: Boolean, busy: Boolean, taps: Taps, a: InboxActions) {
    val c = Hearth.colors
    val approval = row.item.approval ?: return
    val shown = remember(approval.detail) { InboxLogic.shown(approval) }
    val measurer = rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val command = remember { Whole() }
    var inView by remember { mutableStateOf(true) }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        val inner = (constraints.maxWidth - with(density) { 24.dp.roundToPx() }).coerceAtLeast(1)
        val text = remember(shown, inner, measurer) { if (shown.isEmpty()) null else measurer.measure(shown, HearthType.code, constraints = Constraints(maxWidth = inner)) }
        val offer = InboxLogic.offer(approval)
        val lines = InboxLogic.lines(approval)
        val below = if (offer == Offer.Whole) ((text?.lineCount ?: 0) - lines).coerceAtLeast(0) else 0
        Column(Modifier.fillMaxWidth()) {
            if (shown.isNotEmpty()) Text(
                shown, style = HearthType.code, color = c.text, maxLines = lines, overflow = if (below > 0) TextOverflow.Clip else TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().onPlaced { command.at = it }.onGloballyPositioned { inView = command.look() }.clip(RoundedCornerShape(8.dp)).background(c.block).bottomFade(below > 0, c.block).padding(12.dp).testTag("approval-text-" + row.key),
            )
            if (below > 0) Text(ApprovalText.more(below), style = HearthType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
            if (offer == Offer.Part) Text(InboxLogic.PART_HINT, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
            if (row.expired) Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) { Text("Expired", style = HearthType.label, color = c.textSecondary) }
            else Buttons {
                val asked = remember(row.item.chat.id, approval.id, approval.detail) { Triple(row.item.chat.id, approval.id, approval.detail) }
                val deny = taps.target(row.item, asked, act = a.onDeny)
                PillButton("Deny", quiet = true, enabled = online && !busy, onClick = deny.onClick, modifier = Modifier.weight(1f).testTag("deny-" + row.key).then(deny.modifier))
                if (offer == Offer.Whole) { val t = taps.target(row.item, asked, command = command, act = a.onAllow); PillButton("Allow", enabled = online && !busy && inView, onClick = t.onClick, modifier = Modifier.weight(1f).testTag("allow-" + row.key).then(t.modifier)) }
                else { val t = taps.target(row.item, row.item.chat.id, act = a.onOpen); PillButton("Open", quiet = true, enabled = true, onClick = t.onClick, modifier = Modifier.weight(1f).testTag("open-" + row.key).then(t.modifier)) }
            }
            // The card's rule: a longer request says how many more lines there are and holds nothing up.
            if (!row.expired && InboxLogic.mayAlways(approval)) Buttons {
                val asked = remember(row.item.chat.id, approval.id, approval.detail, approval.connector) { listOf(row.item.chat.id, approval.id, approval.detail, approval.connector) }
                val t = taps.target(row.item, asked, command = command, act = a.onAlways)
                PillButton("Always allow", quiet = true, enabled = online && !busy && inView, onClick = t.onClick, modifier = Modifier.weight(1f).testTag("always-" + row.key).then(t.modifier))
            }
        }
    }
}

/** The question's answers, one under the other, and the way to say something else. A tap answers once: the pills go grey until the server has it. */
@Composable
private fun QuestionPart(row: InboxRow, online: Boolean, busy: Boolean, taps: Taps, a: InboxActions) {
    val q = row.item.question ?: return
    Column(Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(top = 4.dp)) {
        q.answers.forEachIndexed { i, label ->
            androidx.compose.runtime.key(q.id, label) {
                val t = taps.target(row.item, q.id to label) { a.onAnswer(it, label) }
                PillButton(dev.dickey.hearth.feature.chat.ApprovalText.visible(label), quiet = true, enabled = online && !busy, onClick = t.onClick, modifier = Modifier.fillMaxWidth().testTag("answer-$i-" + row.key).then(t.modifier))
            }
        }
        val t = taps.target(row.item, q.id, act = a.onWrite)
        PillButton(dev.dickey.hearth.feature.chat.QuestionText.ELSE, t.onClick, Modifier.fillMaxWidth().testTag("write-" + row.key).then(t.modifier), quiet = true)
    }
}

@Composable
private fun Buttons(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) =
    Row(Modifier.widthIn(max = 260.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = content)
