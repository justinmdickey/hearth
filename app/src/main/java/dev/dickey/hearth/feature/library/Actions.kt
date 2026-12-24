package dev.dickey.hearth.feature.library

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.feature.shell.HSheet
import dev.dickey.hearth.feature.shell.SheetItem
import dev.dickey.hearth.model.LibraryRef
import dev.dickey.hearth.net.LibraryException
import dev.dickey.hearth.ui.components.EditDialog
import dev.dickey.hearth.ui.components.GROUP_SIDE
import dev.dickey.hearth.ui.components.Group
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The five rows, always in this order. A row that cannot work right now is grey and stays where it is. */
@Composable
fun ActionRows(pinned: Boolean, offline: Boolean, canShow: Boolean, onPin: () -> Unit, onRename: () -> Unit, onShare: () -> Unit, onShow: () -> Unit, onDelete: () -> Unit) {
    Group(Modifier.padding(horizontal = GROUP_SIDE).padding(bottom = 16.dp)) {
        SheetItem(HIcons.Pin, "Pin", onPin, enabled = !offline, tint = if (pinned) Hearth.colors.accentText else null)
        SheetItem(HIcons.Edit, "Rename…", onRename, enabled = !offline)
        SheetItem(HIcons.Share, "Share", onShare, enabled = !offline)
        SheetItem(HIcons.Chat, "Show in chat", onShow, enabled = canShow)
        SheetItem(HIcons.Trash, "Delete", onDelete, destructive = true, enabled = !offline)
    }
}

/** The sheet for one artifact or file: hold a row, or tap the menu in a viewer. */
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
    HSheet(onDismiss, full = true) {
        if (line != null) Text(line!!, style = HearthType.body, color = c.error, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
        ActionRows(
            ref.pinned, offline, canShow = ref.message != null && ref.session != null,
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
