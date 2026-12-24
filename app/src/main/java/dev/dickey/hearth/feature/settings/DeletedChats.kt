package dev.dickey.hearth.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.feature.shell.Snack
import dev.dickey.hearth.net.ChatsApi
import dev.dickey.hearth.net.ChatsException
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.LoadLine
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.launch
import java.time.LocalDate

object DeletedChatsLogic {
    const val NOTE = "You can restore a chat for 30 days."
    const val EMPTY = "No deleted chats"
    private const val PAGES = 20

    fun whenDeleted(at: Long, today: LocalDate): String = "Deleted " + ProjectLogic.day(at, today)

    /** All deleted chats of the profile on screen, the last deleted first. A server that does not know the question answers with the others: those are left out. */
    suspend fun load(api: ChatsApi): List<ChatSummary> {
        val out = ArrayList<ChatSummary>(); var before: String? = null
        repeat(PAGES) {
            val page = api.list(before = before, deleted = true)
            out += page.chats.filter { it.deletedAt != null }
            before = page.next ?: return out.distinctBy { it.id }
        }
        return out.distinctBy { it.id }
    }
}

/** Settings, Data, Deleted chats. [chats] null = not read yet. [busy] = the ones being restored now. */
@Composable
fun DeletedChatsPage(chats: List<ChatSummary>?, problem: String?, today: LocalDate, onBack: () -> Unit, onRetry: () -> Unit, onRestore: (ChatSummary) -> Unit, busy: Set<String> = emptySet()) {
    Column(Modifier.fillMaxSize()) {
        AppHeader("Deleted chats", onBack = onBack)
        LoadLine(chats == null && problem == null)
        when {
            chats == null -> if (problem != null) StateBlock(problem, action = "Try again", onAction = onRetry)
            chats.isEmpty() -> StateBlock(DeletedChatsLogic.EMPTY)
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp)) {
                item(key = "note") { Text(DeletedChatsLogic.NOTE, style = HearthType.caption, color = Hearth.colors.textMuted, modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp)) }
                items(chats, key = { it.id }) { chat ->
                    Group(Modifier.padding(horizontal = GROUP_SIDE, vertical = 4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            GroupRow(chat.title, Modifier.weight(1f), second = chat.deletedAt?.let { DeletedChatsLogic.whenDeleted(it, today) })
                            PillButton("Restore", { onRestore(chat) }, Modifier.padding(end = 16.dp).semantics { contentDescription = "Restore ${chat.title}" }, quiet = true, busy = chat.id in busy)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DeletedChatsRoute(container: AppContainer, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val profiles by container.profiles.state.collectAsState()
    var chats by remember(profiles.active) { mutableStateOf<List<ChatSummary>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(emptySet<String>()) }
    var again by remember { mutableIntStateOf(0) }
    LaunchedEffect(profiles.active, again) {
        problem = null
        try { chats = DeletedChatsLogic.load(container.chatsApi) } catch (e: ChatsException) { problem = e.message }
    }
    DeletedChatsPage(chats, problem, LocalDate.now(), onBack, { again++ }, { chat ->
        if (chat.id !in busy) { busy = busy + chat.id; scope.launch {
            try {
                container.chatsApi.restore(chat.id)?.let(container.chatIndex::accept)
                chats = chats?.filter { it.id != chat.id }
                container.snacks.tryEmit(Snack("Restored ${chat.title}"))
            } catch (e: ChatsException) {
                // Not on the server any more: there is nothing left to restore.
                if (e.status == 404) chats = chats?.filter { it.id != chat.id }
                container.snacks.tryEmit(Snack(if (e.status == 404) "That chat is no longer on the server" else e.message ?: "The server had a problem"))
            } finally { busy = busy - chat.id }
        } }
    }, busy)
}
