package dev.dickey.hearth.feature.library

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.model.LibraryRef
import dev.dickey.hearth.net.LibraryException
import dev.dickey.hearth.ui.components.EditDialog
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The five rows, always in this order. A row that cannot work right now is grey and stays where it is. */
@Composable
fun ActionRows(pinned: Boolean, offline: Boolean, canShow: Boolean, onPin: () -> Unit, onRename: () -> Unit, onShare: () -> Unit, onShow: () -> Unit, onDelete: () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Row5(HIcons.Pin, "Pin", !offline, if (pinned) c.accentText else c.textSecondary, c.text, onPin)
        Row5(HIcons.Edit, "Rename…", !offline, c.textSecondary, c.text, onRename)
        Row5(HIcons.Share, "Share", !offline, c.textSecondary, c.text, onShare)
        Row5(HIcons.Chat, "Show in chat", canShow, c.textSecondary, c.text, onShow)
        Row5(HIcons.Trash, "Delete", !offline, c.error, c.error, onDelete)
    }
}

@Composable
private fun Row5(icon: ImageVector, label: String, enabled: Boolean, iconTint: Color, textTint: Color, onClick: () -> Unit) {
    val c = Hearth.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier.semantics { disabled() })
            .padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        HIcon(icon, null, if (enabled) iconTint else c.textMuted.copy(alpha = 0.55f))
        Text(label, style = HearthType.rowTitle, color = if (enabled) textTint else c.textMuted.copy(alpha = 0.55f))
    }
}

/** The sheet for one artifact or file: hold a row, or tap the menu in a viewer. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionsSheet(
    ref: LibraryRef, offline: Boolean, container: AppContainer, onDismiss: () -> Unit, current: String?,
    onPin: () -> Unit, onRename: (String) -> Unit, onDelete: () -> Unit, onShowInChat: (LibraryRef) -> Unit,
) {
    val c = Hearth.colors
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var renaming by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = c.surface) {
        if (line != null) Text(line!!, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
        ActionRows(
            ref.pinned, offline, canShow = ref.message != null && ref.session != null && ref.session == current,
            onPin = { onPin(); onDismiss() }, onRename = { renaming = true },
            onShare = { scope.launch { val err = LibraryShare.share(ctx, container, ref); if (err == null) onDismiss() else line = err } },
            onShow = { onShowInChat(ref); onDismiss() }, onDelete = { onDelete(); onDismiss() },
        )
    }
    if (renaming) EditDialog("Rename", ref.title, onSave = { if (it.isNotBlank() && it != ref.title) onRename(it); onDismiss() }, onDismiss = { renaming = false })
}

/** Share and Open with: a copy goes in the cache folder and the other app is handed read access to that one file. */
object LibraryShare {
    private fun safe(name: String) = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trim('.').take(100).ifBlank { "file" }

    /** The file to hand over, or an error line. */
    private suspend fun stage(ctx: Context, c: AppContainer, ref: LibraryRef): Triple<File, String, String>? {
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        // Keep the cache folder small: earlier copies go.
        dir.listFiles()?.sortedBy { it.lastModified() }?.dropLast(8)?.forEach { it.delete() }
        return when (ref) {
            is LibraryRef.Artifact -> {
                val html = c.libraryApi.artifactHtml(ref.item.id)
                val f = File(dir, safe(ref.item.title) + ".html")
                withContext(Dispatchers.IO) { f.writeText(html) }
                Triple(f, "text/html", ref.item.title)
            }
            is LibraryRef.File -> {
                val bytes = c.libraryApi.fileBytes(ref.item.path)
                val f = File(dir, safe(ref.item.name))
                withContext(Dispatchers.IO) { f.writeBytes(bytes) }
                Triple(f, ref.item.mime.ifBlank { "application/octet-stream" }, ref.item.name)
            }
        }
    }

    /** Returns null on success, else one line to show. */
    suspend fun share(ctx: Context, c: AppContainer, ref: LibraryRef): String? = send(ctx, c, ref, Intent.ACTION_SEND)

    /** Hand a file to another app to open. */
    suspend fun openWith(ctx: Context, c: AppContainer, ref: LibraryRef): String? = send(ctx, c, ref, Intent.ACTION_VIEW)

    private suspend fun send(ctx: Context, c: AppContainer, ref: LibraryRef, action: String): String? = try {
        val (file, mime, title) = stage(ctx, c, ref) ?: return "Couldn't prepare that"
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".share", file)
        val intent = Intent(action).apply {
            if (action == Intent.ACTION_SEND) { type = mime; putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_TITLE, title) } else setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val launch = if (action == Intent.ACTION_SEND) Intent.createChooser(intent, null) else intent
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(launch)
        null
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: LibraryException) { if (e.gone) "It was deleted" else e.message ?: "Couldn't get it" }
    catch (_: android.content.ActivityNotFoundException) { "No app on this phone opens that" }
    catch (_: Exception) { "Couldn't share that" }
}
