package dev.dickey.hearth.feature.share

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.feature.profiles.ProfileAvatar
import dev.dickey.hearth.feature.profiles.ProfileItem
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.launch

/** What another app handed over: words, and things to attach. Nothing of it leaves the phone before the person chose a chat. */
data class Shared(val text: String = "", val uris: List<Uri> = emptyList())

object ShareLogic {
    const val MAX_TEXT = 100_000
    const val RECENT = 12

    /** The share in [i], or null when it is none (or holds nothing). [own] is this app's package: nobody may make it hand over its own files. */
    fun read(i: Intent?, own: String): Shared? {
        if (i?.action != Intent.ACTION_SEND && i?.action != Intent.ACTION_SEND_MULTIPLE) return null
        val uris = (if (i.action == Intent.ACTION_SEND) listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
            else IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterNotNull()).filter { mayRead(it, own) }.distinct()
        val s = Shared(text(i.getStringExtra(Intent.EXTRA_SUBJECT), i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()), uris)
        return s.takeIf { it.text.isNotEmpty() || it.uris.isNotEmpty() }
    }

    /** Only what another app offers as content: a plain path could point at this app's own files. */
    fun mayRead(u: Uri, own: String): Boolean = u.scheme == "content" && u.authority.orEmpty().substringAfterLast('@').let { it.isNotEmpty() && it != own && !it.startsWith("$own.") }

    /** The title above the link or the text, unless the text says it already. */
    fun text(subject: String?, body: String?): String {
        val s = subject.orEmpty().trim(); val b = body.orEmpty().trim()
        return (if (s.isEmpty() || b.contains(s)) b else if (b.isEmpty()) s else "$s\n$b").take(MAX_TEXT)
    }

    fun line(s: Shared): String = listOfNotNull(s.text.takeIf { it.isNotEmpty() }?.replace(Regex("\\s+"), " ")?.take(160), when (s.uris.size) { 0 -> null; 1 -> "1 file"; else -> "${s.uris.size} files" }).joinToString(" \u00B7 ")

    /** Chats a message can go into, the newest first. */
    fun recent(chats: List<ChatSummary>): List<ChatSummary> = chats.filter { it.deletedAt == null && it.kind != ChatKind.Live }.sortedByDescending { it.lastAt }.take(RECENT)

    /** The box with the shared words under what was typed. */
    fun under(typed: String, shared: String) = if (typed.isBlank()) shared else if (shared.isEmpty()) typed else typed.trimEnd() + "\n\n" + shared
}

/** Where to: a profile, then a new chat or a recent one. It opens there with everything in the message box. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareSheet(container: AppContainer, shared: Shared, profiles: List<ProfileItem>, active: String?, onOpened: () -> Unit) {
    val scope = rememberCoroutineScope()
    var profile by remember(active) { mutableStateOf(active) }
    val mine by container.chatIndex.chats.collectAsState()
    var others by remember { mutableStateOf<Map<String, List<ChatSummary>>>(emptyMap()) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(profile, active) {
        val p = profile; problem = null
        if (p != null && p != active && p !in others) try { val l = container.chatsApi.list(limit = 30, of = p).chats; others = others + (p to l) } catch (e: dev.dickey.hearth.net.ChatsException) { problem = e.message }
    }
    ModalBottomSheet(onDismissRequest = { container.shared.value = null }, containerColor = Hearth.colors.background, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        ShareContent(shared, profiles, profile, if (profile == active) ShareLogic.recent(mine) else others[profile]?.let(ShareLogic::recent), problem, onProfile = { profile = it }) { chat ->
            if (!busy) { busy = true; scope.launch { if (container.shareTo(profile, chat, shared)) onOpened() else problem = "Couldn\u2019t switch the profile"; busy = false } }
        }
    }
}

/** [recent] null: still loading. [onPick] with null is a new chat. */
@Composable
fun ShareContent(shared: Shared, profiles: List<ProfileItem>, profile: String?, recent: List<ChatSummary>?, problem: String?, onProfile: (String) -> Unit, onPick: (String?) -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Share to", style = HearthType.title, color = c.text, modifier = Modifier.padding(horizontal = 8.dp))
        Text(ShareLogic.line(shared), style = HearthType.body, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 8.dp).padding(bottom = 4.dp))
        if (profiles.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            profiles.forEach { p ->
                val on = p.id == profile
                Row(
                    Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(if (on) c.accentMuted else c.surface).selectable(on, role = Role.RadioButton) { onProfile(p.id) }.padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ProfileAvatar(p.name, p.accent, 22, p.icon)
                    Text(p.name, style = HearthType.label, color = if (on) c.accentText else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(14.dp)).background(c.surface).clickable(role = Role.Button) { onPick(null) }.padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) { HIcon(HIcons.NewChat, null, c.accentText, size = 20.dp); Text("New chat", style = HearthType.rowTitle, color = c.text) }
        if (problem != null) Text(problem, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 8.dp))
        else if (!recent.isNullOrEmpty()) {
            Text("Recent", style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(start = 8.dp, top = 8.dp))
            Column {
                recent.forEach { chat ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button) { onPick(chat.id) }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(chat.title, style = HearthType.rowTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
