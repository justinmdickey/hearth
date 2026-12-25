package dev.dickey.hearth.feature.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.LayoutState
import dev.dickey.hearth.feature.chat.UiStill
import dev.dickey.hearth.feature.inbox.InboxLogic
import dev.dickey.hearth.feature.inbox.InboxRow
import dev.dickey.hearth.feature.inbox.InboxSection
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.feature.inbox.RowKind
import dev.dickey.hearth.feature.live.LiveFoot
import dev.dickey.hearth.feature.live.LiveLine
import dev.dickey.hearth.feature.live.LiveLogic
import dev.dickey.hearth.feature.live.LiveMenu
import dev.dickey.hearth.feature.live.LiveState
import dev.dickey.hearth.feature.live.LookAtLives
import dev.dickey.hearth.feature.live.liveRoute
import dev.dickey.hearth.feature.live.rememberNow
import dev.dickey.hearth.feature.projects.ProjectGroupRow
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.feature.shell.Snack
import dev.dickey.hearth.feature.shell.whenLabel
import dev.dickey.hearth.model.Project
import dev.dickey.hearth.net.LinkState
import dev.dickey.hearth.ui.components.Dot
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.GroupLabel
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.buttonLine
import dev.dickey.hearth.ui.components.rowTap
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** What Home draws from: the layout, and the app's own lists. A list is null when the server has none of it. */
data class HomeUi(
    val state: LayoutState = LayoutState(),
    val inbox: List<InboxRow>? = null, val needsYou: Int = 0, val projects: List<Project>? = null, val chats: List<ChatSummary> = emptyList(),
    val now: Long = 0L, val today: LocalDate = LocalDate.now(),
    val connected: Boolean = true, /** The live cards being read because the person asked. */ val reading: Set<String> = emptySet(),
)

class HomeActions(
    val onPrompt: (String) -> Unit = {}, val onInbox: (InboxRow) -> Unit = {}, val onAllInbox: () -> Unit = {}, val onProject: (Project) -> Unit = {}, val onAllProjects: () -> Unit = {},
    val onChat: (ChatSummary) -> Unit = {}, val onReset: () -> Unit = {},
    /** Reads a live card now, and opens the page with its switch. Null = this server has none. */
    val onRefresh: ((String) -> Unit)? = null, val onLiveCards: () -> Unit = {},
    /** This layout is about to be drawn, and has been. */
    val onDrawing: (LayoutState) -> Unit = {}, val onDrawn: (LayoutState) -> Unit = {},
)

/** The line for a layout that could not be shown. With an older one in its place it is only the newest that is missing. */
fun homeProblem(s: LayoutState): String? = if (!s.notice) null else if (s.shown != null) LayoutLogic.BROKEN_NEW else LayoutLogic.BROKEN

/** Goes back to the standard layout, at once, and offers to take that back. */
fun resetHome(container: AppContainer) {
    val was = container.layout.reset() ?: return
    container.snacks.tryEmit(Snack(LayoutLogic.WAS_RESET, undo = { container.layout.back(was) { line -> container.snacks.tryEmit(Snack(line)) } }))
}

/** Home as the assistant laid it out, in place of the empty new chat. */
@Composable
fun HomeRoute(container: AppContainer, state: LayoutState, onPrompt: (String) -> Unit, onOpenChat: (String, Boolean) -> Unit, onOpenProject: (Project) -> Unit, go: (String) -> Unit) {
    val profiles by container.profiles.state.collectAsState()
    val latest by container.inbox.state.collectAsState()
    val questions by container.questions.state.collectAsState()
    val projects by container.projects.state.collectAsState()
    val chats by container.chatIndex.chats.collectAsState()
    val link by container.client.state.collectAsState()
    val sent by container.sendLedger.changes.collectAsState()
    val lives by container.lives.state.collectAsState()
    val now = rememberNow()
    val connected = link is LinkState.Connected
    LookAtLives(container, profiles.active.takeIf { projects.features.widgets && connected && state.shown?.sections.orEmpty().any { it is HomeSection.Card && it.live != null } })
    val scope = container.scope

    val inbox = InboxLogic.withQuestions(latest.of(profiles.active), questions)
    val notSent = remember(sent, link) { container.sendLedger.notSentChats(container.client.address) }.let { InboxLogic.notSent(it, chats, inbox) }
    HomeContent(
        HomeUi(
            state,
            inbox = if (!inbox.available) null else InboxLogic.rows(inbox.items, inbox.profile, inbox.expired, notSent, now, skew = inbox.skew).filter { it.section != InboxSection.Snoozed },
            needsYou = inbox.needsYou + notSent.size,
            projects = if (projects.available) ProjectLogic.order(projects.projects.filter { !it.archived }) else null,
            chats = LayoutLogic.recent(chats), now = now, today = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate(),
            connected = connected, reading = lives.reading,
        ),
        HomeActions(
            onPrompt = onPrompt, onInbox = { onOpenChat(it.item.chat.id, true) }, onAllInbox = { go("inbox") }, onProject = onOpenProject, onAllProjects = { go("projects") },
            onChat = { onOpenChat(it.id, false) }, onReset = { resetHome(container) },
            onRefresh = if (!projects.features.widgets) null else ({ id -> profiles.active?.let { p -> scope.launch { container.lives.refresh(p, id)?.let { container.snacks.tryEmit(Snack(it)) } } } }),
            onLiveCards = { profiles.active?.let { go(liveRoute(it)) } },
            onDrawing = container.layout::drawing, onDrawn = container.layout::drawn,
        ),
        Modifier.fillMaxSize(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeContent(ui: HomeUi, a: HomeActions, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    val clock = LocalTapClock.current
    val touch = remember { HomeTouch() }
    val u = touch.hold(ui)
    val state = u.state
    val problem = homeProblem(state)
    // Written down before anything of this layout is measured, and taken away once two frames of it have been drawn.
    remember(state.rev, state.layout, state.profile) { if (state.shown != null) a.onDrawing(state) }
    LaunchedEffect(state.rev, state.layout, state.profile) { withFrameNanos { }; withFrameNanos { }; a.onDrawn(state) }
    DisposableEffect(state.rev, state.layout, state.profile) { onDispose { a.onDrawn(state) } }
    SideEffect { touch.drawn(u, clock.uptime()) }
    var menu by rememberSaveable { mutableStateOf<String?>(null) }
    fun tap(act: () -> Unit): () -> Unit = { if (touch.counts) act() }
    BoxWithConstraints(modifier.touched(touch, clock)) {
        val page = maxHeight
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = page).padding(vertical = 16.dp).testTag("home"), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(56.dp).clip(CircleShape).background(c.accentMuted), contentAlignment = Alignment.Center) { Text("H", style = HearthType.sectionTitle, color = c.accentText) }
            if (problem != null) {
                Text(problem, style = HearthType.body, color = c.textSecondary, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = GROUP_SIDE + 16.dp).padding(top = 16.dp))
                PillButton("Reset", tap(a.onReset), quiet = true)
            }
            state.shown?.sections.orEmpty().forEach { s ->
                when (s) {
                    is HomeSection.Actions -> FlowRow(Modifier.padding(horizontal = GROUP_SIDE).padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                        s.items.forEach { Shortcut(it, tap { a.onPrompt(it.prompt) }) }
                    }
                    is HomeSection.Card -> HearthCard(s, LiveNow(u.now, u.connected, u.reading), if (a.onRefresh != null) tap { menu = s.id } else null)
                    is HomeSection.Inbox -> u.inbox?.let { rows ->
                        GroupLabel(if (u.needsYou > 0) "Inbox · ${u.needsYou}" else "Inbox", Modifier.fillMaxWidth().semantics { heading() })
                        Group(Modifier.padding(horizontal = GROUP_SIDE).fillMaxWidth()) {
                            if (rows.isEmpty()) GroupRow("Nothing needs you", titleColor = c.textSecondary)
                            rows.take(s.limit).forEach { r -> InboxLine(r, tap { a.onInbox(r) }) }
                            if (rows.size > s.limit) GroupRow("Open Inbox", titleColor = c.textSecondary, onClick = tap(a.onAllInbox))
                        }
                    }
                    is HomeSection.Projects -> u.projects?.takeIf { it.isNotEmpty() }?.let { all ->
                        GroupLabel("Projects", Modifier.fillMaxWidth().semantics { heading() })
                        Group(Modifier.padding(horizontal = GROUP_SIDE).fillMaxWidth()) {
                            all.take(s.limit).forEach { p -> ProjectGroupRow(p, u.now, u.today, tap { a.onProject(p) }) }
                            if (all.size > s.limit) GroupRow("All projects", titleColor = c.textSecondary, onClick = tap(a.onAllProjects))
                        }
                    }
                    is HomeSection.Chats -> if (u.chats.isNotEmpty()) {
                        GroupLabel("Recent chats", Modifier.fillMaxWidth().semantics { heading() })
                        Group(Modifier.padding(horizontal = GROUP_SIDE).fillMaxWidth()) {
                            u.chats.take(s.limit).forEach { chat ->
                                GroupRow(chat.title, titleLines = 1, titleStyle = HearthType.rowTitle.copy(fontWeight = if (chat.unread) FontWeight.Bold else FontWeight.Normal), value = if (chat.running) "Working" else whenLabel(chat.lastAt, u.today), valueColor = if (chat.running) c.accentText else null, onClick = tap { a.onChat(chat) })
                            }
                        }
                    }
                }
            }
        }
    }
    (state.shown?.sections?.firstOrNull { it is HomeSection.Card && it.id == menu } as? HomeSection.Card)?.let { s -> LiveSheet(s, a.onRefresh, a.onLiveCards) { menu = null } }
}

/** What can be done with the live card that was tapped. [onRefresh] null = nothing reads it now. */
@Composable
fun LiveSheet(s: HomeSection.Card, onRefresh: ((String) -> Unit)?, onLiveCards: () -> Unit, onDismiss: () -> Unit) {
    val live = s.live ?: return
    HSheet(onDismiss) { LiveMenu(s.title, if (live.state == LiveState.Off || onRefresh == null) null else ({ onDismiss(); onRefresh(live.id) })) { onDismiss(); onLiveCards() } }
}

/** 36 dp drawn in a target of 48, with a line around it. */
@Composable
private fun Shortcut(s: HomeAction, onClick: () -> Unit) {
    val c = Hearth.colors
    val shape = RoundedCornerShape(18.dp)
    Box(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(shape).rowTap(onClick, onClickLabel = "Put it in the message box"), contentAlignment = Alignment.Center) {
        Box(Modifier.heightIn(min = 36.dp).clip(shape).background(c.surface).buttonLine(shape).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
            Text(s.label, style = HearthType.label, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
    }
}

/** What the line of a live card is worked out from. [reading]: the ones being read because the person asked. [rests]: nothing reads them, their project is archived. */
data class LiveNow(val now: Long, val connected: Boolean, val reading: Set<String> = emptySet(), val rests: Boolean = false)

/** What the assistant wrote on Home or on a project's page, and that it did. Nothing in it can be tapped but the app's own line on a live one. */
@Composable
fun HearthCard(s: HomeSection.Card, at: LiveNow, onLive: (() -> Unit)?) {
    val c = Hearth.colors
    Spacer(Modifier.height(24.dp))
    Group(Modifier.padding(horizontal = GROUP_SIDE).fillMaxWidth().testTag("home-card-" + s.id)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (s.title.isNotEmpty()) Text(s.title, style = HearthType.rowTitle.copy(fontWeight = FontWeight.SemiBold), color = c.text, modifier = Modifier.semantics { heading() })
            UiStill(s.ui)
            if (s.live == null) Text(LayoutLogic.BY_HEARTH, style = HearthType.caption, color = c.textMuted)
            else LiveFoot(if (s.live.id in at.reading) LiveLine(LiveLogic.REFRESHING, false) else LiveLogic.line(s.live, at.now, at.connected, at.rests), onLive, LayoutLogic.BY_HEARTH)
        }
    }
}

/** A row of the Inbox, to open. Allow, Deny and the answers stay in the Inbox and the chat. */
@Composable
private fun InboxLine(r: InboxRow, onClick: () -> Unit) {
    val c = Hearth.colors
    GroupRow(
        r.title, second = r.second.ifEmpty { null }, value = r.time.ifEmpty { null }, titleLines = 1, onClick = onClick,
        titleStyle = HearthType.rowTitle.copy(fontWeight = if (r.strong) FontWeight.SemiBold else FontWeight.Normal), secondColor = if (r.kind == RowKind.Failed) c.error else null,
        leading = { Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) { Dot(when (r.kind) { RowKind.Failed -> c.error; RowKind.Working, RowKind.Done -> c.accentText; else -> c.warning }) } },
    )
}

/** In the chat, where the assistant changed Home or its project's page. [onUndo] null = that is another one by now. */
@Composable
fun HomeChangedCard(change: LayoutChange, onUndo: (() -> Unit)?) {
    val c = Hearth.colors
    Group(Modifier.fillMaxWidth().testTag("home-changed")) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (change.project == null) LayoutLogic.CHANGED else LayoutLogic.PAGE_CHANGED, style = HearthType.rowTitle, color = c.text)
                if (change.note.isNotEmpty()) Text(change.note, style = HearthType.body, color = c.textSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (onUndo != null) PillButton("Undo", onUndo, Modifier.padding(start = 12.dp), quiet = true)
        }
    }
}
