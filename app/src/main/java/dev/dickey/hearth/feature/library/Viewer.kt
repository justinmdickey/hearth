package dev.dickey.hearth.feature.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.LibraryLogic
import dev.dickey.hearth.feature.chat.ArtifactWebView
import dev.dickey.hearth.model.FileItem
import dev.dickey.hearth.model.LibraryRef
import dev.dickey.hearth.net.LibraryException
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** What a file opens as in the app. */
enum class FileKind { Picture, Pdf, Text, Other }

object ViewerLogic {
    private val textTypes = setOf("txt", "csv", "tsv", "json", "md", "log", "xml", "yaml", "yml", "ini", "toml", "html", "css", "js", "kt", "py", "sh", "sql")
    fun kind(f: FileItem): FileKind = when {
        f.mime == "image/svg+xml" || f.type == "svg" -> FileKind.Other
        f.mime.startsWith("image/") -> FileKind.Picture
        f.mime == "application/pdf" || f.type == "pdf" -> FileKind.Pdf
        f.mime.startsWith("text/") || f.type in textTypes || f.mime == "application/json" -> FileKind.Text
        else -> FileKind.Other
    }
}

private sealed interface Load<out T> { data object Busy : Load<Nothing>; data class Ok<T>(val v: T) : Load<T>; data class Fail(val line: String, val gone: Boolean = false) : Load<Nothing> }

private val pages = object : android.util.LruCache<String, String>(6) {}

/** Full screen, no tabs: back, the title, one menu. The page behind it is the locked-down artifact view or the file's preview. */
@Composable
fun ViewerScreen(c: AppContainer, onBack: () -> Unit, onShowInChat: (LibraryRef) -> Unit) {
    val ref by c.viewing.collectAsState()
    val r = ref
    if (r == null) { StateBlock("Nothing open"); return }
    val colors = Hearth.colors
    var menu by remember { mutableStateOf(false) }
    val st by (if (r is LibraryRef.Artifact) c.library.artifacts.state else c.library.files.state).collectAsState()
    val scope = rememberCoroutineScope()
    // The row may change under the viewer (pinned, renamed): follow it by id.
    val live: LibraryRef = when (r) {
        is LibraryRef.Artifact -> c.library.artifacts.state.value.items.firstOrNull { it.id == r.item.id }?.let { LibraryRef.Artifact(it) } ?: r
        is LibraryRef.File -> c.library.files.state.value.items.firstOrNull { it.path == r.item.path }?.let { LibraryRef.File(it) } ?: r
    }
    Column(Modifier.fillMaxSize().background(colors.background)) {
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            IconTap(HIcons.Back, "Back", colors.text, onBack)
            Text(live.title, style = HearthType.title, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            IconTap(HIcons.More, "Menu", colors.textSecondary, { menu = true })
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (r) {
                is LibraryRef.Artifact -> ArtifactBody(c, r.item.id)
                is LibraryRef.File -> FileBody(c, r.item)
            }
        }
    }
    if (menu) {
        ActionsSheet(
            live, st.offline, c, { menu = false }, current = c.sessions.current.value,
            onPin = { scope.launch { when (live) { is LibraryRef.Artifact -> c.library.artifacts.pin(live.item, !live.item.pinned); is LibraryRef.File -> c.library.files.pin(live.item, !live.item.pinned) } } },
            onRename = { name ->
                scope.launch {
                    when (live) {
                        is LibraryRef.Artifact -> { c.library.artifacts.rename(live.item, name); c.viewing.value = c.library.artifacts.state.value.items.firstOrNull { it.id == live.item.id }?.let { LibraryRef.Artifact(it) } ?: live }
                        is LibraryRef.File -> {
                            c.library.files.rename(live.item, name)
                            val newPath = live.item.path.substringBeforeLast('/', "").let { d -> if (d.isEmpty()) name else "$d/$name" }
                            c.viewing.value = c.library.files.state.value.items.firstOrNull { it.path == newPath }?.let { LibraryRef.File(it) } ?: live
                        }
                    }
                }
            },
            onDelete = { when (live) { is LibraryRef.Artifact -> c.library.artifacts.delete(live.item); is LibraryRef.File -> c.library.files.delete(live.item) }; onBack() },
            onShowInChat = onShowInChat,
        )
    }
}

@Composable
private fun ArtifactBody(c: AppContainer, id: String) {
    val load by produceState<Load<String>>(Load.Busy, id) {
        pages.get(id)?.let { value = Load.Ok(it); return@produceState }
        value = try { Load.Ok(c.libraryApi.artifactHtml(id).also { pages.put(id, it) }) }
        catch (e: LibraryException) { Load.Fail(if (e.gone) "Deleted" else if (e.offline) "Can't open it offline" else e.message.orEmpty(), e.gone) }
    }
    when (val l = load) {
        Load.Busy -> Box(Modifier.fillMaxSize())
        is Load.Ok -> ArtifactWebView(l.v)
        is Load.Fail -> StateBlock(l.line)
    }
}

@Composable
private fun FileBody(c: AppContainer, f: FileItem) {
    val kind = ViewerLogic.kind(f)
    if (kind == FileKind.Other) { OtherFile(c, f); return }
    val load by produceState<Load<ByteArray>>(Load.Busy, f.path, f.modified) {
        value = try { Load.Ok(c.libraryApi.fileBytes(f.path)) }
        catch (e: LibraryException) { Load.Fail(if (e.gone) "Deleted" else if (e.offline) "Can't open it offline" else e.message.orEmpty(), e.gone) }
    }
    when (val l = load) {
        Load.Busy -> Box(Modifier.fillMaxSize())
        is Load.Fail -> StateBlock(l.line)
        is Load.Ok -> when (kind) {
            FileKind.Picture -> PictureBody(l.v)
            FileKind.Pdf -> PdfBody(l.v, f)
            FileKind.Text -> TextBody(l.v)
            FileKind.Other -> {}
        }
    }
}

/** Anything else: its type, name and size, and a button that hands it to another app. */
@Composable
fun OtherFileContent(f: FileItem, onOpenWith: () -> Unit, line: String? = null) {
    val c = Hearth.colors
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        FileTile(f, null, 64)
        Spacer(Modifier.height(12.dp))
        Text(f.name, style = HearthType.title, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(LibraryLogic.size(f.size), style = HearthType.body, color = c.textSecondary)
        Spacer(Modifier.height(12.dp))
        PillButton("Open with…", onOpenWith)
        if (line != null) Text(line, style = HearthType.body, color = c.error, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun OtherFile(c: AppContainer, f: FileItem) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var line by remember { mutableStateOf<String?>(null) }
    OtherFileContent(f, { scope.launch { line = LibraryShare.openWith(ctx, c, LibraryRef.File(f)) } }, line)
}

/** A picture, pinch to zoom, drag when zoomed, double tap back to fit. */
@Composable
fun PictureBody(bytes: ByteArray) {
    val bmp by produceState<Bitmap?>(null, bytes) { value = withContext(Dispatchers.Default) { Thumbs.decode(bytes, 2048) } }
    ZoomPicture(bmp)
}

@Composable
fun ZoomPicture(bmp: Bitmap?) {
    if (bmp == null) { Box(Modifier.fillMaxSize()); return }
    var scale by remember { mutableFloatStateOf(1f) }
    var ox by remember { mutableFloatStateOf(0f) }
    var oy by remember { mutableFloatStateOf(0f) }
    Box(
        Modifier.fillMaxSize().pointerInput(Unit) {
            detectTransformGestures { _, pan, zoom, _ ->
                scale = (scale * zoom).coerceIn(1f, 6f)
                if (scale == 1f) { ox = 0f; oy = 0f } else { ox += pan.x; oy += pan.y }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = ox; translationY = oy }, contentScale = ContentScale.Fit)
    }
}

@Composable
fun TextBody(bytes: ByteArray) {
    val c = Hearth.colors
    val text = remember(bytes) { String(bytes, 0, minOf(bytes.size, 400_000), Charsets.UTF_8) + if (bytes.size > 400_000) "\n…" else "" }
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(16.dp)) {
        Text(text, style = HearthType.code, color = c.text)
    }
}

/** A PDF, one page after another, with "1 of 3" over the page you are on. */
@Composable
private fun PdfBody(bytes: ByteArray, f: FileItem) {
    val ctx = LocalContext.current
    val c = Hearth.colors
    val opened by produceState<Pair<PdfRenderer, ParcelFileDescriptor>?>(null, bytes) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val file = File(ctx.cacheDir, "share").apply { mkdirs() }.let { File(it, "view.pdf") }
                file.writeBytes(bytes)
                val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                PdfRenderer(fd) to fd
            }.getOrNull()
        }
    }
    DisposableEffect(opened) { onDispose { opened?.let { runCatching { it.first.close(); it.second.close() } } } }
    val o = opened
    if (o == null) { StateBlock("Couldn't open that PDF"); return }
    val lock = remember(o) { Mutex() }
    val n = o.first.pageCount
    val state = rememberLazyListState()
    val current by remember { derivedStateOf { state.firstVisibleItemIndex + 1 } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val px = with(LocalDensity.current) { maxWidth.roundToPx() }.coerceIn(200, 1400)
        LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            itemsIndexed(List(n) { it }) { i, _ ->
                val page by produceState<Bitmap?>(null, i) {
                    value = withContext(Dispatchers.Default) {
                        lock.withLock {
                            runCatching {
                                o.first.openPage(i).use { p ->
                                    val h = (px * p.height.toFloat() / p.width).toInt().coerceAtLeast(1)
                                    Bitmap.createBitmap(px, h, Bitmap.Config.ARGB_8888).also { b -> b.eraseColor(android.graphics.Color.WHITE); p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                                }
                            }.getOrNull()
                        }
                    }
                }
                val b = page
                if (b != null) Image(b.asImageBitmap(), "Page ${i + 1} of $n", Modifier.fillMaxWidth().clip(RoundedCornerShape(2.dp)), contentScale = ContentScale.FillWidth)
                else Box(Modifier.fillMaxWidth().aspectRatio(0.707f).background(c.surface))
            }
        }
        PageBadge(current, n, Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp))
    }
}

@Composable
fun PageBadge(i: Int, n: Int, modifier: Modifier = Modifier) {
    val c = Hearth.colors
    Text("$i of $n", style = HearthType.caption, color = c.text, modifier = modifier.clip(RoundedCornerShape(12.dp)).background(c.scrim).padding(horizontal = 10.dp, vertical = 2.dp))
}
