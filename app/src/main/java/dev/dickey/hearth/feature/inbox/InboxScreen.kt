package dev.dickey.hearth.feature.inbox

import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.InboxItem
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.InboxState
import dev.dickey.hearth.ui.components.ConnectionLine
import dev.dickey.hearth.ui.components.Dot
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.ZoneId
import kotlin.math.roundToInt

class InboxActions(
    val onMenu: () -> Unit = {}, val onOpen: (InboxItem) -> Unit = {},
    val onAllow: (InboxItem) -> Unit = {}, val onDeny: (InboxItem) -> Unit = {},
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
            onWrite = { container.writeIn.value = it.chat.id; onOpenChat(it.chat.id) }),
    )
}

/** The drawer's Inbox row. Null on a server without the Inbox: the drawer is then exactly the one from before. [notSent] = this phone's own rows, which the server does not count. */
fun drawerInbox(state: InboxState, current: Boolean, notSent: Int = 0, onOpen: () -> Unit): dev.dickey.hearth.feature.shell.DrawerInbox? =
    if (state.available) dev.dickey.hearth.feature.shell.DrawerInbox(state.needsYou + notSent, current, onOpen) else null

/** What the rows do, on the app's own Inbox. The one place a tap or swipe becomes a call. */
fun inboxActions(inbox: dev.dickey.hearth.data.InboxRepository, onMenu: () -> Unit = {}, onOpen: (InboxItem) -> Unit = {}, onMore: () -> Unit = {}, clock: () -> Long = { System.currentTimeMillis() }, onAnswer: (InboxItem, String) -> Unit = { _, _ -> }, onWrite: (InboxItem) -> Unit = {}) = InboxActions(
    onMenu = onMenu, onOpen = onOpen,
    onAllow = { inbox.answer(it, true) }, onDeny = { inbox.answer(it, false) },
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
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val room = constraints.maxHeight
            when {
                state.list == null && state.asked && offline -> StateBlock("Couldn't reach the server", action = "Try again", onAction = a.onRetry)
                state.list == null -> QuietRing()
                entries.isEmpty() -> StateBlock("Nothing waiting")
                else -> LazyColumn(
                    // Any finger on the list holds the rows where they are. Nothing is consumed: taps and swipes still reach the rows.
                    Modifier.fillMaxSize().pointerInput(Unit) { awaitPointerEventScope { while (true) { val e = awaitPointerEvent(PointerEventPass.Initial); touching = e.changes.any { it.pressed } } } },
                    contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 16.dp),
                ) {
                    items(entries, key = { it.key }) { e ->
                        when (e) {
                            is InboxEntry.Header -> Text(e.text.uppercase(), style = HearthType.settingsLabel, color = c.textMuted, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 4.dp))
                            is InboxEntry.More -> Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = a.onMore).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Spacer(Modifier.width(20.dp))
                                Text("More", style = HearthType.rowTitle, color = c.textSecondary, modifier = Modifier.weight(1f))
                                HIcon(HIcons.Chevron, null, c.textMuted, size = 18.dp)
                            }
                            is InboxEntry.Line -> {
                                val row = e.row
                                SwipeRow(row, enabled = !offline, onSwipe = { s ->
                                    when (s) { Swipe.Settle -> a.onSettle(row.item); Swipe.Snooze -> snoozeFor = row.key; Swipe.Wake -> a.onWake(row.item) }
                                }) {
                                    RowView(row, room, online = !offline, busy = row.key in state.answering, taps = taps, a = a)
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

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun SnoozeSheet(choices: List<SnoozeChoice>, onPick: (SnoozeChoice) -> Unit, onDismiss: () -> Unit) {
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Hearth.colors.raised) { SnoozeChoices(choices, onPick) }
}

/** What the snooze sheet holds: the title and one row per choice, the time at the right. */
@Composable
fun SnoozeChoices(choices: List<SnoozeChoice>, onPick: (SnoozeChoice) -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Text("Snooze", style = HearthType.sectionTitle, color = c.text, modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp))
        choices.forEach { ch ->
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button) { onPick(ch) }.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(ch.label, style = HearthType.rowTitle, color = c.text, modifier = Modifier.weight(1f))
                Text(ch.at, style = HearthType.body, color = c.textMuted)
            }
        }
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
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (x != 0f) c.raised else Color.Transparent).onSizeChanged { width = it.width }) {
        if (x > 0f && right != null) Row(Modifier.matchParentSize().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HIcon(HIcons.Check, null, c.accentText, size = 18.dp)
            Text(right.label, style = HearthType.label, color = c.accentText)
        }
        if (x < 0f && left != null) Row(Modifier.matchParentSize().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            Text(left.label, style = HearthType.label, color = c.textSecondary)
            HIcon(HIcons.Clock, null, c.textSecondary, size = 18.dp)
        }
        Box(
            Modifier.offset { IntOffset(x.roundToInt(), 0) }.background(c.background).draggable(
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

/** What the [TapGuard]s of the page share: the clock, and what lies over the rows now. */
private class Taps(val uptime: () -> Long, val landed: (PointerInputChange) -> Long, val over: () -> Any)

/** A tap target of a row: [modifier] goes before its `clickable`, [onClick] into it. */
private class Target(val modifier: Modifier, val onClick: () -> Unit)

/** Where the command of a row is. */
private class Whole {
    var at: LayoutCoordinates? = null
    /** All of it is in view: nothing is cut off by the list it scrolls in. As [look] last found it. */
    var inView = false
        private set
    /** Not while composing: there it would be the place from the layout before. */
    fun look(): Boolean {
        val p = at?.takeIf { it.isAttached }
        val seen = p?.boundsInWindow()
        inView = p != null && seen != null && seen.height > p.size.height - 1f && seen.width > p.size.width - 1f
        return inView
    }
}

/**
 * [act] gets the item, if [what] the tap acts on is what was drawn under the finger when it went down and had been there for a
 * moment; else nothing happens. The rest of the item (a preview, a time) may change meanwhile. [command] = what has to be in view for it.
 */
@Composable
private fun Taps.target(item: InboxItem, what: Any, command: Whole? = null, act: (InboxItem) -> Unit): Target {
    val guard = remember { TapGuard<Any>() }
    // Looked at when it is drawn and again when a finger comes down: what lies over the rows can go in between.
    val see = { guard.shown(Triple(what, over(), command?.inView), uptime()) }
    see()
    // Not read while composing: that would compose again for every new [see], without end.
    val latest by rememberUpdatedState(see)
    val look = { command?.look(); latest() }
    val time by rememberUpdatedState(uptime)
    val cameDown by rememberUpdatedState(landed)
    val modifier = Modifier.onGloballyPositioned { look(); guard.place(it.positionInWindow() to it.boundsInWindow(), time()) }.pointerInput(guard) {
        awaitPointerEventScope {
            while (true) {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                e.changes.firstOrNull { it.changedToDownIgnoreConsumed() }?.let { look(); guard.down(cameDown(it)) }
                // The click itself comes between the two passes.
                if (e.changes.none { it.pressed }) { awaitPointerEvent(PointerEventPass.Final); guard.up() }
            }
        }
    }
    return Target(modifier) { look(); if (guard.tapped(time()) != null && command?.inView != false) act(item) }
}

@Composable
private fun RowView(row: InboxRow, room: Int, online: Boolean, busy: Boolean, taps: Taps, a: InboxActions) {
    val c = Hearth.colors
    val open = taps.target(row.item, row.item.chat.id, act = a.onOpen)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp)).then(open.modifier).clickable(onClickLabel = "Open", onClick = open.onClick).padding(horizontal = 12.dp, vertical = 8.dp).testTag("inbox-row-" + row.key),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.padding(top = 4.dp).size(16.dp), contentAlignment = Alignment.Center) {
            when (row.kind) {
                RowKind.Approval, RowKind.NotSent, RowKind.Question, RowKind.Unknown -> Dot(c.warning)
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
            if (row.second.isNotEmpty()) Text(row.second, style = HearthType.body, color = if (row.kind == RowKind.Failed) c.error else if (row.kind == RowKind.Question) c.text else c.textSecondary, maxLines = if (row.kind == RowKind.Question) 8 else 1, overflow = TextOverflow.Ellipsis)
            if (row.kind == RowKind.Approval) ApprovalPart(row, room, online, busy, taps, a)
            if (row.kind == RowKind.Question) QuestionPart(row, online, busy, taps, a)
            if (row.kind == RowKind.Unknown) Buttons { val t = taps.target(row.item, row.item.chat.id, act = a.onOpen); Pill("Open", filled = false, enabled = true, onClick = t.onClick, modifier = Modifier.weight(1f).testTag("open-" + row.key).then(t.modifier)); Spacer(Modifier.weight(1f)) }
        }
    }
}

/**
 * The exact text that runs, and what may be done about it from here. Allow is drawn only when the whole text is on the row:
 * it is measured at the row's own width and font size, and a text that would be cut gets Open instead. So does one that is too
 * tall to be seen together with its button in [room], the height of the list. Allow works only while all of the text is in view.
 */
@Composable
private fun ApprovalPart(row: InboxRow, room: Int, online: Boolean, busy: Boolean, taps: Taps, a: InboxActions) {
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
        // The text with its padding, and the button under it.
        val fits = text == null || text.size.height + with(density) { (24.dp + 48.dp).roundToPx() } <= room
        // What was drawn has the last word: text that did not fit after all is never beside Allow.
        var cut by remember(shown, inner) { mutableStateOf(false) }
        val offer = if (cut) Offer.Part else InboxLogic.offer(approval, text?.lineCount, fits)
        Column(Modifier.fillMaxWidth()) {
            if (shown.isNotEmpty()) Text(
                shown, style = HearthType.code, color = c.text, maxLines = if (offer == Offer.Whole) InboxLogic.WHOLE_LINES else InboxLogic.PART_LINES, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (offer == Offer.Whole && it.hasVisualOverflow) cut = true },
                modifier = Modifier.fillMaxWidth().onPlaced { command.at = it }.onGloballyPositioned { inView = command.look() }.clip(RoundedCornerShape(8.dp)).background(c.raised).padding(12.dp).testTag("approval-text-" + row.key),
            )
            if (offer == Offer.Part) Text(InboxLogic.PART_HINT, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp))
            if (row.expired) Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) { Text("Expired", style = HearthType.label, color = c.textSecondary) }
            else Buttons {
                val asked = remember(row.item.chat.id, approval.id, approval.detail) { Triple(row.item.chat.id, approval.id, approval.detail) }
                val deny = taps.target(row.item, asked, act = a.onDeny)
                Pill("Deny", filled = false, enabled = online && !busy, onClick = deny.onClick, modifier = Modifier.weight(1f).testTag("deny-" + row.key).then(deny.modifier))
                if (offer == Offer.Whole) { val t = taps.target(row.item, asked, command = command, act = a.onAllow); Pill("Allow", filled = true, enabled = online && !busy && inView, onClick = t.onClick, modifier = Modifier.weight(1f).testTag("allow-" + row.key).then(t.modifier)) }
                else { val t = taps.target(row.item, row.item.chat.id, act = a.onOpen); Pill("Open", filled = false, enabled = true, onClick = t.onClick, modifier = Modifier.weight(1f).testTag("open-" + row.key).then(t.modifier)) }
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
                Pill(dev.dickey.hearth.feature.chat.ApprovalText.visible(label), filled = false, enabled = online && !busy, onClick = t.onClick, modifier = Modifier.fillMaxWidth().testTag("answer-$i-" + row.key).then(t.modifier))
            }
        }
        val t = taps.target(row.item, q.id, act = a.onWrite)
        Box(Modifier.testTag("write-" + row.key).then(t.modifier).heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = t.onClick).padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
            Text(dev.dickey.hearth.feature.chat.QuestionText.ELSE, style = HearthType.label, color = Hearth.colors.accentText)
        }
    }
}

@Composable
private fun Buttons(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) =
    Row(Modifier.widthIn(max = 260.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = content)

/** A 34 dp pill in a 48 dp target: filled with the accent for the one thing that acts, outlined otherwise. Greyed in place when it cannot be used. */
@Composable
private fun Pill(label: String, filled: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    val shape = RoundedCornerShape(17.dp)
    Box(modifier.heightIn(min = 48.dp).alpha(if (enabled) 1f else 0.4f).clip(shape).clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = 34.dp).clip(shape).then(if (filled) Modifier.background(c.accent) else Modifier.border(1.dp, c.track, shape)),
            contentAlignment = Alignment.Center,
        ) { Text(label, style = HearthType.label, color = if (filled) c.onAccent else c.text, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) }
    }
}
