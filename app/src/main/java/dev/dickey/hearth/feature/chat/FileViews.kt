package dev.dickey.hearth.feature.chat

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import dev.dickey.hearth.data.FileLogic
import dev.dickey.hearth.data.LibraryLogic
import dev.dickey.hearth.model.BoxFile
import dev.dickey.hearth.model.SentFile
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.components.groupPart
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType

/**
 * The + in the message box. With only photos to add it opens them at once; with more, a small menu. The menu never takes the
 * focus: the keyboard stays as it is, and so does what is typed.
 */
@Composable
internal fun AddButton(a: ChatActions) {
    val c = Hearth.colors
    var open by remember { mutableStateOf(false) }
    var closedAt by remember { mutableLongStateOf(-1_000L) }
    val more = a.onFile != null || a.onConnectors != null || a.onSide != null
    fun close() { open = false; closedAt = android.os.SystemClock.uptimeMillis() }
    // A tap on the + while the menu is open closes it from outside first; that same tap must not open it again.
    fun tap() { if (!more) a.onAttach() else if (open) close() else if (android.os.SystemClock.uptimeMillis() - closedAt > 250) open = true }
    Box {
        Box(Modifier.size(48.dp).padding(3.dp).clip(CircleShape).clickable(role = Role.Button, onClick = ::tap), contentAlignment = Alignment.Center) { HIcon(HIcons.Plus, if (more) "Add" else "Add photo", c.textSecondary) }
        androidx.activity.compose.BackHandler(enabled = open) { close() }
        DropdownMenu(open && more, ::close, containerColor = c.raised, shape = RoundedCornerShape(12.dp), properties = PopupProperties(focusable = false)) {
            AddRow(HIcons.Image, "Photo") { close(); a.onAttach() }
            a.onFile?.let { AddRow(HIcons.File, "File") { close(); it() } }
            a.onSide?.let { AddRow(HIcons.Chat, SideLogic.ASK) { close(); it() } }
            a.onConnectors?.let { AddRow(HIcons.Cloud, "Connectors", a.connectorsNote) { close(); it() } }
        }
    }
}

@Composable
private fun AddRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, second: String? = null, onClick: () -> Unit) = DropdownMenuItem(
    text = { Column { Text(label, style = HearthType.rowTitle, color = Hearth.colors.text); if (second != null) Text(second, style = HearthType.caption, color = Hearth.colors.textSecondary) } }, onClick = onClick, modifier = Modifier.heightIn(min = 48.dp),
    leadingIcon = { HIcon(icon, null, Hearth.colors.textSecondary, size = 20.dp) },
)

/** A file for the next message: its name, how far it is or why it does not go, and the way out. */
@Composable
internal fun BoxFileRow(f: BoxFile, a: ChatActions) {
    val c = Hearth.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).groupPart(first = true, last = true).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        HIcon(HIcons.File, null, c.textSecondary, size = 20.dp)
        Column(Modifier.weight(1f).padding(vertical = 6.dp).semantics(mergeDescendants = true) {}) {
            Text(f.name, style = HearthType.body, color = c.text, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(FileLogic.line(f), style = HearthType.caption, color = if (f.problem != null) c.error else c.textSecondary)
        }
        if (f.again) TextAction("Try again", { a.onRetryFile(f.uploadId) })
        Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { a.onRemoveFile(f.uploadId) }, contentAlignment = Alignment.Center) { HIcon(HIcons.Close, "Remove ${f.name}", c.textSecondary, size = 18.dp) }
    }
}

/** A file on a message in the chat. */
@Composable
internal fun SentFileRow(f: SentFile) {
    val c = Hearth.colors
    Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        HIcon(HIcons.File, "File", c.textSecondary, size = 20.dp)
        Column {
            Text(f.name, style = HearthType.body, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(LibraryLogic.size(f.size), style = HearthType.caption, color = c.textSecondary)
        }
    }
}
