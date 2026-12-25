package dev.dickey.hearth.feature.chat

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import dev.dickey.hearth.feature.chat.FindText as Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import dev.dickey.hearth.reply.CalcExpr
import dev.dickey.hearth.reply.Highlighter
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.TexInline
import dev.dickey.hearth.reply.TexNode
import dev.dickey.hearth.reply.Tok
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.IconTap
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthColors
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

// ---------- shared ----------

@Composable
private fun Plate(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Hearth.colors.surface)) { content() }
}

/** The key under which a block keeps what the person did to it (slider, sort, picked point). */
@Composable
private fun stateKey(block: Int, what: String): String = LocalMsg.current.key + "#" + block + what

@Composable
private fun rememberUi(key: String, default: String): Pair<String, (String) -> Unit> {
    val st = LocalReplyEnv.current.state
    return (st[key] ?: default) to { v: String -> st[key] = v }
}

fun highlighted(text: String, lang: String, c: HearthColors): AnnotatedString = buildAnnotatedString {
    append(text)
    Highlighter.spans(text, lang).forEach { t ->
        val st = when (t.kind) {
            Tok.Keyword -> SpanStyle(fontWeight = FontWeight.Bold)
            Tok.Comment -> SpanStyle(color = c.textMuted, fontStyle = FontStyle.Italic)
            Tok.Number, Tok.Name -> SpanStyle(color = c.accentText)
            Tok.Str -> SpanStyle(color = c.textSecondary)
            Tok.Plain -> null
        }
        if (st != null) addStyle(st, t.start, t.end)
    }
}

@Composable
fun FullScreen(title: String, onClose: () -> Unit, actions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    val c = Hearth.colors
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(c.background).windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                IconTap(HIcons.Back, "Back", c.text, onClose)
                Text(title, style = HearthType.title, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                actions()
            }
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        }
    }
}

// ---------- code ----------

@Composable
fun CodeBlockView(b: MdBlock.Code, soft: SoftRuns? = null) {
    val c = Hearth.colors
    val env = LocalReplyEnv.current
    val clip = LocalClipboardManager.current
    val text = remember(b) { highlighted(b.text, b.lang, c) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.surface)) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(b.lang, style = HearthType.caption, color = c.textMuted, modifier = Modifier.weight(1f))
            IconTap(HIcons.Copy, "Copy code", c.textSecondary, { clip.setText(AnnotatedString(b.text)) })
            IconTap(HIcons.Expand, "Full screen", c.textSecondary, { env.openCode(b.lang, b.text) })
        }
        Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
            SoftText(text, soft) { m, onLayout -> Text(text, style = HearthType.code, color = c.text, modifier = m, onTextLayout = onLayout) }
        }
    }
}

@Composable
fun CodeFullScreen(lang: String, code: String, onClose: () -> Unit) {
    val c = Hearth.colors
    val clip = LocalClipboardManager.current
    var wrap by remember { mutableStateOf(false) }
    val text = remember(code, lang, c) { highlighted(code, lang, c) }
    FullScreen(lang.ifBlank { "Code" }, onClose, actions = {
        IconTap(HIcons.Wrap, if (wrap) "Don't wrap lines" else "Wrap lines", if (wrap) c.accentText else c.textSecondary, { wrap = !wrap })
        IconTap(HIcons.Copy, "Copy code", c.textSecondary, { clip.setText(AnnotatedString(code)) })
    }) {
        Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
            if (!wrap) Text((1..code.lines().size).joinToString("\n"), style = HearthType.code, color = c.textMuted, textAlign = TextAlign.End, modifier = Modifier.padding(end = 12.dp))
            Text(text, style = HearthType.code, color = c.text, softWrap = wrap, modifier = if (wrap) Modifier.weight(1f) else Modifier.horizontalScroll(rememberScrollState()))
        }
    }
}

/** Set around what may only be looked at: a card on Home, written by the assistant. Nothing in it answers a tap. */
val LocalStill = androidx.compose.runtime.staticCompositionLocalOf { false }

@Composable
private fun Modifier.tapUnless(still: Boolean, label: String, onTap: () -> Unit): Modifier = if (still) this else clickable(onClickLabel = label, onClick = onTap)

// ---------- table ----------

/** [lengths]: a column of comparable amounts gets quiet bars beside its numbers ([TableLogic.bars]). A `ui` block says itself where it wants bars. */
@Composable
fun TableView(b: MdBlock.Table, index: Int, lengths: Boolean = false) {
    val c = Hearth.colors
    val still = LocalStill.current
    val (sortState, setSort) = rememberUi(stateKey(index, "sort"), "")
    val sortCol = sortState.substringBefore(':', "").toIntOrNull()
    val asc = sortState.substringAfter(':', "") == "asc"
    val said = remember(b) { b.rows.map { r -> r.map { it.joinToString("") { s -> s.text } } } }
    // The rows in the order they are drawn, by their place in the table.
    val order = remember(b, sortState) { if (sortCol == null || sortCol >= b.header.size) b.rows.indices.toList() else TableLogic.order(said.map { it.getOrElse(sortCol) { "" } }, asc) }
    val rows = order.map { b.rows[it] }
    val bars = remember(b, lengths) { if (lengths && !still) TableLogic.bars(b.header.map { h -> h.joinToString("") { it.text } }, said) else null }
    val tm = androidx.compose.ui.text.rememberTextMeasurer()
    val number = if (bars == null) androidx.compose.ui.unit.IntSize.Zero else said.map { tm.measure(it.getOrElse(bars.col) { "" }, HearthType.rowTitle, maxLines = 1, softWrap = false).size }.maxBy { it.width }
    val cols = b.header.size
    fun len(col: Int) = max(b.header[col].sumOf { it.text.length }, rows.maxOfOrNull { r -> r.getOrNull(col)?.sumOf { it.text.length } ?: 0 } ?: 0).coerceIn(4, 28)
    val weights = (0 until cols).map { len(it) }
    val scroll = false
    // A column stands left or right as one, its heading too ([TableLogic.rights]).
    val aligns = (0 until cols).map { i -> if (b.right.getOrNull(i) == true) TextAlign.End else TextAlign.Start }
    // A column without a heading holds what a row had too much: most of its cells are empty and say nothing.
    val named = b.header.map { h -> h.any { it.text.isNotBlank() } }
    fun sortBy(i: Int) = "Sort by " + if (named[i]) b.header[i].joinToString("") { it.text } else "column ${i + 1}"
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
    // Narrow (or many columns): each row becomes a small stack, "Header  value". Nothing scrolls sideways.
    val stacked = cols > 2 && (cols > 4 || maxWidth < (weights.sum() * 8 + cols * 16).dp)
    if (stacked) Column(Modifier.fillMaxWidth()) {
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            b.header.forEachIndexed { i, h ->
                if (!named[i]) return@forEachIndexed
                val mark = if (sortCol == i) (if (asc) " ↑" else " ↓") else ""
                Text(h.joinToString("") { it.text } + mark, style = HearthType.captionHeading, color = if (sortCol == i) c.accentText else c.textMuted,
                    modifier = Modifier.heightIn(min = if (still) 0.dp else 40.dp).tapUnless(still, sortBy(i)) { setSort(when { sortCol != i -> "$i:asc"; asc -> "$i:desc"; else -> "" }) }.padding(horizontal = 8.dp, vertical = 12.dp))
            }
        }
        rows.forEach { r ->
            HorizontalDivider(color = c.hairline)
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                (0 until cols).forEach { i ->
                    val spans = r.getOrNull(i).orEmpty()
                    if (i == 0) LinkText(spansToAnnotated(spans, c), style = HearthType.rowTitle.copy(fontWeight = FontWeight.SemiBold), color = c.text)
                    else if (named[i] || spans.any { it.text.isNotEmpty() }) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(b.header[i].joinToString("") { it.text }, style = HearthType.caption, color = c.textMuted, modifier = Modifier.weight(0.4f))
                        if (spans.all { it.text.isEmpty() }) Text("–", style = HearthType.body, color = c.textMuted, modifier = Modifier.weight(0.6f))
                        else LinkText(spansToAnnotated(spans, c), style = HearthType.body, color = c.text, modifier = Modifier.weight(0.6f))
                    }
                }
            }
        }
    } else
    Box(Modifier.fillMaxWidth()) {
        Column(if (scroll) Modifier.width((weights.sum() * 9 + cols * 16).dp) else Modifier.fillMaxWidth()) {
            // A column's share counts its padding too, so that a short first column ("Mon") keeps room for its word.
            fun cellMod(i: Int) = if (scroll) Modifier.width((weights[i] * 9 + 16).dp) else Modifier.weight(weights[i] * 8f + 16f)
            Row(Modifier.fillMaxWidth()) {
                b.header.forEachIndexed { i, h ->
                    val mark = if (sortCol == i) (if (asc) " ↑" else " ↓") else ""
                    Text(
                        h.joinToString("") { it.text }.uppercase() + mark, style = HearthType.captionHeading, color = if (sortCol == i) c.accentText else c.textMuted,
                        textAlign = aligns[i],
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = cellMod(i).tapUnless(still, sortBy(i)) {
                            setSort(when { sortCol != i -> "$i:asc"; asc -> "$i:desc"; else -> "" })
                        }.heightIn(min = 40.dp).padding(horizontal = 8.dp, vertical = 12.dp),
                    )
                }
            }
            rows.forEachIndexed { at, r ->
                HorizontalDivider(color = c.hairline)
                Row(Modifier.fillMaxWidth()) {
                    (0 until cols).forEach { i ->
                        val spans = r.getOrNull(i).orEmpty()
                        val part = if (bars?.col == i) bars.parts[order[at]] else null
                        // Nothing is a quiet dash, as on the desktop.
                        if (named[i] && spans.all { it.text.isEmpty() }) Text("–", style = HearthType.rowTitle, color = c.textMuted, textAlign = aligns[i], modifier = cellMod(i).padding(horizontal = 8.dp, vertical = 12.dp))
                        else LinkText(spansToAnnotated(spans, c), style = HearthType.rowTitle, color = c.text, textAlign = aligns[i], modifier = cellMod(i).then(if (part == null) Modifier else Modifier.lengthBar(part, number, c.track)).padding(horizontal = 8.dp, vertical = 12.dp))
                    }
                }
            }
        }
    }
    }
}

/**
 * A quiet bar in the free room before a cell's number, [number] being the size of the widest one of the column: all begin at the same place.
 * It takes no room of its own, says nothing the number does not, and is left out where it would be too short to compare.
 */
private fun Modifier.lengthBar(part: Double, number: androidx.compose.ui.unit.IntSize, color: Color) = drawBehind {
    val to = size.width - 20.dp.toPx() - number.width; val from = maxOf(8.dp.toPx(), to - 160.dp.toPx()); val h = 6.dp.toPx()
    if (to - from >= 40.dp.toPx()) drawRoundRect(color, Offset(from, 12.dp.toPx() + (number.height - h) / 2), Size(((to - from) * part.toFloat()).coerceAtLeast(3.dp.toPx()), h), CornerRadius(h / 2))
}

// ---------- checklist ----------

@Composable
fun ChecklistView(b: MdBlock.Checklist, index: Int, soft: SoftRuns? = null) {
    val c = Hearth.colors
    val env = LocalReplyEnv.current
    val msg = LocalMsg.current
    val saved by (env.checks?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, List<Boolean>>()) }).collectAsState()
    val initial = remember(b) { b.items.map { it.checked } }
    Column(Modifier.fillMaxWidth()) {
        b.items.forEachIndexed { i, item ->
            val tick = stateKey(index, "c$i")
            val local = env.state[tick]
            val on = when {
                msg.entryId != null && env.checks != null -> saved["${msg.entryId}:${b.index}"]?.getOrNull(i) ?: item.checked
                local != null -> local == "1"
                else -> item.checked
            }
            val label = item.spans.joinToString("") { it.text }
            val from = if (soft == null) 0 else b.items.take(i).sumOf { SoftStream.of(it.spans) }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(role = Role.Checkbox) {
                    val next = !on
                    if (msg.entryId != null && env.checks != null) env.checks.set(msg.entryId, b.index, i, next, b.items.size, initial)
                    else env.state[tick] = if (next) "1" else "0"
                }.semantics(mergeDescendants = true) { stateDescription = if (on) "Done" else "Not done" },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier.softMark(soft, from).size(24.dp).clip(CircleShape).then(if (on) Modifier.background(c.accent) else Modifier.border(1.5.dp, c.track, CircleShape)),
                    contentAlignment = Alignment.Center,
                ) { if (on) HIcon(HIcons.Check, null, c.onAccent, size = 16.dp) }
                val words = spansToAnnotated(item.spans, c)
                SoftText(words, soft, from) { m, onLayout -> LinkText(words, style = HearthType.rowTitle, color = if (on) c.textSecondary else c.text, modifier = Modifier.weight(1f).then(m).semantics { contentDescription = label }, onTextLayout = onLayout) }
            }
        }
    }
}

// ---------- callout ----------

@Composable
fun CalloutView(b: MdBlock.Callout, soft: SoftRuns? = null) {
    val c = Hearth.colors
    val tone = when (b.kind) { CalloutKind.Note -> c.info; CalloutKind.Tip -> c.success; CalloutKind.Important -> c.accentText; CalloutKind.Warning -> c.warning; CalloutKind.Caution -> c.error }
    // Treatment D (issue #5): colour only at block level — a low-saturation tint, a 3px state-coloured
    // left edge, the head line in `text` at weight 500 and the body in `textSecondary`. The kind label
    // is the word, so no state is carried by colour alone.
    val tint = when (b.kind) { CalloutKind.Note -> c.infoTint; CalloutKind.Tip -> c.successTint; CalloutKind.Important -> c.accentMuted; CalloutKind.Warning -> c.warningTint; CalloutKind.Caution -> c.errorTint }
    Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min).clip(RoundedCornerShape(10.dp)).background(tint)) {
        Box(Modifier.softMark(soft).padding(vertical = 8.dp).width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(tone))
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(b.kind.label, style = HearthType.label, color = c.text)
            val words = spansToAnnotated(b.spans, c)
            SoftText(words, soft) { m, onLayout -> LinkText(words, style = HearthType.body, color = c.textSecondary, modifier = m, onTextLayout = onLayout) }
        }
    }
}

// ---------- math ----------

@Composable
fun TexView(nodes: List<TexNode>, size: Float = 20f, color: Color = Hearth.colors.text) {
    Row(verticalAlignment = Alignment.CenterVertically) { nodes.forEach { TexNodeView(it, size, color) } }
}

@Composable
private fun TexNodeView(n: TexNode, size: Float, color: Color) {
    when (n) {
        is TexNode.Atom -> Text(n.text, color = color, fontSize = size.sp, fontStyle = if (n.upright) FontStyle.Normal else FontStyle.Italic, fontFamily = FontFamily.Serif)
        is TexNode.Space -> Spacer(Modifier.width((size * n.em).dp))
        is TexNode.Frac -> Column(Modifier.padding(horizontal = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            TexView(n.num, size * 0.8f, color)
            Box(Modifier.fillMaxWidth().height(1.dp).background(color))
            TexView(n.den, size * 0.8f, color)
        }
        is TexNode.Root -> Row(verticalAlignment = Alignment.CenterVertically) {
            n.index?.let { TexView(it, size * 0.55f, color) }
            Text("√", color = color, fontSize = (size * 1.2f).sp, fontFamily = FontFamily.Serif)
            Box(Modifier.drawBehind { drawLine(color, Offset(0f, 1f), Offset(this.size.width, 1f), 1.5f) }.padding(top = 2.dp)) { TexView(n.body, size, color) }
        }
        is TexNode.Script -> Row(verticalAlignment = Alignment.CenterVertically) {
            n.base.forEach { TexNodeView(it, size, color) }
            Column {
                n.sup?.let { Box(Modifier.padding(bottom = (size * 0.3f).dp)) { TexView(it, size * 0.65f, color) } }
                n.sub?.let { Box(Modifier.padding(top = (size * 0.3f).dp)) { TexView(it, size * 0.65f, color) } }
            }
        }
    }
}

@Composable
fun MathView(b: MdBlock.MathBlock) {
    val c = Hearth.colors
    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).semantics { contentDescription = TexInline.of(b.nodes) }.padding(vertical = 4.dp), contentAlignment = Alignment.CenterStart) { TexView(b.nodes, 22f, c.text) }
}

// ---------- diagram ----------

@Composable
fun MermaidView(b: MdBlock.Mermaid) {
    val c = Hearth.colors
    val env = LocalReplyEnv.current
    val ctx = LocalContext.current
    val fg = android.graphics.Color.rgb((c.text.red * 255).toInt(), (c.text.green * 255).toInt(), (c.text.blue * 255).toInt())
    val bmp by produceState<Bitmap?>(null, b.source, c.isDark) { value = env.diagrams?.render(b.source, c.isDark, fg) }
    val picture = bmp
    var gaveUp by remember { mutableStateOf(false) }
    LaunchedEffect(picture, b.source) { if (picture == null) { kotlinx.coroutines.delay(20_000); gaveUp = true } }
    when {
        picture != null -> Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.surface).clickable(onClickLabel = "Open diagram") { env.openPicture("Diagram", picture) }.padding(12.dp), contentAlignment = Alignment.Center) {
            Image(picture.asImageBitmap(), "Diagram", Modifier.fillMaxWidth().aspectRatio(picture.width.toFloat() / picture.height), contentScale = ContentScale.Fit)
        }
        env.diagrams == null || gaveUp -> CodeBlockView(MdBlock.Code("mermaid", b.source))
        else -> Box(Modifier.fillMaxWidth().height(96.dp).clip(RoundedCornerShape(8.dp)).background(c.surface), contentAlignment = Alignment.Center) { Text("Drawing diagram", style = HearthType.caption, color = c.textMuted) }
    }
}

/** A picture you can pinch and drag. */
@Composable
fun PictureFullScreen(title: String, bitmap: Bitmap, onClose: () -> Unit) {
    var scale by remember { mutableStateOf(1f) }
    var off by remember { mutableStateOf(Offset.Zero) }
    FullScreen(title, onClose) {
        Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTransformGestures { _, pan, zoom, _ -> scale = (scale * zoom).coerceIn(1f, 6f); off = if (scale == 1f) Offset.Zero else off + pan } }, contentAlignment = Alignment.Center) {
            Image(bitmap.asImageBitmap(), title, Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = off.x; translationY = off.y }, contentScale = ContentScale.Fit)
        }
    }
}

// ---------- pictures and files ----------

private object PictureCache { val lru = android.util.LruCache<String, Bitmap>(24) }

@Composable
fun PictureView(b: MdBlock.Picture) {
    val c = Hearth.colors
    val env = LocalReplyEnv.current
    val state by produceState<Any?>(null, b.path) {
        value = PictureCache.lru.get(b.path) ?: env.files?.bytes(b.path)?.let { bytes -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { decodeScaled(bytes) } }?.also { PictureCache.lru.put(b.path, it) } ?: false
    }
    when (val s = state) {
        is Bitmap -> Image(s.asImageBitmap(), b.alt, Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = "Open picture") { env.openPicture(b.alt.ifBlank { "Picture" }, s) }, contentScale = ContentScale.FillWidth)
        false -> Text(b.alt.ifBlank { b.path }, style = HearthType.rowTitle, color = c.accentText, textDecorationUnderline = true)
        else -> Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(c.surface))
    }
}

private fun decodeScaled(bytes: ByteArray, maxPx: Int = 1600): Bitmap? = try {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    var s = 1; while (o.outWidth / (s * 2) >= maxPx) s *= 2
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
} catch (_: Throwable) { null }

@Composable
private fun Text(text: String, style: androidx.compose.ui.text.TextStyle, color: Color, textDecorationUnderline: Boolean) {
    Text(text, style = style.copy(textDecoration = if (textDecorationUnderline) androidx.compose.ui.text.style.TextDecoration.Underline else null), color = color)
}

@Composable
fun FileView(b: MdBlock.FileLink) {
    val c = Hearth.colors
    val env = LocalReplyEnv.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var line by remember { mutableStateOf<String?>(null) }
    Column {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.surface).clickable(onClickLabel = "Save ${b.name}") {
                scope.launch { line = if (env.saveFile(b.path, b.name)) "Saved to Downloads" else "Couldn't get that file" }
            }.heightIn(min = 56.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HIcon(HIcons.Doc, null, c.textSecondary)
            Text(b.name, style = HearthType.rowTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            HIcon(HIcons.Download, "Save", c.textSecondary)
        }
        line?.let { Text(it, style = HearthType.caption, color = if (it.startsWith("Saved")) c.textSecondary else c.error, modifier = Modifier.padding(top = 4.dp, start = 4.dp)) }
    }
}

// ---------- chart ----------

@Composable
private fun seriesColors(): List<Color> { val c = Hearth.colors; return listOf(c.accent, c.info, c.success, c.warning, c.textSecondary) }

@Composable
fun ChartView(b: MdBlock.Chart, index: Int) {
    val c = Hearth.colors
    val still = LocalStill.current
    val (picked, setPicked) = rememberUi(stateKey(index, "pick"), "")
    val pick = picked.toIntOrNull()
    val colors = seriesColors()
    // One whole and its parts: one full-width bar, each part named once.
    if (b.kind == ChartKind.Bar && b.stacked && b.labels.size == 1 && b.series.size > 1) { ShareBar(b); return }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (b.series.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            b.series.forEachIndexed { i, s -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) { Box(Modifier.size(8.dp).clip(CircleShape).background(colors[i % colors.size])); Text(s.name, style = HearthType.caption, color = c.textSecondary) } }
        }
        if (b.kind == ChartKind.Bar && !b.stacked && b.series.size > 1) {
            // Upright only when every label fits under its group; otherwise lying down, each label written in full.
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (barsUpright(b, maxWidth.value.toDouble())) Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) { groupedBars(b, colors, pick, setPicked) }
                else lyingBars(b, colors, pick, setPicked)
            }
        } else if (b.kind == ChartKind.Bar) {
            lyingBars(b, colors, pick, setPicked)
        } else {
            val all = (b.series.flatMap { it.values.toList() }.filter { !it.isNaN() } + listOfNotNull(b.ref?.value)).ifEmpty { listOf(0.0) }
            val lo = minOf(0.0, all.min()); val hi = all.max().let { if (it == lo) lo + 1 else it }
            // The scale says what its top and bottom mean, as beside the bars: a flat line cannot be read without it.
            val (tick, once) = UiPieces.axisUnit(b.unit)
            val topLabel = chartValue(hi, tick); val botLabel = chartValue(lo, tick)
            val tm = androidx.compose.ui.text.rememberTextMeasurer()
            val axisW = with(androidx.compose.ui.platform.LocalDensity.current) { maxOf(tm.measure(topLabel, HearthType.caption, maxLines = 1, softWrap = false).size.width, tm.measure(botLabel, HearthType.caption, maxLines = 1, softWrap = false).size.width).toDp() } + 6.dp
            if (once.isNotEmpty()) Text(once, style = HearthType.caption, color = c.textMuted)
            Row(Modifier.fillMaxWidth()) {
            Column(Modifier.width(axisW).height(160.dp).padding(vertical = 4.dp), verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.End) {
                Text(topLabel, style = HearthType.caption, color = c.textMuted, maxLines = 1, softWrap = false)
                Text(botLabel, style = HearthType.caption, color = c.textMuted, maxLines = 1, softWrap = false)
            }
            Canvas(
                Modifier.weight(1f).height(160.dp).then(if (still) Modifier else Modifier.pointerInput(b) {
                    detectTapGestures { p ->
                        val n = b.labels.size; val w = size.width - 24.dp.toPx()
                        val i = if (n <= 1) 0 else (((p.x - 12.dp.toPx()) / w) * (n - 1)).let { Math.round(it).toInt().coerceIn(0, n - 1) }
                        setPicked(if (pick == i) "" else i.toString())
                    }
                }),
            ) {
                val padX = 12.dp.toPx(); val padY = 12.dp.toPx(); val w = size.width - 2 * padX; val h = size.height - 2 * padY
                fun x(i: Int) = padX + if (b.labels.size <= 1) w / 2 else w * i / (b.labels.size - 1)
                fun y(v: Double) = padY + h - (h * ((v - lo) / (hi - lo))).toFloat()
                drawLine(c.hairline, Offset(padX, y(0.0)), Offset(padX + w, y(0.0)), 1.dp.toPx())
                b.ref?.let { rf ->
                    val yr = y(rf.value)   // a dashed reference line, drawn by hand so no extra dependency is needed
                    var dx = padX
                    while (dx < padX + w) {
                        drawLine(c.textMuted, Offset(dx, yr), Offset(minOf(dx + 6.dp.toPx(), padX + w), yr), 1.dp.toPx())
                        dx += 11.dp.toPx()
                    }
                }
                b.series.forEachIndexed { si, s ->
                    val col = colors[si % colors.size]
                    val path = Path()
                    s.values.forEachIndexed { i, v -> if (v.isNaN()) Unit else if (i == 0 || s.values[i - 1].isNaN()) path.moveTo(x(i), y(v)) else path.lineTo(x(i), y(v)) }
                    drawPath(path, col, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                    s.values.forEachIndexed { i, v -> if (!v.isNaN()) drawCircle(col, if (pick == i) 5.dp.toPx() else 3.dp.toPx(), Offset(x(i), y(v))) }
                }
                if (pick != null && pick < b.labels.size) drawLine(c.track, Offset(x(pick), padY), Offset(x(pick), padY + h), 1.dp.toPx())
            }
            }
            Row(Modifier.fillMaxWidth().padding(start = axisW), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(b.labels.first(), style = HearthType.caption, color = c.textMuted); if (b.labels.size > 1) Text(b.labels.last(), style = HearthType.caption, color = c.textMuted)
            }
            if (pick != null && pick < b.labels.size) Text(b.labels[pick] + ": " + b.series.joinToString(" · ") { chartValue(it.values[pick], b.unit) }, style = HearthType.label, color = c.text)
        }
        b.ref?.let { rf ->
            // One quiet line under the chart names the reference: "— limit 32 GB" (or "— Reference 32 GB" without a label).
            Text("— " + (if (rf.label.isEmpty()) "Reference" else rf.label) + " " + chartValue(rf.value, b.unit), style = HearthType.caption, color = c.textMuted)
        }
    }
}

/** Bars lying down, one row a label: the label is written in full, the value stands at the end of the row. */
@Composable
private fun lyingBars(b: MdBlock.Chart, colors: List<Color>, pick: Int?, setPicked: (String) -> Unit) {
    val c = Hearth.colors
    val still = LocalStill.current
    val pile = b.stacked && b.series.size > 1                       // the parts of a label stand one behind the other
    val raw = maxOf(UiPieces.barsMost(b.series.map { it.values.toList() }, pile), abs(b.ref?.value ?: 0.0))   // the scale includes the reference so bars read against it
    val top = if (raw > 0) raw else 1.0
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tm = androidx.compose.ui.text.rememberTextMeasurer()
        val density = androidx.compose.ui.platform.LocalDensity.current
        fun wDp(t: String) = with(density) { tm.measure(t, HearthType.body, maxLines = 1, softWrap = false).size.width.toDp() }
        // Labels get up to 45 % of the width. One that does not fit goes on its own line above its bar instead of being cut.
        val room = maxWidth * 0.45f
        val fits = b.labels.map { wDp(it) <= room }
        val labelW = b.labels.filterIndexed { i, _ -> fits[i] }.maxOfOrNull { wDp(it) } ?: 0.dp
        val unitTail = if (b.series.size > 1 && b.unit.isNotEmpty()) chartValue(0.0, b.unit).removePrefix("0") else ""
        val values = b.labels.indices.map { r -> if (b.series.size > 1) UiPieces.moneyValues(b.series.map { chartValue(it.values[r], "") }, b.unit) ?: (b.series.joinToString(" · ") { chartValue(it.values[r], "") } + unitTail) else chartValue(b.series[0].values[r], b.unit) }
        val valueW = values.maxOfOrNull { wDp(it) } ?: 0.dp
        val stackValues = valueW > maxWidth * 0.4f                  // many series: the numbers sit on the label line and the bars get the full width
        Column(Modifier.fillMaxWidth()) {
            b.labels.forEachIndexed { r, label ->
                val dim = pick != null && pick != r
                val labelColor = if (dim) c.textMuted else c.textSecondary
                @Composable fun bars(m: Modifier) = if (pile) Pile(b.series.map { it.values[r] }, top, colors, dim, m) else Column(m, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    b.series.forEachIndexed { si, s ->
                        val v = s.values[r]
                        if (v.isNaN()) Spacer(Modifier.height(8.dp))   // a gap: no bar
                        else Box(Modifier.fillMaxWidth(((abs(v) / top).toFloat()).coerceIn(0.02f, 1f)).height(8.dp).clip(RoundedCornerShape(4.dp)).background((if (v < 0) c.error else colors[si % colors.size]).copy(alpha = if (dim) 0.4f else 1f)))
                    }
                }
                @Composable fun value() = Text(values[r], style = HearthType.body, color = if (dim) c.textMuted else c.text, textAlign = TextAlign.End, maxLines = 1, softWrap = false, modifier = Modifier.width(valueW))
                Column(Modifier.fillMaxWidth().tapUnless(still, "Pick $label") { setPicked(if (pick == r) "" else r.toString()) }.heightIn(min = 32.dp).padding(vertical = 2.dp), verticalArrangement = Arrangement.Center) {
                    if (stackValues) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) { Text(label, style = HearthType.body, color = labelColor, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)); value() }
                        bars(Modifier.fillMaxWidth())
                    } else if (fits[r]) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(label, style = HearthType.body, color = labelColor, maxLines = 1, softWrap = false, modifier = Modifier.width(labelW))
                        bars(Modifier.weight(1f)); value()
                    } else {
                        Text(label, style = HearthType.body, color = labelColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { bars(Modifier.weight(1f)); value() }
                    }
                }
            }
        }
    }
}

/** The parts of one label of a stacked chart in one bar, on the scale all labels share: a part is never invisible, and a thin gap parts it from the next. */
@Composable
private fun Pile(values: List<Double>, top: Double, colors: List<Color>, dim: Boolean, modifier: Modifier) {
    val c = Hearth.colors
    Canvas(modifier.fillMaxWidth().height(10.dp)) {
        var x = 0f
        values.forEachIndexed { i, v ->
            if (v.isNaN()) return@forEachIndexed   // a gap: no part
            val w = (abs(v) / top * size.width).toFloat().coerceIn(1.dp.toPx(), size.width)
            val gap = if (w > 4.dp.toPx()) 2.dp.toPx() else 0f
            drawRoundRect((if (v < 0) c.error else colors[i % colors.size]).copy(alpha = if (dim) 0.4f else 1f), Offset(x, 0f), androidx.compose.ui.geometry.Size(w - gap, size.height), androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()))
            x += w
        }
    }
}

/** Whether grouped bars have room to stand upright in [width] dp: every label fits under its group, uncut ([UiPieces.barsUpright]). */
@Composable
private fun barsUpright(b: MdBlock.Chart, width: Double): Boolean {
    val tm = androidx.compose.ui.text.rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    fun w(t: String) = with(density) { tm.measure(t, HearthType.caption, maxLines = 1, softWrap = false).size.width.toDp().value.toDouble() }
    val flat = (b.series.flatMap { it.values.toList() }.filter { !it.isNaN() } + listOfNotNull(b.ref?.value)).ifEmpty { listOf(0.0) }
    val tick = UiPieces.axisUnit(b.unit).first
    val axis = maxOf(w(chartValue(flat.max(), tick)), w(chartValue(minOf(0.0, flat.min()), tick))) + 10 + 8
    return UiPieces.barsUpright(b.labels.map(::w), width - axis)
}

/** A grouped (side-by-side) bar chart: several value columns on one `chart bar` without `stacked`. One group of columns per label. */
@Composable
private fun groupedBars(b: MdBlock.Chart, colors: List<Color>, pick: Int?, setPicked: (String) -> Unit) {
    val c = Hearth.colors
    val still = LocalStill.current
    val n = b.labels.size
    val flat = (b.series.flatMap { it.values.toList() }.filter { !it.isNaN() } + listOfNotNull(b.ref?.value)).ifEmpty { listOf(0.0) }
    val lo = minOf(0.0, flat.min()); val hi = flat.max().let { if (it == lo) lo + 1 else it }
    // The axis says what the top and bottom of the scale mean, in the chart's unit ("40 GB", "40%").
    val (tick, once) = UiPieces.axisUnit(b.unit)   // words of a unit are said once, above the plot
    val topLabel = chartValue(hi, tick); val botLabel = chartValue(lo, tick)
    val tm = androidx.compose.ui.text.rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    fun wDp(t: String) = with(density) { tm.measure(t, HearthType.caption, maxLines = 1, softWrap = false).size.width.toDp() }
    val axisW = maxOf(wDp(topLabel), wDp(botLabel)) + 10.dp
    if (once.isNotEmpty()) Text(once, style = HearthType.caption, color = c.textMuted)
    Row(Modifier.fillMaxWidth()) {
        Column(Modifier.width(axisW).height(160.dp), verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.End) {
            Text(topLabel, style = HearthType.caption, color = c.textMuted, maxLines = 1, softWrap = false)
            Text(botLabel, style = HearthType.caption, color = c.textMuted, maxLines = 1, softWrap = false)
        }
        Column(Modifier.weight(1f)) {
            Canvas(
                Modifier.fillMaxWidth().height(160.dp).then(if (still) Modifier else Modifier.pointerInput(b) {
                    detectTapGestures { p ->
                        val pad = 4.dp.toPx(); val w = size.width - 2 * pad
                        val i = (((p.x - pad) / w) * n).toInt().coerceIn(0, n - 1)
                        setPicked(if (pick == i) "" else i.toString())
                    }
                }),
            ) {
                val padX = 4.dp.toPx(); val w = size.width - 2 * padX; val h = size.height
                fun y(v: Double) = h - (h * ((v - lo) / (hi - lo))).toFloat()
                drawLine(c.hairline, Offset(padX, y(0.0)), Offset(padX + w, y(0.0)), 1.dp.toPx())
                b.ref?.let { rf ->
                    val yr = y(rf.value)   // the same dashed reference line as the other charts
                    var dx = padX
                    while (dx < padX + w) {
                        drawLine(c.textMuted, Offset(dx, yr), Offset(minOf(dx + 6.dp.toPx(), padX + w), yr), 1.dp.toPx())
                        dx += 11.dp.toPx()
                    }
                }
                val groupW = w / n
                val gap = 3.dp.toPx()
                val barW = minOf((groupW * 0.7f / b.series.size).toFloat(), 20.dp.toPx())
                b.series.forEachIndexed { si, s ->
                    val col = colors[si % colors.size]
                    b.labels.forEachIndexed { r, _ ->
                        val v = s.values[r]
                        if (v.isNaN()) return@forEachIndexed            // a gap: no bar, like the horizontal bars
                        val x0 = padX + r * groupW + (groupW - barW * b.series.size - gap * (b.series.size - 1)) / 2 + si * (barW + gap)
                        val y0 = minOf(y(0.0), y(v)); val barH = abs(y(v) - y(0.0)).coerceAtLeast(1.dp.toPx())
                        drawRoundRect(SolidColor((if (v < 0) c.error else col).copy(alpha = if (pick != null && pick != r) 0.35f else 1f)), Offset(x0, y0), Size(barW, barH), CornerRadius(2.dp.toPx()))
                    }
                }
            }
            Row(Modifier.fillMaxWidth()) {
                b.labels.forEachIndexed { i, l ->
                    Text(l, style = HearthType.caption, color = if (pick != null && pick != i) c.textMuted else c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                }
            }
        }
    }
    if (pick != null && pick < b.labels.size) Text(b.labels[pick] + ": " + b.series.joinToString(" · ") { chartValue(it.values[pick], b.unit) }, style = HearthType.label, color = c.text)
}

// ---------- card ----------

@Composable
fun CardView(b: MdBlock.Card) {
    val c = Hearth.colors
    Plate {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            b.rows.forEachIndexed { i, (k, v) ->
                if (i > 0) HorizontalDivider(color = c.hairline)
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(k, style = HearthType.body, color = c.textSecondary, modifier = Modifier.weight(0.45f))
                    Text(v, style = HearthType.rowTitle.copy(fontWeight = FontWeight.Medium), color = c.text, textAlign = TextAlign.End, modifier = Modifier.weight(0.55f))
                }
            }
        }
    }
}

// ---------- calc ----------

@Composable
fun CalcView(b: MdBlock.Calc, index: Int) {
    val c = Hearth.colors
    val values = b.inputs.associate { i ->
        val (s, _) = rememberUi(stateKey(index, "in-${i.name}"), i.start.toString())
        i.name to (s.toDoubleOrNull()?.coerceIn(i.min, i.max) ?: i.start)
    }
    Plate {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            b.inputs.forEach { i ->
                val v = values.getValue(i.name)
                val set = LocalReplyEnv.current.state
                val key = stateKey(index, "in-${i.name}")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    Text(i.name, style = HearthType.body, color = c.textSecondary, modifier = Modifier.widthIn(min = 64.dp))
                    if (i.stepper) {
                        IconTap(HIcons.Minus, "Less ${i.name}", if (v > i.min) c.text else c.textMuted, { set[key] = (v - i.step).coerceAtLeast(i.min).toString() })
                        Text(CalcExpr.format(v), style = HearthType.title, color = c.text, textAlign = TextAlign.Center, modifier = Modifier.widthIn(min = 40.dp))
                        IconTap(HIcons.Plus, "More ${i.name}", if (v < i.max) c.text else c.textMuted, { set[key] = (v + i.step).coerceAtMost(i.max).toString() })
                    } else {
                        Slider(
                            v.toFloat(), { set[key] = it.toDouble().let { d -> if (i.max - i.min >= 5) Math.round(d / i.step) * i.step else d }.toString() }, valueRange = i.min.toFloat()..i.max.toFloat(),
                            modifier = Modifier.weight(1f), colors = SliderDefaults.colors(thumbColor = c.accent, activeTrackColor = c.accent, inactiveTrackColor = c.track),
                        )
                        Text(CalcExpr.format(v), style = HearthType.title, color = c.text, textAlign = TextAlign.End, modifier = Modifier.widthIn(min = 36.dp))
                    }
                }
            }
            HorizontalDivider(color = c.hairline)
            b.lines.forEach { ln ->
                val label = ln.parts.first().let { (it as? CalcPart.Text)?.s.orEmpty() }.substringBefore(':')
                val rest = buildString {
                    ln.parts.forEachIndexed { n, p ->
                        when (p) {
                            is CalcPart.Text -> append(if (n == 0 && ':' in p.s) p.s.substringAfter(':').trimStart() else if (n == 0) p.s else p.s)
                            is CalcPart.Value -> append(CalcExpr.eval(p.expr, values)?.let { CalcExpr.format(it) } ?: "—")
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (':' in (ln.parts.first() as? CalcPart.Text)?.s.orEmpty()) label else "", style = HearthType.body, color = c.textSecondary, modifier = Modifier.weight(0.45f))
                    Text(rest.trim(), style = HearthType.rowTitle.copy(fontWeight = FontWeight.Medium), color = c.text, textAlign = TextAlign.End, modifier = Modifier.weight(0.55f))
                }
            }
        }
    }
}

// ---------- artifact ----------

@Composable
fun ArtifactCard(b: MdBlock.Artifact) {
    val c = Hearth.colors
    val env = LocalReplyEnv.current
    val msg = LocalMsg.current
    val gone = env.session != null && msg.entryId != null && env.artifactGone(dev.dickey.hearth.net.artifactId(env.session, msg.entryId, b.index))
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(c.surface).then(if (gone) Modifier else Modifier.clickable(onClickLabel = "Open ${b.title}") { env.openArtifact(b.title, b.html) }).heightIn(min = 64.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) { Text(b.title, style = HearthType.title, color = if (gone) c.textMuted else c.text, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(if (gone) "Deleted" else "Page", style = HearthType.caption, color = c.textMuted) }
        if (!gone) HIcon(HIcons.Chevron, null, c.textMuted, size = 16.dp)
    }
}

/**
 * An artifact page: JavaScript on, and nothing else. Every request except data: and about:blank is refused, there is no bridge into the
 * app, no storage, no file or content access, no permissions (camera, mic, location), no pop-ups or downloads, and the page also
 * carries a strict content policy. A link asks before the browser opens.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ArtifactFullScreen(title: String, html: String, onClose: () -> Unit) {
    FullScreen(title, onClose) { ArtifactWebView(html) }
}

/** The locked-down page view on its own (the chat's full screen and the Artifacts viewer both use it). */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ArtifactWebView(html: String) {
    val c = Hearth.colors
    val uri = LocalUriHandler.current
    var ask by remember { mutableStateOf<String?>(null) }
    val links = remember { LinkGate() }
    val doc = remember(html, c) { ArtifactPage.build(html, c) }
    // Web views may share one process: when it ends, this page stops, not the app.
    var stopped by remember { mutableStateOf(false) }
    if (stopped) dev.dickey.hearth.ui.components.StateBlock("This page stopped", action = "Try again", onAction = { stopped = false })
    else run {
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    ArtifactPage.lockDown(this, links, { stopped = true }) { ask = it }
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    loadDataWithBaseURL(null, doc, "text/html", "utf-8", null)
                }
            },
            onRelease = { it.destroy() },
            modifier = Modifier.fillMaxSize(),
        )
        ask?.let { url ->
            fun close() { ask = null; links.closed() }
            LinkAskDialog(url, onOpen = { close(); runCatching { uri.openUri(url) } }, onCancel = { close() })
        }
    }
}

object ArtifactPage {
    const val POLICY = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:; media-src data:; connect-src 'none'; form-action 'none'; base-uri 'none'; frame-src 'none'; object-src 'none'"

    private fun css(c: HearthColors): String {
        fun hex(x: Color) = String.format("#%02X%02X%02X", (x.red * 255).toInt(), (x.green * 255).toInt(), (x.blue * 255).toInt())
        return ":root{--bg:${hex(c.background)};--surface:${hex(c.surface)};--text:${hex(c.text)};--muted:${hex(c.textSecondary)};--accent:${hex(c.accentText)};--hairline:${hex(c.hairline)};--font:system-ui,sans-serif}" +
            "*,*::before,*::after{box-sizing:border-box}html,body{margin:0;background:var(--bg);color:var(--text);font:16px/1.5 var(--font);overflow-x:hidden;max-width:100%}body{padding:12px 16px}" +
            "input[type=range],img,svg,canvas,table,pre{max-width:100%}a{color:var(--accent)}input,button,select,textarea{font:inherit;color:var(--text);background:var(--surface);border:1px solid var(--hairline);border-radius:8px;padding:8px}button{background:var(--accent);color:#000;border:0}"
    }

    /** The page with a content policy first and Hearth's colours as defaults the page's own CSS can override. */
    fun build(html: String, c: HearthColors): String {
        val head = "<meta http-equiv=\"Content-Security-Policy\" content=\"$POLICY\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><style>${css(c)}</style>"
        val lower = html.lowercase()
        val at = lower.indexOf("<head>").takeIf { it >= 0 }?.plus(6)
        return if (at != null) html.substring(0, at) + head + html.substring(at)
        else { val h = lower.indexOf("<html"); val end = if (h >= 0) lower.indexOf('>', h).takeIf { it >= 0 }?.plus(1) else null
            if (end != null) html.substring(0, end) + "<head>$head</head>" + html.substring(end) else "<!doctype html><html><head>$head</head><body>$html</body></html>" }
    }

    /** True only for what an artifact may load. */
    fun allowed(url: String) = url.startsWith("data:") || url == "about:blank"

    /** A link is handed to [onLink] only when [links] says a real tap asked for it; nothing ever loads in the page itself. */
    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun lockDown(w: WebView, links: LinkGate = LinkGate(), onGone: () -> Unit = {}, onLink: (String) -> Unit) {
        w.setOnTouchListener { _, e -> if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) links.touched(); false }
        w.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false; allowContentAccess = false; allowFileAccessFromFileURLs = false; allowUniversalAccessFromFileURLs = false
            domStorageEnabled = false; databaseEnabled = false; javaScriptCanOpenWindowsAutomatically = false; setSupportMultipleWindows(false)
            setGeolocationEnabled(false); mediaPlaybackRequiresUserGesture = true; blockNetworkLoads = true; cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            @Suppress("DEPRECATION") run { savePassword = false; saveFormData = false }
        }
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(w, false)
        w.setDownloadListener { _, _, _, _, _ -> }
        w.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) { request.deny() }
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: android.webkit.GeolocationPermissions.Callback) { callback.invoke(origin, false, false) }
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean = false
            override fun onShowFileChooser(webView: WebView, cb: android.webkit.ValueCallback<Array<android.net.Uri>>, p: FileChooserParams): Boolean { cb.onReceiveValue(null); return true }
        }
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (allowed(request.url.toString())) null else WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.toString()
                if (links.offer(u, request.hasGesture(), request.isForMainFrame)) onLink(u)
                return !allowed(u)
            }
            /** The page's process ended, by its own doing or another page's. false would end the app. */
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean { onGone(); return true }
        }
    }
}
