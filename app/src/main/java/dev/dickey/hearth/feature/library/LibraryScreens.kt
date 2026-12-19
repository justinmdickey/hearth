package dev.dickey.hearth.feature.library

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.AppContainer
import dev.dickey.hearth.data.LibState
import dev.dickey.hearth.data.LibraryLogic
import dev.dickey.hearth.model.ArtifactItem
import dev.dickey.hearth.model.FileItem
import dev.dickey.hearth.model.LibSort
import dev.dickey.hearth.model.LibraryRef
import dev.dickey.hearth.model.Origin
import dev.dickey.hearth.ui.components.AppHeader
import dev.dickey.hearth.ui.components.ConnectionLine
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.HeaderAction
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.components.StateBlock
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ---------------- rows ----------------

/** The second line: the clock and the automation's name lead (the mark its chat messages carry), then the rest. */
@Composable
private fun SecondLine(origin: Origin?, rest: String) {
    val c = Hearth.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (origin != null) {
            HIcon(HIcons.Clock, null, c.textSecondary, 14.dp, Modifier.padding(end = 5.dp))
            Text(origin.name + " · ", style = HearthType.body, color = c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        }
        Text(rest, style = HearthType.body, color = c.textSecondary, maxLines = 1, softWrap = false)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ItemRow(title: String, origin: Origin?, rest: String, pinned: Boolean, shape: androidx.compose.ui.graphics.Shape, leading: (@Composable () -> Unit)?, onClick: () -> Unit, onLong: () -> Unit) {
    val c = Hearth.colors
    Row(
        Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(shape).background(c.surface)
            .combinedClickable(role = Role.Button, onClickLabel = "Open $title", onLongClickLabel = "Actions", onClick = onClick, onLongClick = onLong)
            .heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, style = HearthType.rowTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            SecondLine(origin, rest)
        }
        if (pinned) HIcon(HIcons.Pin, "Pinned", c.textMuted, 18.dp)
    }
}

private fun shapeAt(i: Int, n: Int) = RoundedCornerShape(topStart = if (i == 0) 14.dp else 0.dp, topEnd = if (i == 0) 14.dp else 0.dp, bottomStart = if (i == n - 1) 14.dp else 0.dp, bottomEnd = if (i == n - 1) 14.dp else 0.dp)

@Composable
fun ArtifactRow(a: ArtifactItem, i: Int, n: Int, onOpen: () -> Unit, onActions: () -> Unit) =
    ItemRow(a.title, a.automation, LibraryLogic.day(a.created), a.pinned, shapeAt(i, n), null, onOpen, onActions)

/** A file's tile: its picture when it has one, else its type in letters. */
@Composable
fun FileTile(f: FileItem, thumb: Bitmap?, size: Int = 40) {
    val c = Hearth.colors
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(if (size > 48) 10.dp else 6.dp)).background(c.raised), contentAlignment = Alignment.Center) {
        if (thumb != null) Image(thumb.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(LibraryLogic.tile(f.type), style = HearthType.settingsLabel, color = c.textSecondary, maxLines = 1)
    }
}

@Composable
fun FileRow(f: FileItem, i: Int, n: Int, thumb: suspend (FileItem) -> Bitmap?, onOpen: () -> Unit, onActions: () -> Unit) {
    var bmp by remember(f.path, f.modified) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(f.path, f.modified) { if (f.isPicture) bmp = thumb(f) }
    ItemRow(f.name, f.automation, LibraryLogic.size(f.size) + " · " + LibraryLogic.day(f.modified), f.pinned, shapeAt(i, n), { FileTile(f, bmp) }, onOpen, onActions)
}

/** An Artifacts grid card: a picture of the page (its type tile until, or unless, it renders), then the title and the day. Tap opens, long press or the corner opens actions. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ArtifactCard(a: ArtifactItem, thumb: suspend (ArtifactItem, dev.dickey.hearth.ui.theme.HearthColors, Boolean) -> Bitmap?, onOpen: () -> Unit, onActions: () -> Unit) {
    val c = Hearth.colors
    val dark = c.background.red < 0.5f
    var bmp by remember(a.id, a.created, dark) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(a.id, a.created, dark) { bmp = thumb(a, c, dark) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface)
            .combinedClickable(onClickLabel = "Open ${a.title}", onLongClickLabel = "Actions", onLongClick = onActions, onClick = onOpen),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(4f / 3f).background(c.raised), contentAlignment = Alignment.Center) {
            val b = bmp
            if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text("HTML", style = HearthType.settingsLabel, color = c.textSecondary)
            if (a.pinned) Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) { HIcon(HIcons.Pin, "Pinned", c.textSecondary, 18.dp) }
        }
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(a.title, style = HearthType.rowTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            SecondLine(a.automation, LibraryLogic.day(a.created))
        }
    }
}

// ---------------- list page ----------------

/** The page itself, without any state of its own beyond the search box: header, search, sort, the rows, the Undo line. */
@Composable
fun <T> LibraryListContent(
    title: String, state: LibState<T>, sorts: List<LibSort>, emptyLine: String,
    onBack: (() -> Unit)?, onQuery: (String) -> Unit, onSort: (LibSort) -> Unit, onUndo: () -> Unit,
    problem: String?, onProblemDismiss: () -> Unit,
    searchOpen: Boolean = false, searchText: String = "", grid: Boolean = false,
    row: @Composable (item: T, index: Int, count: Int) -> Unit,
) {
    val c = Hearth.colors
    var searching by remember { mutableStateOf(searchOpen) }
    var text by remember { mutableStateOf(searchText) }
    var sortOpen by remember { mutableStateOf(false) }
    LaunchedEffect(text) { if (text != state.query) { delay(250); onQuery(text) } }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            AppHeader(
                title, onBack = onBack,
                actions = listOf(
                    HeaderAction(HIcons.Search, if (searching) "Close search" else "Search", if (searching) c.accentText else null) { if (searching) { searching = false; text = ""; onQuery("") } else searching = true },
                    HeaderAction(HIcons.Sort, "Sort") { sortOpen = true },
                ),
                titleContent = if (searching) ({ SearchField(text) { text = it } }) else null,
            )
            ConnectionLine(if (state.offline) "Offline" else null)
            when {
                state.items.isEmpty() && state.loaded && !state.loading -> StateBlock(if (state.query.isNotBlank()) "No matches" else emptyLine)
                state.items.isEmpty() -> Box(Modifier.fillMaxSize())
                grid -> androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                    androidx.compose.foundation.lazy.grid.GridCells.Fixed(2), Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = if (state.pendingTitle != null) 72.dp else 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                ) { items(state.items.size, key = { keyOf(state.items[it]) }) { i -> row(state.items[i], i, state.items.size) } }
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 4.dp, bottom = if (state.pendingTitle != null) 72.dp else 12.dp)) {
                    itemsIndexed(state.items, key = { _, it -> keyOf(it) }) { i, it -> row(it, i, state.items.size) }
                }
            }
        }
        Box(Modifier.align(Alignment.TopEnd).padding(top = 48.dp)) {
            DropdownMenu(sortOpen, { sortOpen = false }, containerColor = c.raised, shape = RoundedCornerShape(12.dp)) {
                sorts.forEach { s ->
                    DropdownMenuItem(
                        text = { Text(s.label, style = HearthType.rowTitle, color = if (s == state.sort) c.accentText else c.text) },
                        onClick = { sortOpen = false; onSort(s) }, modifier = Modifier.widthIn(min = 160.dp).heightIn(min = 48.dp),
                    )
                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter)) {
            problem?.let { Text(it, style = HearthType.body, color = c.error, modifier = Modifier.fillMaxWidth().background(c.raised).clickable(onClick = onProblemDismiss).padding(16.dp)) }
            if (state.pendingTitle != null) UndoLine(state.pendingTitle, onUndo)
        }
    }
}

private fun keyOf(it: Any?): Any = when (it) { is ArtifactItem -> it.id; is FileItem -> it.path; else -> it.hashCode() }

@Composable
private fun RowScope.SearchField(text: String, onText: (String) -> Unit) {
    val c = Hearth.colors
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    BasicTextField(
        text, onText, singleLine = true, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText),
        modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = "Search" },
        decorationBox = { inner -> Box { if (text.isEmpty()) Text("Search", style = HearthType.rowTitle, color = c.textMuted); inner() } },
    )
}

@Composable
fun UndoLine(title: String, onUndo: () -> Unit) {
    val c = Hearth.colors
    Row(
        Modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth().height(48.dp).clip(RoundedCornerShape(12.dp)).background(c.raised).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Deleted", style = HearthType.body, color = c.textSecondary)
        Text(" $title", style = HearthType.body, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        TextAction("Undo", onUndo)
    }
}

// ---------------- the two screens ----------------

@Composable
fun ArtifactsScreen(c: AppContainer, onOpen: (ArtifactItem) -> Unit, onShowInChat: (LibraryRef) -> Unit) {
    val list = c.library.artifacts
    val st by list.state.collectAsState()
    val problem by list.problem.collectAsState()
    val scope = rememberCoroutineScope()
    var acting by remember { mutableStateOf<ArtifactItem?>(null) }
    LaunchedEffect(Unit) { c.library.restoreSort(); list.refresh() }
    LibraryListContent(
        "Artifacts", st, listOf(LibSort.Newest, LibSort.Name), "No artifacts yet", null,
        onQuery = { scope.launch { list.search(it) } }, onSort = { scope.launch { list.sort(it) } }, onUndo = list::undo, problem = problem, onProblemDismiss = list::clearProblem, grid = true,
    ) { a, _, _ -> ArtifactCard(a, c.artifactThumbs::get, { onOpen(a) }, { acting = a }) }
    acting?.let { a ->
        ActionsSheet(
            LibraryRef.Artifact(a), st.offline, c, { acting = null }, current = c.sessions.current.value,
            onPin = { scope.launch { list.pin(a, !a.pinned) } }, onRename = { name -> scope.launch { list.rename(a, name) } },
            onDelete = { list.delete(a) }, onShowInChat = onShowInChat,
        )
    }
}

@Composable
fun FilesScreen(c: AppContainer, onBack: () -> Unit, onOpen: (FileItem) -> Unit, onShowInChat: (LibraryRef) -> Unit) {
    val list = c.library.files
    val st by list.state.collectAsState()
    val problem by list.problem.collectAsState()
    val scope = rememberCoroutineScope()
    var acting by remember { mutableStateOf<FileItem?>(null) }
    LaunchedEffect(Unit) { c.library.restoreSort(); list.refresh() }
    LibraryListContent(
        "Files", st, listOf(LibSort.Newest, LibSort.Name, LibSort.Size), "No files yet", onBack,
        onQuery = { scope.launch { list.search(it) } }, onSort = { scope.launch { list.sort(it) } }, onUndo = list::undo, problem = problem, onProblemDismiss = list::clearProblem,
    ) { f, i, n -> FileRow(f, i, n, c.thumbs::get, { onOpen(f) }, { acting = f }) }
    acting?.let { f ->
        ActionsSheet(
            LibraryRef.File(f), st.offline, c, { acting = null }, current = c.sessions.current.value,
            onPin = { scope.launch { list.pin(f, !f.pinned) } }, onRename = { name -> scope.launch { list.rename(f, name) } },
            onDelete = { list.delete(f) }, onShowInChat = onShowInChat,
        )
    }
}
