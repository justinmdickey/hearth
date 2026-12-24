package dev.dickey.hearth.feature.sessions

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.model.SessionInfo
import dev.dickey.hearth.model.Topic
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.SearchBox
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.groupRow
import kotlinx.coroutines.launch

/** What a row in the earlier list says: the name, else the first words, else "Untitled". */
fun earlierTitle(s: SessionInfo): String = s.title?.takeIf { it.isNotBlank() } ?: s.name?.takeIf { it.isNotBlank() } ?: s.firstMessage.trim().takeIf { it.isNotEmpty() }?.take(80) ?: "Untitled"

fun earlierDetail(s: SessionInfo): String {
    val day = runCatching { java.time.Instant.parse(s.modified).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("MMM d, h:mm a")) }.getOrNull()
    // The server may not count messages (it reports 0): then say only when.
    val n = when { s.messageCount <= 0 -> null; s.messageCount == 1 -> "1 message"; else -> "${s.messageCount} messages" }
    return listOfNotNull(day, n).joinToString(" · ")
}

fun topicDetail(t: Topic): String? = t.startedAt?.let { s -> runCatching { java.time.Instant.parse(s).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("MMM d, h:mm a")) }.getOrNull() }

/** The profile's topics, newest first, with a search box. Tap one to jump to it. Without profiles: the old list of earlier conversations. */
@Composable
fun EarlierScreen(container: AppContainer, onBack: () -> Unit, onOpened: () -> Unit) {
    val all by container.sessions.sessions.collectAsState()
    val cur by container.sessions.current.collectAsState()
    val ps by container.profiles.state.collectAsState()
    val scope = rememberCoroutineScope()
    var topics by remember { mutableStateOf<List<Topic>?>(null) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(ps.active, ps.available) { val a = ps.active; if (ps.available == true && a != null) topics = runCatching { container.profilesApi.topics(a) }.getOrNull() }
    Column(Modifier.fillMaxSize()) {
        AppHeader(if (ps.available == true) (ps.current?.name?.let { "$it topics" } ?: "Topics") else "Earlier conversations", onBack = onBack)
        val t = topics
        if (ps.available == true && t != null) {
            TopicsContent(t, cur, query, { query = it }) { scope.launch { container.sessions.adopt(it.sessionId); onOpened() } }
        } else {
            val list = remember(all, cur) { container.sessions.earlier() }
            if (list.isEmpty()) StateBlock("Nothing earlier yet")
            else LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 4.dp, bottom = 24.dp)) {
                itemsIndexed(list, key = { _, it -> it.id }) { i, s ->
                    GroupRow(earlierTitle(s), Modifier.groupRow(i, list.size), second = earlierDetail(s), onClick = { scope.launch { container.sessions.switchTo(s.id); onOpened() } })
                }
            }
        }
    }
}

/** The topics of a profile, newest first, under a field that searches them. */
@Composable
fun TopicsContent(topics: List<Topic>, current: String?, query: String, onQuery: (String) -> Unit, onOpen: (Topic) -> Unit) = Column {
    SearchBox(query, onQuery, "Search topics", Modifier.padding(horizontal = GROUP_SIDE, vertical = 8.dp))
    val shown = topics.filter { !it.gone && (query.isBlank() || (it.title ?: "").contains(query, true)) }.sortedByDescending { it.startedAt }
    if (shown.isEmpty()) StateBlock(if (query.isBlank()) "No topics yet" else "No matches")
    else LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 4.dp, bottom = 24.dp)) {
        itemsIndexed(shown, key = { _, it -> it.sessionId }) { i, tp ->
            GroupRow(tp.title?.takeIf { it.isNotBlank() } ?: "Untitled", Modifier.groupRow(i, shown.size), second = listOfNotNull(topicDetail(tp), if (tp.sessionId == current) "Open now" else null).joinToString(" · "), onClick = { onOpen(tp) })
        }
    }
}
