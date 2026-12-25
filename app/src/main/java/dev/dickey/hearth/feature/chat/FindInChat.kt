package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Find in chat, as it is drawn: the bar in place of the header, the marks behind the words, and the way to the match. What counts
 * as a match is [FindLogic], what a message says is [FindWords].
 */
class FindUi(
    /** Whether the whole chat is on this phone. */
    val older: FindLogic.Older = FindLogic.Older.Done,
    /** Get what is missing of it, if anything is. */
    val onLook: () -> Unit = {},
    val onClose: () -> Unit = {},
    /** What is in the field when it opens. */
    val start: String = "",
)

/** One text on screen: what it says and where. */
internal class FindSpot {
    var at: LayoutCoordinates? = null
    var layout by mutableStateOf<TextLayoutResult?>(null)
    val bring = BringIntoViewRequester()
    val text: String get() = layout?.layoutInput?.text?.text.orEmpty()
}

/** The texts and blocks one line of the chat has on screen. */
internal class FindRow(val state: FindState, private val key: String) {
    private val spots = LinkedHashSet<FindSpot>()
    val blocks = HashMap<Int, BringIntoViewRequester>()
    /** Goes up when something on screen came or went. */
    var seen by mutableIntStateOf(0); private set
    val pieces: List<String> get() = state.words[key].orEmpty()
    /** The match we are at: its letters, or, where they are drawn as something else, its block. */
    var hit by mutableStateOf<Pair<FindSpot, IntRange>?>(null)
    var block by mutableIntStateOf(-1)
    /** A piece that is not drawn: the fold it is in opens. */
    var want by mutableStateOf<String?>(null)
    fun add(s: FindSpot) { spots += s; seen++ }
    fun drop(s: FindSpot) { spots -= s; seen++ }
    fun drawn(): List<FindSpot> = spots.filter { it.at?.isAttached == true && it.layout != null }.map { it to it.at!!.positionInRoot() }.sortedWith(compareBy({ it.second.y }, { it.second.x })).map { it.first }
    fun clear() { hit = null; block = -1; want = null }
}

internal val LocalFindRow = compositionLocalOf<FindRow?> { null }

/** The search of one chat while it is on screen. */
internal class FindState {
    var open by mutableStateOf(false)
    var query by mutableStateOf(FindLogic.Query(""))
    var found by mutableStateOf(FindLogic.Found())
    /** The query [found] is for. */
    var of by mutableStateOf(FindLogic.Query(""))
    /** Goes up when we are to go to the match, not only to know it. */
    var go by mutableIntStateOf(0)
    /** The match stays in view until the person scrolls. */
    var kept = false
    var moving = false
    /** What each line says, by its key. */
    var words by mutableStateOf<Map<String, List<String>>>(emptyMap())
    val rows = HashMap<String, FindRow>()
    /** We are at a match: the chat does not run on to its end under the person's eyes. */
    val holds get() = open && found.current != null
    fun row(key: String): FindRow = rows.getOrPut(key) { FindRow(this, key) }
    fun step(up: Boolean) { found = if (up) found.up() else found.down(); go++ }
    fun end() { open = false; query = FindLogic.Query(""); of = query; found = FindLogic.Found(); words = emptyMap(); kept = false; rows.values.forEach { it.clear() }; rows.clear() }
}

private val ROOM = 56.dp

/** Searches [rows] as they change and goes to the match. [keys] are the lines on screen, [fold] what stands closed over a line that is not there. */
@Composable
internal fun FindIn(s: FindState, rows: List<Row>, keys: List<String>, list: LazyListState, live: (String) -> String, fold: (key: String) -> String?, onOpenFold: (String) -> Unit, onHold: () -> Unit) {
    val now by rememberUpdatedState(rows); val shown by rememberUpdatedState(keys); val text by rememberUpdatedState(live)
    val foldOf by rememberUpdatedState(fold); val openFold by rememberUpdatedState(onOpenFold); val hold by rememberUpdatedState(onHold)
    val room = with(LocalDensity.current) { ROOM.toPx() }
    LaunchedEffect(s) {
        val known = HashMap<Row, List<String>>()
        snapshotFlow { Triple(now, s.query, text) }.conflate().collect { (all, query, live) ->
            val lines = withContext(Dispatchers.Default) {
                val next = all.associateWith { r -> known[r]?.takeIf { (r as? Row.Message)?.item !is AssistantItem } ?: FindWords.of(r, live) }
                known.clear(); known.putAll(next)
                all.map { FindLogic.Line(it.key, next.getValue(it)) }.filter { it.pieces.isNotEmpty() }
            }
            val fresh = query != s.of
            val was = if (fresh) FindLogic.Found() else s.found
            val got = withContext(Dispatchers.Default) { FindLogic.search(lines, query, was) }
            s.words = lines.associate { it.key to it.pieces }
            // Stepped on meanwhile: the place of now counts.
            s.found = if (!fresh && s.found != was) FindLogic.search(lines, query, s.found) else got
            s.of = query
            if (got.current != null && (fresh || was.current == null)) s.go++
            if (query.isBlank) s.kept = false
            delay(100)
        }
    }
    val current = s.found.current
    val row = current?.let { s.row(it.key) }
    // Where the match is drawn; again when the line comes back on screen or something in it opens.
    LaunchedEffect(current, s.of, row?.seen) {
        s.rows.values.forEach { if (it !== row) it.clear() }
        if (current == null || row == null) return@LaunchedEffect
        repeat(20) { n ->
            withFrameNanos { }
            val spots = row.drawn()
            val at = FindLogic.locate(row.pieces, current, s.of, spots.map { it.text })
            if (at != null) { row.hit = spots[at.index] to at.range; row.block = -1; row.want = null; return@LaunchedEffect }
            if (spots.isNotEmpty() || n > 3) {
                row.hit = null
                val words = (now.firstOrNull { it.key == current.key } as? Row.Message)?.item as? AssistantItem
                row.block = if (words == null) 0 else FindWords.blockOf(text(words.text), current.piece)
                row.want = row.pieces.getOrNull(current.piece)
            }
        }
    }
    suspend fun bring() {
        val r = s.found.current?.let { s.rows[it.key] } ?: return
        withTimeoutOrNull(700) { snapshotFlow { r.hit != null || r.block >= 0 }.first { it } }
        // A fold that opens gives the letters a moment later.
        if (r.hit == null) withTimeoutOrNull(250) { snapshotFlow { r.hit != null }.first { it } }
        val hit = r.hit
        if (hit == null) { r.blocks[r.block]?.bringIntoView(); return }
        val b = hit.first.layout?.let { l -> runCatching { l.getPathForRange(hit.second.first, hit.second.last + 1).getBounds() }.getOrNull() } ?: return
        hit.first.bring.bringIntoView(Rect(b.left - room / 2, b.top - room, b.right + room / 2, b.bottom + room))
    }
    LaunchedEffect(s.go) {
        val m = s.found.current ?: return@LaunchedEffect
        s.moving = true; s.kept = true; hold()
        try {
            var i = shown.indexOf(m.key)
            if (i < 0) { openFold(foldOf(m.key) ?: return@LaunchedEffect); i = withTimeoutOrNull(1000) { snapshotFlow { shown.indexOf(m.key) }.first { it >= 0 } } ?: return@LaunchedEffect }
            if (list.layoutInfo.visibleItemsInfo.none { it.key == m.key }) list.scrollToItem(i)
            bring()
        } finally { s.moving = false }
    }
    LaunchedEffect(list) { snapshotFlow { list.isScrollInProgress }.collect { if (it && !s.moving) s.kept = false } }
    // The keyboard and the message box take room: the match we went to stays clear of them.
    LaunchedEffect(list) { snapshotFlow { list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset }.collectLatest { delay(60); if (s.kept && !s.moving) { s.moving = true; try { bring() } finally { s.moving = false } } } }
}

/** In place of the header: the field, where we are, older, newer, close. */
@Composable
internal fun FindBar(s: FindState, ui: FindUi, older: FindLogic.Older) {
    val c = Hearth.colors
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var field by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(ui.start, TextRange(ui.start.length))) }
    LaunchedEffect(field.text) { s.query = FindLogic.Query(field.text) }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() }; keyboard?.show() }
    val line = if (s.of != s.query) "" else FindLogic.line(s.of, s.found, older)
    val any = s.found.matches.isNotEmpty()
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                field, { field = it }, singleLine = true, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { s.step(up = true) }),
                modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = LABEL },
                decorationBox = { inner -> Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) { if (field.text.isEmpty()) Text(LABEL, style = HearthType.rowTitle, color = c.textMuted, maxLines = 1); inner() } },
            )
            IconTap(HIcons.ChevronUp, "Older match", if (any) c.text else c.textMuted, { if (any) s.step(up = true) })
            IconTap(HIcons.ChevronDown, "Newer match", if (any) c.text else c.textMuted, { if (any) s.step(up = false) })
            IconTap(HIcons.Close, "Close search", c.text, ui.onClose)
        }
        // Its room is there before it says something, so the chat does not move.
        Text(line, style = HearthType.caption, color = c.textSecondary, modifier = Modifier.fillMaxWidth().heightIn(min = 24.dp).padding(start = 16.dp, end = 16.dp, bottom = 6.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }
}

private const val LABEL = "Find in chat"

/** A text whose matches are marked while a search is open; else, and outside the lines of a chat, the plain one. */
@Composable
internal fun FindText(
    text: AnnotatedString, modifier: Modifier = Modifier, color: Color = Color.Unspecified, fontSize: TextUnit = TextUnit.Unspecified, fontStyle: FontStyle? = null, fontFamily: FontFamily? = null,
    textAlign: TextAlign? = null, overflow: TextOverflow = TextOverflow.Clip, softWrap: Boolean = true, maxLines: Int = Int.MAX_VALUE, onTextLayout: (TextLayoutResult) -> Unit = {}, style: TextStyle = androidx.compose.material3.LocalTextStyle.current,
) {
    val row = LocalFindRow.current
    val spot = if (row == null) null else rememberSpot(row)
    Text(
        text, if (row == null || spot == null) modifier else modifier.marks(row, spot), color, fontSize = fontSize, fontStyle = fontStyle, fontFamily = fontFamily, textAlign = textAlign, overflow = overflow, softWrap = softWrap, maxLines = maxLines,
        onTextLayout = { spot?.layout = it; onTextLayout(it) }, style = style,
    )
}

@Composable
internal fun FindText(
    text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified, fontSize: TextUnit = TextUnit.Unspecified, fontStyle: FontStyle? = null, fontFamily: FontFamily? = null,
    textAlign: TextAlign? = null, overflow: TextOverflow = TextOverflow.Clip, softWrap: Boolean = true, maxLines: Int = Int.MAX_VALUE, onTextLayout: (TextLayoutResult) -> Unit = {}, style: TextStyle = androidx.compose.material3.LocalTextStyle.current,
) = FindText(remember(text) { AnnotatedString(text) }, modifier, color, fontSize, fontStyle, fontFamily, textAlign, overflow, softWrap, maxLines, onTextLayout, style)

@Composable
private fun rememberSpot(row: FindRow): FindSpot {
    val spot = remember(row) { FindSpot() }
    DisposableEffect(row) { row.add(spot); onDispose { row.drop(spot) } }
    return spot
}

/** Behind the letters, so that nothing is laid out again. */
@Composable
private fun Modifier.marks(row: FindRow, spot: FindSpot): Modifier {
    val c = Hearth.colors
    val query = row.state.of; val layout = spot.layout; val pieces = row.pieces
    val all = remember(query, layout, pieces) { if (layout == null) emptyList() else query.ranges(spot.text).takeIf { it.isNotEmpty() && FindLogic.says(pieces, spot.text) }.orEmpty() }
    return onGloballyPositioned { spot.at = it }.bringIntoViewRequester(spot.bring).drawBehind {
        val at = row.hit?.takeIf { it.first === spot }?.second
        if (layout != null) all.forEach { r -> drawPath(layout.getPathForRange(r.first, r.last + 1), if (r.first == at?.first) c.accent.copy(alpha = CURRENT) else c.accentMuted) }
    }
}

/** The match we are at, over the soft [dev.dickey.hearth.ui.theme.HearthColors.accentMuted] of the others. */
private const val CURRENT = 0.5f

/** One block of an answer: marked as a whole when the match is drawn in it as something other than text. */
@Composable
internal fun FindBlock(index: Int, content: @Composable () -> Unit) {
    val row = LocalFindRow.current
    if (row == null) { Box { content() }; return }
    val bring = remember(row) { BringIntoViewRequester() }
    DisposableEffect(row, index) { row.blocks[index] = bring; onDispose { if (row.blocks[index] === bring) row.blocks.remove(index) } }
    Box(Modifier.bringIntoViewRequester(bring).then(if (row.block == index) Modifier.clip(RoundedCornerShape(12.dp)).background(Hearth.colors.accentMuted) else Modifier)) { content() }
}

/** Something closed that holds [words]: it opens when the match we are at is one of them, and stays open. */
@Composable
internal fun FindOpens(words: () -> List<String>, open: () -> Unit) {
    val want = LocalFindRow.current?.want ?: return
    LaunchedEffect(want) { if (withContext(Dispatchers.Default) { want in words() }) open() }
}
