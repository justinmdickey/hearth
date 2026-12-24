package dev.dickey.hearth.feature.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.data.ChatKind
import dev.dickey.hearth.data.ChatSummary
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.GroupRow
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.PickChip
import dev.dickey.hearth.ui.components.RunDot
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/** What the chat header shows. A new chat (nothing sent yet) has no [id]; its New chat button is greyed, unless [canNew] says there is a plain one to go to. */
data class ChatHeaderUi(
    val id: String? = null, val title: String = "New chat", val kind: ChatKind = ChatKind.Chat,
    /** Some other chat has a reply you have not seen: the dot on the ☰. */
    val unreadElsewhere: Boolean = false, val running: Boolean = false,
    val onMenu: () -> Unit = {}, val onTitle: () -> Unit = {}, val onNewChat: () -> Unit = {},
    /** 1.14: the profile this chat is in, as a chip under the title (null on a server without profiles). */
    val profile: dev.dickey.hearth.feature.profiles.ProfileUi? = null, val onProfile: () -> Unit = {},
    /** 1.29: in a project chat the title is the project's name and this line names the chat and what is going on. It takes the profile chip's place. */
    val subtitle: String? = null,
    val canNew: Boolean = id != null,
)

/** ☰ (with the unread dot), the title (tap: Pin / Rename / Delete), New chat. */
@Composable
fun ChatHeader(h: ChatHeaderUi) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Box { IconTap(HIcons.Menu, "Menu", c.text, h.onMenu); if (h.unreadElsewhere) Box(Modifier.align(Alignment.TopEnd).padding(top = 10.dp, end = 10.dp).size(9.dp).clip(CircleShape).background(c.accent)) }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).then(if (h.id != null || h.subtitle != null) Modifier.clickable(role = Role.Button, onClickLabel = if (h.id != null) "Chat actions" else "Project page", onClick = h.onTitle) else Modifier),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            if (h.kind == ChatKind.Auto) HIcon(HIcons.Clock, "Automation", c.textMuted, size = 16.dp)
            if (h.kind == ChatKind.Live) HIcon(HIcons.Wave, "Live", c.textMuted, size = 16.dp)
            Text(h.title, style = HearthType.title, color = if (h.id == null && h.subtitle == null) c.textSecondary else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (h.running) RunDot()
        }
        if (h.subtitle != null) Text(h.subtitle, style = HearthType.caption, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 6.dp))
        else if (h.profile != null) Box(Modifier.padding(bottom = 6.dp)) { dev.dickey.hearth.feature.profiles.ProfileChip(h.profile, h.onProfile) }
        }
        Box(Modifier.alpha(if (h.canNew) 1f else 0.4f)) { IconTap(HIcons.NewChat, "New chat", c.text, { if (h.canNew) h.onNewChat() }) }
    }
}

/** The one place that says what color a sheet is: [content] gets it, and all in it draws with the colors of a sheet ([HearthColors.onSheet]). */
@Composable
fun OnSheet(content: @Composable (sheet: Color) -> Unit) {
    val c = Hearth.colors.onSheet()
    androidx.compose.runtime.CompositionLocalProvider(dev.dickey.hearth.ui.theme.LocalHearthColors provides c) { content(c.background) }
}

/** A bottom sheet in the app's look: every sheet is one of these. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HSheet(onDismiss: () -> Unit, /** As tall as what it holds, never resting halfway. */ full: Boolean = false, /** A pull down closes it. */ gestures: Boolean = true, content: @Composable () -> Unit) = OnSheet { sheet ->
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = full), sheetGesturesEnabled = gestures, containerColor = sheet) { content() }
}

/** Something to do, as a row of a group on a sheet: its icon and its name. */
@Composable
fun SheetItem(icon: ImageVector?, label: String, onClick: () -> Unit, destructive: Boolean = false, enabled: Boolean = true, small: String? = null, tint: Color? = null) {
    val c = Hearth.colors
    GroupRow(
        label, second = small, onClick = onClick, enabled = enabled, chevron = false, secondLines = 3, titleColor = if (destructive) c.error else null,
        leading = if (icon != null) ({ HIcon(icon, null, tint ?: if (destructive) c.error else c.textSecondary, size = 22.dp) }) else null,
    )
}

/** Pin / Rename / Delete for one chat, with its profile and model underneath its name. Delete asks first, in this sheet, wherever it was opened. */
@Composable
fun ChatActionsSheet(chat: ChatSummary, detail: String?, onPin: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit, onMakeProject: (() -> Unit)? = null, onProject: (() -> Unit)? = null) =
    HSheet(onDismiss) { ChatActionsContent(chat, detail, onPin, onRename, onDelete, onDismiss, onMakeProject, onProject) }

@Composable
fun ChatActionsContent(chat: ChatSummary, detail: String?, onPin: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit, onMakeProject: (() -> Unit)? = null, onProject: (() -> Unit)? = null) {
    val c = Hearth.colors
    var asking by androidx.compose.runtime.saveable.rememberSaveable(chat.id) { mutableStateOf(false) }
    if (asking) { DeleteChatStep(chat.title, onDelete, onDismiss); return }
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Text(chat.title, style = HearthType.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
        if (detail != null) Text(detail, style = HearthType.caption, color = c.textMuted, modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp))
        Group(Modifier.padding(horizontal = GROUP_SIDE).padding(top = 8.dp)) {
            if (onProject != null) SheetItem(HIcons.Folder, "Project page", onProject)
            SheetItem(HIcons.Pin, if (chat.pinned) "Unpin" else "Pin", onPin)
            SheetItem(HIcons.Edit, "Rename…", onRename)
            // 1.29: only a plain chat can become a project.
            if (onMakeProject != null) SheetItem(HIcons.Folder, "Make this a project", onMakeProject)
            SheetItem(HIcons.Trash, "Delete…", { asking = true }, destructive = true)
        }
    }
}

/** What is true of a deleted chat: Undo at once, and Settings, Deleted chats until the server removes it for good. */
const val DELETE_CHAT_NOTE = "You can restore it for 30 days."

/** The server refused, or there was no answer: the chat is still there. */
fun notDeleted(title: String) = "Couldn\u2019t delete $title"

@Composable
private fun DeleteChatStep(title: String, onDelete: () -> Unit, onCancel: () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(top = 4.dp, bottom = 16.dp)) {
        // Said by TalkBack when it takes the place of the rows.
        Text("Delete this chat?", style = HearthType.title, color = c.text, modifier = Modifier.semantics { heading(); liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
        Text(title, style = HearthType.rowTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 12.dp))
        Text(DELETE_CHAT_NOTE, style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(top = 4.dp, bottom = 16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            dev.dickey.hearth.ui.components.PillButton("Cancel", onCancel, Modifier.weight(1f), quiet = true)
            dev.dickey.hearth.ui.components.PillButton("Delete", onDelete, Modifier.weight(1f), danger = true)
        }
    }
}

/** The empty new chat: the Hearth mark and, when asked for, one chip per profile. [suggestions] are drawn only when given; the app gives none. */
@Composable
fun NewChatEmpty(profiles: List<Pair<String, String>>, selected: String?, onProfile: (String) -> Unit, suggestions: List<String> = emptyList(), onSuggestion: (String) -> Unit = {}, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Box(Modifier.size(56.dp).clip(CircleShape).background(c.accentMuted), contentAlignment = Alignment.Center) { Text("H", style = HearthType.sectionTitle, color = c.accentText) }
        if (profiles.size > 1) androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.Center) {
            profiles.forEach { (id, name) ->
                val on = id == selected
                PickChip(name, on, { onProfile(id) })
            }
        }
        if (suggestions.isNotEmpty()) Column(Modifier.padding(top = 28.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            suggestions.forEach { s ->
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp)).background(c.surface).clickable { onSuggestion(s) }.padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                    Text(s, style = HearthType.rowTitle, color = c.textSecondary)
                }
            }
        }
    }
}

/** Under the header while the phone cannot reach the server: what is wrong, and Try again. */
@Composable
fun OfflineBar(text: String?, onRetry: () -> Unit) {
    if (text == null) return
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().background(c.surface).heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(c.warning))
        Text(text, style = HearthType.body, color = c.textSecondary, modifier = Modifier.weight(1f))
        if (text == "Offline") Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Try again", onClick = onRetry).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) { Text("Try again", style = HearthType.label, color = c.accentText) }
    }
}

/**
 * Under the header while an open chat is not attached: one quiet line that says the transcript is a saved copy and what is
 * happening ("Saved copy from 1:51 PM · connecting…"). A tap anywhere on it tries again.
 */
@Composable
fun SavedCopyBar(line: dev.dickey.hearth.feature.chat.SavedLine, onRetry: () -> Unit) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().background(c.surface).heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Try again", onClick = onRetry).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(line.text, style = HearthType.caption, color = c.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (line.action != null) Text(line.action, style = HearthType.label, color = c.accentText)
    }
}

/** One line at the bottom of the screen; [undo] shows an Undo button. */
data class Snack(val text: String, val undo: (() -> Unit)? = null, val label: String = "Undo")

/** The line at the bottom of the screen: a short note, with Undo when there is something to undo. Gone after five seconds. */
@Composable
fun SnackLayer(snacks: kotlinx.coroutines.flow.Flow<Snack>, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    var cur by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<Snack?>(null) }

    androidx.compose.runtime.LaunchedEffect(snacks) { snacks.collect { s -> cur = s; kotlinx.coroutines.delay(if (s.undo != null) 5000 else 2200); if (cur == s) cur = null } }
    val s = cur ?: return
    Row(modifier.padding(horizontal = 12.dp, vertical = 12.dp).fillMaxWidth().heightIn(min = 48.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).background(c.raised).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(s.text, style = HearthType.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (s.undo != null) Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { s.undo.invoke(); cur = null }.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) { Text(s.label, style = HearthType.label, color = c.accentText) }
    }
}
