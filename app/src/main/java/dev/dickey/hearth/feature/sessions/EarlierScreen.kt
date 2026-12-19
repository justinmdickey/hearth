package dev.dickey.hearth.feature.sessions

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.model.SessionInfo
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.ListRow
import dev.dickey.hearth.ui.components.StateBlock
import kotlinx.coroutines.launch

/** What a row in the earlier list says: the name, else the first words, else "Untitled". */
fun earlierTitle(s: SessionInfo): String = s.title?.takeIf { it.isNotBlank() } ?: s.name?.takeIf { it.isNotBlank() } ?: s.firstMessage.trim().takeIf { it.isNotEmpty() }?.take(80) ?: "Untitled"

fun earlierDetail(s: SessionInfo): String {
    val day = runCatching { java.time.Instant.parse(s.modified).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("MMM d, h:mm a")) }.getOrNull()
    // The server may not count messages (it reports 0): then say only when.
    val n = when { s.messageCount <= 0 -> null; s.messageCount == 1 -> "1 message"; else -> "${s.messageCount} messages" }
    return listOfNotNull(day, n).joinToString(" · ")
}

/** Earlier conversations (archived and recent), newest first. Tap one to reopen it. */
@Composable
fun EarlierScreen(container: AppContainer, onBack: () -> Unit, onOpened: () -> Unit) {
    val all by container.sessions.sessions.collectAsState()
    val cur by container.sessions.current.collectAsState()
    val list = remember(all, cur) { container.sessions.earlier() }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        AppHeader("Earlier conversations", onBack = onBack)
        if (list.isEmpty()) StateBlock("Nothing earlier yet")
        else LazyColumn(Modifier.fillMaxSize()) {
            items(list, key = { it.id }) { s ->
                ListRow(earlierTitle(s), second = AnnotatedString(earlierDetail(s)), onClick = { scope.launch { container.sessions.switchTo(s.id); onOpened() } })
            }
        }
    }
}
