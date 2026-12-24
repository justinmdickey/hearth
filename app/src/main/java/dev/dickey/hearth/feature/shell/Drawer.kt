package dev.dickey.hearth.feature.shell

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.data.ChatGroups
import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.data.SearchHit
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.feature.home.MenuNow
import dev.dickey.hearth.feature.home.MenuPart
import dev.dickey.hearth.feature.home.MenuTouch
import dev.dickey.hearth.feature.home.touched
import dev.dickey.hearth.feature.inbox.LocalTapClock
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.Chevron
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.RunDot
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.rowTap
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay

/** "3:05 PM" today, "Yesterday" shortened to "Yes", a weekday or a date shortened to three letters: the little time at a row's right. */
fun whenLabel(at: Long, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): String {
    val z = Instant.ofEpochMilli(at).atZone(zone)
    val days = java.time.temporal.ChronoUnit.DAYS.between(z.toLocalDate(), today)
    if (days <= 0) { val h = z.hour; return "${(h % 12).let { if (it == 0) 12 else it }}:${"%02d".format(z.minute)} ${if (h < 12) "AM" else "PM"}" }
    if (days == 1L) return "Yesterday"
    return if (days < 7) z.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH) else z.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH) + " " + z.dayOfMonth
}

class DrawerActions(
    val onOpenChat: (id: String, messageId: String?) -> Unit = { _, _ -> },
    val onLongChat: (ChatSummary) -> Unit = {},
    val onFiles: () -> Unit = {}, val onBrain: () -> Unit = {}, val onControls: () -> Unit = {}, val onSettings: () -> Unit = {},
    /** "Try again" where the chats or the projects could not be loaded. */
    val onRetry: () -> Unit = {},
)

/** 1.29: what the drawer shows of projects. Null on a server without them: the drawer is then exactly the one from before. */
class DrawerProjects(
    val projects: List<dev.dickey.hearth.model.Project>, val currentId: String? = null, val note: String? = null, val now: Long = System.currentTimeMillis(),
    val onOpen: (dev.dickey.hearth.model.Project) -> Unit = {}, val onLong: (dev.dickey.hearth.model.Project) -> Unit = {}, val onNew: () -> Unit = {},
    /** Every chat of the profile, project chats too: what a title search looks through. */
    val allChats: List<ChatSummary>? = null,
    /** How many projects there are in all; more than are listed = an "All projects" row. */
    val total: Int = projects.size, val onAll: () -> Unit = {},
    /** Every project of the profile (the menu lists only the first few), and the archived ones once read: what a search looks through. */
    val all: List<dev.dickey.hearth.model.Project> = projects, val archived: List<dev.dickey.hearth.model.Project> = emptyList(),
    /** A search began: the archived projects are read now, so they can be found. */
    val onSearch: () -> Unit = {},
    /** Whether the projects are there: an empty list says "none yet" only when they are. */
    val listed: ListNow = ListNow.Ready,
)

/** The drawer: a search pill, Files / Brain / Controls, the chats grouped by day, and the account row (Settings) at the bottom. */
@Composable
fun DrawerPanel(
    chats: List<ChatSummary>, currentId: String?, waiting: Int, connected: Boolean, a: DrawerActions,
    /** Null = the server could not be asked. */
    search: suspend (String) -> List<SearchHit>? = { emptyList() },
    today: LocalDate = LocalDate.now(), initialQuery: String = "",
    profile: dev.dickey.hearth.feature.profiles.ProfileUi? = null, onProfile: () -> Unit = {},
    projects: DrawerProjects? = null,
    /** Chats that hold a message shown as "Not sent". */
    notSent: Set<String> = emptySet(),
    /** One line said once (a waiting message was removed because its chat is gone). */
    note: String? = null,
    /** The Inbox row, above everything else in the list. Null on a server without the Inbox: no row at all. */
    inbox: DrawerInbox? = null,
    /** The arrangement the assistant gave the menu, for the profile on screen. Without one it is the menu it always was. */
    arranged: MenuNow = MenuNow(null, null),
    listed: ListNow = ListNow.Ready,
) {
    val c = Hearth.colors
    val clock = LocalTapClock.current
    val touch = remember { MenuTouch() }
    val now = touch.hold(arranged)
    SideEffect { touch.drawn(now, clock.uptime()) }
    val menu = now.menu
    // From top to bottom. What comes after the last list stands in the row at the bottom, the rest where it is named.
    val parts = when {
        menu != null -> LayoutLogic.menuOrder(menu, if (projects != null) MenuPart.entries else listOf(MenuPart.Files, MenuPart.Brain, MenuPart.Controls, MenuPart.Chats))
        projects != null -> MenuPart.entries
        else -> listOf(MenuPart.Chats)
    }
    val lists = parts.indexOfLast { it == MenuPart.Projects || it == MenuPart.Chats } + 1
    val badge = if (waiting > 0) waiting.toString() else null
    var query by remember { mutableStateOf(initialQuery) }
    var hits by remember { mutableStateOf<List<SearchHit>>(emptyList()) }
    val searchingNow = query.isNotBlank()
    LaunchedEffect(searchingNow) { if (searchingNow) projects?.onSearch?.invoke() }
    // The words the hits belong to: until they are those typed, the search is still going on.
    var answered by remember { mutableStateOf("") }
    var searchFailed by remember { mutableStateOf(false) }
    var again by remember { mutableIntStateOf(0) }
    LaunchedEffect(query, again) {
        searchFailed = false
        if (query.isBlank()) hits = emptyList() else { delay(150); val got = search(query.trim()); hits = got.orEmpty(); searchFailed = got == null }
        answered = query
    }
    Column(Modifier.fillMaxSize().background(c.surface).touched(touch, clock, drop = true)) {
        // 1.13.1: the profile switcher, back at the top of the drawer. Hidden on a server without profiles.
        if (profile != null) Box(Modifier.padding(start = 12.dp, top = 8.dp)) { dev.dickey.hearth.feature.profiles.ProfileTitle(profile, live = false) { onProfile() } }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(c.block).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HIcon(HIcons.Search, null, c.textMuted, size = 18.dp)
            // 1.13.2: no text field exists until the row is tapped, so nothing in the drawer can take focus (and raise the keyboard) when it opens.
            var searching by remember { mutableStateOf(initialQuery.isNotEmpty()) }
            Box(Modifier.weight(1f).heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                if (!searching) {
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Search chats") { searching = true }.semantics { contentDescription = "Search chats" }, contentAlignment = Alignment.CenterStart) {
                        Text("Search", style = HearthType.rowTitle, color = c.textMuted)
                    }
                } else {
                    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                    LaunchedEffect(Unit) { if (initialQuery.isEmpty()) runCatching { focus.requestFocus() } }
                    if (query.isEmpty()) Text("Search", style = HearthType.rowTitle, color = c.textMuted)
                    BasicTextField(query, { query = it }, singleLine = true, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText), modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "Search chats" })
                }
            }
        }
        if (query.isBlank() && projects == null && menu == null) {
            Column(Modifier.padding(horizontal = 8.dp)) {
                NavRow(HIcons.File, "Files", null, a.onFiles)
                NavRow(HIcons.Book, "Brain", null, a.onBrain)
                NavRow(HIcons.Shield, "Controls", badge, a.onControls)
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 4.dp)) {
            if (query.isBlank() && note != null) item(key = "send-note") { Text(note, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) }
            if (query.isBlank()) {
                if (inbox != null) item(key = "inbox") { InboxNavRow(inbox) }
                for (part in parts.take(lists)) when (part) {
                    MenuPart.Projects -> if (projects != null) {
                        item(key = "cap-projects") { Cap("Projects") }
                        if (projects.note != null && projects.listed == ListNow.Ready) item(key = "projects-note") { Text(projects.note, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) }
                        items(projects.projects.size, key = { "project-" + projects.projects[it].id }) { i ->
                            val p = projects.projects[i]
                            dev.dickey.hearth.feature.projects.ProjectRow(p, p.id == projects.currentId, projects.now, today, { projects.onOpen(p) }, { projects.onLong(p) })
                        }
                        if (projects.total > projects.projects.size) item(key = "project-all") {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).rowTap(projects.onAll).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("All projects · ${projects.total}", style = HearthType.rowTitle, color = c.textSecondary, modifier = Modifier.weight(1f))
                                Chevron()
                            }
                        }
                        item(key = "project-new") { dev.dickey.hearth.feature.projects.NewProjectRow(projects.onNew) }
                        if (projects.total == 0 && projects.listed != ListNow.Ready) item(key = "project-wait") { Waiting(projects.listed, "Couldn\u2019t load the projects", a.onRetry) }
                        else if (projects.total == 0) item(key = "project-none") { Text("A project is a folder of code with its own chats. Add a repo, or start from an idea.", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) }
                    }
                    MenuPart.Chats -> {
                        val sections = ChatGroups.group(chats, today)
                        if (sections.isEmpty()) item { if (projects != null) Cap("Chats"); if (listed == ListNow.Ready) State("No chats") else Waiting(listed, "Couldn\u2019t load the chats", a.onRetry) }
                        for (s in sections) {
                            item(key = "cap-" + s.label) { Cap(if (projects != null) "Chats · " + s.label else s.label) }
                            items(s.chats.size, key = { s.chats[it].id }) { ChatRow(s.chats[it], s.chats[it].id == currentId, a, today, notSent = s.chats[it].id in notSent) }
                        }
                    }
                    else -> tool(part, a)?.let { (icon, open) -> item(key = "tool-" + part.name) { Box(Modifier.padding(horizontal = 8.dp)) { NavRow(icon, part.label, badge.takeIf { part == MenuPart.Controls }, open) } } }
                }
            } else {
                val (found, old) = dev.dickey.hearth.feature.projects.ProjectLogic.search(query, projects?.all.orEmpty(), projects?.archived.orEmpty())
                if (found.isNotEmpty()) item { Cap("Projects") }
                items(found.size) { i -> dev.dickey.hearth.feature.projects.ProjectRow(found[i], false, projects?.now ?: 0L, today, { projects?.onOpen?.invoke(found[i]) }, { projects?.onLong?.invoke(found[i]) }) }
                val titles = (projects?.allChats ?: chats).filter { it.title.contains(query.trim(), ignoreCase = true) }
                val msgs = hits.filter { !it.titleMatch }
                if (titles.isNotEmpty()) item { Cap("Chats") }
                items(titles.size) { ChatRow(titles[it], titles[it].id == currentId, a, today) }
                if (msgs.isNotEmpty()) item { Cap("Messages") }
                items(msgs.size) { HitRow(msgs[it], query.trim(), a, today) }
                if (old.isNotEmpty()) item { Cap("Archived") }
                items(old.size) { i -> dev.dickey.hearth.feature.projects.ProjectRow(old[i], false, projects?.now ?: 0L, today, { projects?.onOpen?.invoke(old[i]) }, { projects?.onLong?.invoke(old[i]) }, second = "archived project") }
                val none = titles.isEmpty() && msgs.isEmpty() && found.isEmpty() && old.isEmpty()
                if (query.trim().length < 2) { if (none) item { State("Type two letters") } }
                else if (answered != query) { if (none) item { State("Searching") } }
                else if (searchFailed) item { Failure("Couldn\u2019t search the messages") { again++; answered = "" } }
                else if (none) item { State("No matches") }
            }
        }
        // What stays when the list scrolls begins at a line.
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.hairline))
        // 1.29: with projects in the list, Files / Brain / Controls sit in one row at the bottom.
        if (lists < parts.size && query.isBlank()) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            parts.drop(lists).forEach { p -> tool(p, a)?.let { (icon, open) -> ToolTab(icon, p.label, badge.takeIf { p == MenuPart.Controls }, open, Modifier.weight(1f)) } }
        }
        Row(Modifier.fillMaxWidth().rowTap(a.onSettings, onClickLabel = "Settings").padding(horizontal = 16.dp).heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(c.accentMuted), contentAlignment = Alignment.Center) { Text("H", style = HearthType.title, color = c.accentText) }
            Column(Modifier.weight(1f)) {
                Text("Hearth", style = HearthType.title, color = c.text)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(if (connected) c.success else c.warning))
                    Text(if (connected) "Connected" else "Offline", style = HearthType.caption, color = c.textSecondary)
                }
            }
            HIcon(HIcons.Gear, "Settings", c.textSecondary, size = 22.dp)
        }
    }
}

/** The page of a [part] of the menu that is not a list. */
private fun tool(part: MenuPart, a: DrawerActions): Pair<ImageVector, () -> Unit>? = when (part) {
    MenuPart.Files -> HIcons.File to a.onFiles
    MenuPart.Brain -> HIcons.Book to a.onBrain
    MenuPart.Controls -> HIcons.Shield to a.onControls
    MenuPart.Projects, MenuPart.Chats -> null
}

/** What the layout hides in the menu, to open from Settings. */
@Composable
fun HiddenMenuPage(hidden: List<MenuPart>, onOpen: (MenuPart) -> Unit, onBack: () -> Unit) = Column(Modifier.fillMaxSize()) {
    AppHeader(LayoutLogic.HIDDEN, onBack = onBack)
    if (hidden.isEmpty()) StateBlock("Nothing is hidden")
    else Group(Modifier.padding(horizontal = GROUP_SIDE, vertical = 16.dp).fillMaxWidth()) { hidden.forEach { p -> GroupRow(p.label, onClick = { onOpen(p) }) } }
}

/** The chats, as a page: where they are while the menu does not list them. */
@Composable
fun ChatsPage(chats: List<ChatSummary>, currentId: String?, a: DrawerActions, notSent: Set<String> = emptySet(), today: LocalDate = LocalDate.now(), listed: ListNow = ListNow.Ready, onBack: () -> Unit) = Column(Modifier.fillMaxSize()) {
    AppHeader("Chats", onBack = onBack)
    val sections = ChatGroups.group(chats, today)
    if (sections.isEmpty()) when (listed) {
        ListNow.Loading -> dev.dickey.hearth.ui.components.LoadLine(true)
        ListNow.Ready -> StateBlock("No chats")
        ListNow.Failed -> StateBlock("Couldn\u2019t load the chats", action = "Try again", onAction = a.onRetry)
    }
    else LazyColumn(Modifier.fillMaxSize()) {
        for (s in sections) {
            item(key = "cap-" + s.label) { Cap(s.label) }
            items(s.chats.size, key = { s.chats[it].id }) { ChatRow(s.chats[it], s.chats[it].id == currentId, a, today, notSent = s.chats[it].id in notSent) }
        }
    }
}

/** What the drawer shows of the Inbox: how many rows of this profile need the person (no number at zero). */
class DrawerInbox(val needsYou: Int = 0, val current: Boolean = false, val onOpen: () -> Unit = {})

@Composable
private fun InboxNavRow(inbox: DrawerInbox) {
    val c = Hearth.colors
    val n = dev.dickey.hearth.feature.inbox.InboxLogic.badge(inbox.needsYou)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).background(if (inbox.current) c.accentMuted else androidx.compose.ui.graphics.Color.Transparent)
            .rowTap(inbox.onOpen).padding(horizontal = 16.dp).testTag("drawer-inbox").semantics(mergeDescendants = true) { if (n != null) contentDescription = "Inbox, $n need you" },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        HIcon(HIcons.Inbox, null, c.textSecondary, size = 22.dp)
        Text("Inbox", style = HearthType.rowTitle, color = c.text, modifier = Modifier.weight(1f))
        if (n != null) Text(n, style = HearthType.label.copy(fontWeight = FontWeight.SemiBold), color = c.accentText, modifier = Modifier.testTag("inbox-count"))
    }
}

@Composable private fun State(t: String) = Text(t, style = HearthType.body, color = Hearth.colors.textMuted, modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp))

/** One quiet line where a list is not there yet, or could not be loaded. */
@Composable private fun Waiting(now: ListNow, failed: String, onRetry: () -> Unit) = if (now == ListNow.Failed) Failure(failed, onRetry) else State("Loading")

@Composable private fun Failure(t: String, onRetry: () -> Unit) = Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(t, style = HearthType.body, color = Hearth.colors.textMuted, modifier = Modifier.weight(1f))
    dev.dickey.hearth.ui.components.TextAction("Try again", onRetry)
}

@Composable private fun Cap(t: String) = Text(t.uppercase(), style = HearthType.settingsLabel, color = Hearth.colors.textMuted, modifier = Modifier.padding(start = 24.dp, end = 16.dp, top = 14.dp, bottom = 4.dp))

@Composable
private fun ToolTab(icon: ImageVector, label: String, badge: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    Column(modifier.heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp)).rowTap(onClick).padding(vertical = 6.dp).semantics(mergeDescendants = true) { if (badge != null) contentDescription = "$label, $badge waiting" }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box {
            HIcon(icon, null, c.textSecondary, size = 22.dp)
            if (badge != null) Box(Modifier.align(Alignment.TopEnd).padding(start = 16.dp).heightIn(min = 16.dp).clip(RoundedCornerShape(8.dp)).background(c.accent).padding(horizontal = 5.dp), contentAlignment = Alignment.Center) { Text(badge, style = HearthType.caption.copy(fontWeight = FontWeight.Bold), color = c.onAccent) }
        }
        Text(label, style = HearthType.caption, color = c.textSecondary, maxLines = 1)
    }
}

@Composable
private fun NavRow(icon: ImageVector, label: String, badge: String?, onClick: () -> Unit) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).rowTap(onClick).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        HIcon(icon, null, c.textSecondary, size = 22.dp)
        Text(label, style = HearthType.rowTitle, color = c.text, modifier = Modifier.weight(1f))
        if (badge != null) Box(Modifier.heightIn(min = 20.dp).clip(RoundedCornerShape(10.dp)).background(c.accent).padding(horizontal = 7.dp), contentAlignment = Alignment.Center) { Text(badge, style = HearthType.caption.copy(fontWeight = FontWeight.Bold), color = c.onAccent) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatRow(chat: ChatSummary, current: Boolean, a: DrawerActions, today: LocalDate = LocalDate.now(), notSent: Boolean = false) {
    val c = Hearth.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).background(if (current) c.accentMuted else androidx.compose.ui.graphics.Color.Transparent)
            .rowTap({ a.onOpenChat(chat.id, null) }, { a.onLongChat(chat) }).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (chat.kind == ChatKind.Auto) HIcon(HIcons.Clock, "Automation", c.textMuted, size = 16.dp)
        if (chat.kind == ChatKind.Live) HIcon(HIcons.Wave, "Live", c.textMuted, size = 16.dp)
        if (chat.running) RunDot()
        Text(chat.title, style = HearthType.rowTitle.copy(fontWeight = if (chat.unread) FontWeight.Bold else FontWeight.Normal), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (chat.running) Text("Working", style = HearthType.caption, color = c.textSecondary, maxLines = 1)
        // A message of the person's waits in this chat for their decision.
        if (notSent) Text("Not sent", style = HearthType.caption, color = c.textSecondary, maxLines = 1)
        if (chat.unread) Box(Modifier.size(8.dp).clip(CircleShape).background(c.accent))
        Text(whenLabel(chat.lastAt, today), style = HearthType.caption, color = c.textMuted, maxLines = 1)
    }
}

@Composable
private fun HitRow(h: SearchHit, q: String, a: DrawerActions, today: LocalDate) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp)).rowTap({ a.onOpenChat(h.chatId, h.messageId) }).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(h.chatTitle, style = HearthType.rowTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(highlight(h, q), style = HearthType.body, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Text(whenLabel(h.at, today), style = HearthType.caption, color = c.textMuted)
    }
}

/** The matched spans (from the server's ranges) drawn bold inside the snippet. */
@Composable
private fun highlight(h: SearchHit, q: String): androidx.compose.ui.text.AnnotatedString = androidx.compose.ui.text.buildAnnotatedString {
    val text = h.snippet
    val ranges = h.ranges.filter { it.first >= 0 && it.last < text.length }.ifEmpty { text.lowercase().indexOf(q.lowercase()).takeIf { it >= 0 }?.let { listOf(it until it + q.length) }.orEmpty() }
    append(text)
    for (r in ranges) addStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold, color = Hearth.colors.text), r.first, (r.last + 1).coerceAtMost(text.length))
}
