package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.ui.components.PickChip
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.groupPart
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthColors
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The composable `ui` block: a tree of primitives, drawn with the same pieces as the standalone blocks. */
@Composable
fun UiView(b: UiBlock) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val key = remember(b) { UiGuard.key(b) }
    // A block that took the app down on an earlier run is never drawn again.
    if (remember(key) { UiGuard.blocked(ctx, key) }) { UiFailedView(UiFailed(b.root.p.toString())); return }
    remember(key) { UiGuard.drawing(ctx, key) }   // written down before the first measure; cleared once it was laid out
    Box(Modifier.onGloballyPositioned { UiGuard.drawn(ctx, key) }) { UiViewBody(b) }
}

/** [b] on a card of Home: the same drawing without frames of its own, as plain text, with nothing to tap. */
@Composable
fun UiStill(b: UiBlock) = androidx.compose.runtime.CompositionLocalProvider(LocalStill provides true) { UiLiveScope(b) { UiNodeView(b.root, UiCtx("still", emptyList(), emptyList(), b.index)) } }

/** A frame of its own around a figure; on a card of Home the card is the frame. */
@Composable
internal fun Modifier.figure(vertical: Int = 16): Modifier = if (LocalStill.current) this else groupPart(first = true, last = true).padding(horizontal = 16.dp, vertical = vertical.dp)

@Composable
private fun UiViewBody(b: UiBlock) {
    val id = blockId(b.index)
    val formIds = remember(b) { val l = ArrayList<UiNode>(); fun w(n: UiNode) { if (n.type == "form") l += n; n.kids.forEach(::w); n.tabs.forEach { it.second.forEach(::w) } }; w(b.root); l }
    val choiceIds = remember(b) { val l = ArrayList<UiNode>(); fun w(n: UiNode) { if (n.type == "choices") l += n; n.kids.forEach(::w); n.tabs.forEach { it.second.forEach(::w) } }; w(b.root); l }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        UiLiveScope(b) {
            val together = if (choiceIds.size > 1) rememberTogether(b.root, id) else null
            if (together == null) UiNodeView(b.root, UiCtx(id, formIds, choiceIds, b.index, b.root))
            else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { UiNodeView(b.root, UiCtx(id, formIds, choiceIds, b.index, b.root, together)); together.Send() }
        }
        if (b.partial) androidx.compose.material3.Text("Part of this layout could not be drawn", style = HearthType.caption, color = Hearth.colors.textMuted)
    }
}

/** The layout could not be drawn: one quiet line, and the text behind a closed "Source". Never the raw text as the bubble. */
@Composable
fun UiFailedView(b: UiFailed) {
    val c = Hearth.colors
    var open by rememberSaveable(b.source) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true)) {
        androidx.compose.material3.Text("This layout could not be drawn", style = HearthType.body, color = c.textSecondary, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
        dev.dickey.hearth.ui.components.FoldLine("Source", open) { open = !open }
        if (open) androidx.compose.material3.Text(b.source, style = HearthType.caption, color = c.textMuted, modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
    }
}

private class UiCtx(val blockId: String, val forms: List<UiNode>, val choices: List<UiNode>, val index: Int, val root: UiNode? = null, val together: Together? = null) {
    fun formId(n: UiNode): String { val k = forms.indexOf(n); return if (k <= 0) blockId else "$blockId.$k" }
    fun choiceId(n: UiNode): String = blockId + "/" + (n.s("id") ?: "c${choices.indexOf(n)}")
}

private fun UiNode.tone(c: HearthColors): Color = when (s("level")) { "success" -> c.success; "warning" -> c.warning; "error" -> c.error; "info" -> c.info; else -> c.textSecondary }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UiNodeView(n: UiNode, x: UiCtx) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val msg = LocalMsg.current
    val live = LocalUiLive.current   // the block's values as they are now: words that follow a value are filled from here
    when (n.type) {
        "slider" -> SliderPart(n)
        "pick" -> PickPart(n)
        "toggle" -> TogglePart(n)
        "timer" -> TimerPart(n)
        "draw" -> DrawPart(n)
        "lanes" -> LanesPart(n)
        // A row of nothing but figures: short ones share a line, a long one gets its own; any other row wraps as it always did.
        "stack" -> if (n.b("row") && n.kids.size >= 2 && n.kids.all { it.type == "stat" }) { val place = remember { OnScreen() }; BoxWithConstraints(Modifier.fillMaxWidth().then(place.modifier)) {
            // Short figures share a line where their words fit whole; long ones get a line each.
            val figures = n.kids.map { k -> val v = k.s("until")?.let { countdownWords(it, place).text.padEnd(11) } ?: live.figure(k.s("value").orEmpty()); Triple(k.s("label").orEmpty().length.coerceAtMost(16), (if (UiPieces.money(k.s("unit"))) UiPieces.withUnit(v, k.s("unit")) else v + (k.s("unit")?.takeIf { u -> !UiPieces.unitUnder(u) }?.let { u -> " $u" } ?: "")).length.coerceAtLeast(k.s("unit")?.takeIf(UiPieces::unitUnder)?.length?.div(2) ?: 0), k.b("big")) }
            val room = maxWidth.value.toDouble()
            val rows = UiPieces.statRows(figures, room, LocalDensity.current.fontScale.toDouble())
            var at = 0
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { rows.forEach { row -> val first = at; at += row.size
                // Tiles of one line are as wide as each other where that is enough for all of them, and always as high.
                val even = row.max() <= (room - 8 * (row.size - 1)) / row.size
                Row(Modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) { row.forEachIndexed { i, need -> Box(Modifier.weight(if (even) 1f else need.toFloat()).fillMaxHeight(), propagateMinConstraints = true) { UiNodeView(n.kids[first + i], x) } } } } }
        } } else if (n.b("row")) UiWrap(columns = if (n.kids.size >= 2 && n.kids.all { it.type == "stat" || (it.type == "meter" && it.s("shape") == "ring") }) 2 else 0) {
            n.kids.forEach { k -> Box { UiNodeView(k, x) } }
        } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { n.kids.forEach { UiNodeView(it, x) } }
        "grid" -> UiWrap(columns = 2) {
            n.kids.forEach { k -> Box { UiNodeView(k, x) } }
        }
        "card" -> Column(Modifier.fillMaxWidth().groupPart(first = true, last = true).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            n.s("title")?.let { T(it, HearthType.title, if (n.s("level") != null) n.tone(c) else c.text) }
            n.kids.forEach { UiNodeView(it, x) }
        }
        "section" -> {
            var open by rememberSaveable(x.blockId, n.s("title")) { mutableStateOf(!n.b("collapsed")) }
            FindOpens({ FindWords.inLayout(n.kids, live.vars) }) { open = true }
            Column(Modifier.fillMaxWidth().groupPart(first = true, last = true)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = if (open) "Close" else "Open") { open = !open }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    T(n.s("title").orEmpty(), HearthType.rowTitle.copy(fontWeight = FontWeight.Medium), modifier = Modifier.weight(1f)); dev.dickey.hearth.ui.components.FoldMark(open)
                }
                if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { n.kids.forEach { UiNodeView(it, x) } }
            }
        }
        "tabs" -> {
            var at by rememberSaveable(x.blockId, n.tabs.firstOrNull()?.first) { mutableIntStateOf(0) }
            n.tabs.forEachIndexed { i, (_, all) -> if (i != at) FindOpens({ FindWords.inLayout(all, live.vars) }) { at = i } }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    n.tabs.forEachIndexed { i, (t, _) ->
                        PickChip(t, i == at, { at = i })
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { n.tabs.getOrNull(at)?.second?.forEach { UiNodeView(it, x) } }
            }
        }
        "text" -> if (LocalStill.current) StillText(live.fill(n.s("text").orEmpty()).trim(), HearthType.body) else { val words = live.fill(n.s("text").orEmpty()); val blocks = remember(words) { Markdown.parse(words) }; Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { blocks.forEachIndexed { i, b -> BlockView(b, 2000 + i) } } }
        "stat" -> { val place = remember { OnScreen() }; Column(Modifier.fillMaxWidth().then(place.modifier).figure(12)) {
            T(n.s("label").orEmpty(), HearthType.body, c.textSecondary)
            // A money sign is written in front of the figure ("$33.98"); any other unit follows it, quieter. The figure is never
            // broken: a unit that does not fit beside it, or that is a note, goes under it.
            val until = n.s("until"); val counted = until?.let { countdownWords(it, place).text }
            val (figure, unit) = if (counted != null) counted to null else UiPieces.statParts(live.figure(n.s("value").orEmpty()), n.s("unit"))
            val over = counted != null && (counted == "Just ended" || counted.startsWith("Ended "))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                T(figure, HearthType.title.copy(fontSize = androidx.compose.ui.unit.TextUnit(if (n.b("big")) 40f else 22f, androidx.compose.ui.unit.TextUnitType.Sp), fontWeight = FontWeight.Bold, fontFeatureSettings = if (until != null) "tnum" else null), if (over) c.textSecondary else if (n.s("level") != null) n.tone(c) else c.text, Modifier.alignByBaseline(), maxLines = 1)
                if (unit != null && !UiPieces.unitUnder(unit)) T(unit, HearthType.body, c.textSecondary, Modifier.alignByBaseline())
            }
            if (unit != null && UiPieces.unitUnder(unit)) T(unit, HearthType.body, c.textSecondary)
            UiPieces.spark(n.p)?.let { line ->
                val words = UiPieces.sparkWords(line).orEmpty()
                SparkLine(line, if (n.s("level") != null) n.tone(c) else c.accent, Modifier.fillMaxWidth().padding(vertical = 4.dp).height(28.dp).semantics { contentDescription = words })
            }
            n.s("delta")?.let { d -> T((when (n.s("trend")) { "up" -> "↑ "; "down" -> "↓ "; else -> "" }) + d, HearthType.caption, c.textMuted) }
        } }
        "meter" -> {
            val lo = n.n("min") ?: 0.0; val hi = n.n("max") ?: 100.0; val v = n.n("value") ?: UiPieces.value(n.p["value"], live.vars) ?: 0.0
            val f = (if (hi > lo) (v - lo) / (hi - lo) else 0.0).coerceIn(0.0, 1.0).toFloat()
            val col = if (n.s("level") != null) n.tone(c) else c.accentText
            val figure = if (n.n("value") != null) Blocks18.plain(v) else UiPieces.number(v)   // a worked-out value is rounded as every other one
            val text = if (UiPieces.money(n.s("unit"))) UiPieces.withUnit(figure, n.s("unit")) else figure + (n.s("unit") ?: "")
            Column(Modifier.fillMaxWidth().figure(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (n.s("shape") == "ring") Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MeterRing(f, col, text, Modifier.size(64.dp)); n.s("label")?.let { T(it, HearthType.title) }
                } else {
                    KvRow(n.s("label").orEmpty(), text, HearthType.title, HearthType.body, c.text, c.textSecondary)
                    Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(c.track)) { Box(Modifier.fillMaxWidth(f).height(10.dp).clip(RoundedCornerShape(5.dp)).background(col)) }
                }
            }
        }
        "notice" -> {
            val level = n.s("level")
            val tone = n.tone(c)
            // Treatment D (issue #5): tinted block with a 3px state-coloured left edge; head in `text`
            // at weight 500, body in `textSecondary`. Without a title the level word is the head, so
            // every state still carries a word and never colour alone; a plain note is no state and has no head.
            val tint = when (level) { "success" -> c.successTint; "warning" -> c.warningTint; "error" -> c.errorTint; else -> c.infoTint }
            val head = n.s("title") ?: when (level) { "success" -> "Success"; "warning" -> "Warning"; "error" -> "Error"; else -> null }
            Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min).clip(RoundedCornerShape(10.dp)).background(tint)) {
                Box(Modifier.padding(vertical = 8.dp).width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(tone))
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    head?.let { T(it, HearthType.label, c.text) }
                    T(live.fill(n.s("text").orEmpty()), HearthType.body, if (head == null) c.text else c.textSecondary)
                }
            }
        }
        "tags" -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            n.arr("items")?.forEach { t -> Box(Modifier.heightIn(min = 28.dp).groupPart(first = true, last = true).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) { T((t as? JsonPrimitive)?.content.orEmpty(), HearthType.body, c.textSecondary) } }
        }
        "pairs" -> Sheet(n, x) { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            @Composable fun row(o: JsonObject, bold: Boolean) = Marked(o) { m -> KvRow(
                (o["label"] as? JsonPrimitive)?.content.orEmpty(), live.figure((o["value"] as? JsonPrimitive)?.content.orEmpty()),
                HearthType.rowTitle, HearthType.rowTitle.copy(fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal), if (bold) c.text else c.textSecondary, modifier = m) }
            n.arr("items")?.forEach { (it as? JsonObject)?.let { o -> row(o, false) } }
            (n.p["total"] as? JsonObject)?.let { androidx.compose.material3.HorizontalDivider(color = c.track); row(it, true) }
        } }
        // A list that is ticked, opened or carries marks has its own drawing; any other list is drawn as it always was.
        "list" -> Sheet(n, x) { if (n.b("check") || n.b("reveal") || UiPieces.listBare(n.b("ordered"), n.arr("items").orEmpty()) || n.arr("items")?.any { it is JsonObject && listOf("bar", "ring", "dots", "spark", "icon").any { k -> k in it } } == true) ListPart(n) else Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            n.arr("items")?.forEachIndexed { i, it ->
                val (t, d) = if (it is JsonObject) live.fill((it["text"] as? JsonPrimitive)?.content.orEmpty()) to (it["detail"] as? JsonPrimitive)?.content?.let(live::fill) else live.fill((it as? JsonPrimitive)?.content.orEmpty()) to null
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { T(if (n.b("ordered")) "${i + 1}." else "•", HearthType.rowTitle, c.textSecondary, Modifier.widthIn(min = 20.dp)); Column { if (LocalStill.current) StillText(t, HearthType.rowTitle) else UiWords(t, HearthType.rowTitle, c.text); d?.let { if (LocalStill.current) StillText(it, HearthType.body, c.textSecondary) else UiWords(it, HearthType.body, c.textSecondary) } } }
            }
        } }
        "sources" -> Blocks18.sources(n.arr("items")!!.joinToString("\n") { i -> val o = i as JsonObject; listOfNotNull((o["title"] as JsonPrimitive).content.replace("|", "/"), ((o["url"] ?: o["file"]) as JsonPrimitive).content, (o["note"] as? JsonPrimitive)?.content?.replace("|", "/")).joinToString(" | ") })?.let { SourcesView(it) }
        "image" -> PictureView(MdBlock.Picture(n.s("alt").orEmpty(), Markdown.safePath(n.s("src").orEmpty()).orEmpty()))
        "chart" -> Ui18.chartOf(n, live.vars)?.let { Titled(n) { ChartView(it, 3000 + x.index) } }
        "table" -> Sheet(n, x) { Titled(n) { UiTablePart(n, 3100 + x.index) } }
        "timeline" -> Ui18.timelineOf(n)?.let { TimelineView(it) }
        "board" -> Ui18.boardOf(n)?.let { BoardView(it) }
        "map" -> Ui18.mapOf(n)?.let { MapView(it) }
        "weather" -> Ui18.weatherOf(n)?.let { WeatherView(it) }
        "audio" -> Ui18.audioOf(n)?.let { AudioView(it) }
        "device" -> Ui18.deviceOf(n)?.let { DeviceView(it) }
        "form" -> Ui18.formOf(n)?.let { FormView(it, x.formId(n)) }
        "button" -> {
            val on = env.userAfter(msg.key).isEmpty() && !msg.streaming && !env.readOnly
            if (n.s("send") != null || n.s("submit") == null) {
                // The values that were set in this layout go with it, and its words may name them.
                val setters = remember(x.root) { x.root?.let(UiAnswers::setters).orEmpty() }; val at = live.at(setters)
                val label = UiAnswers.filled(n.s("label").orEmpty(), setters, at, live.vars)
                PillButton(label, { env.send(UiAnswers.pressed(n.s("send") ?: n.s("label").orEmpty(), x.blockId + "/set", label, setters, at, live.vars)) }, enabled = on)
            }
        }
        "choices" -> UiChoices(n, x.choiceId(n), x.together, UiAnswers.questionName(x.choices.indexOf(n), n))
    }
}

/** [n] as something to put in order or to change, when the reply asked for that and there is somebody to do it; else as it is read. */
@Composable
private fun Sheet(n: UiNode, x: UiCtx, read: @Composable () -> Unit) {
    val vars = LocalUiLive.current.vars
    val sheet = if (LocalStill.current || x.root == null) null else remember(n, vars) { UiSheet.of(n, vars) }
    if (sheet == null) read() else SheetPart(n, sheet, x.blockId + "/" + UiAnswers.partName(x.root!!, n))
}

/** Text on a card of Home: bold, italic and code as in a chat. A link is only its words, a little quieter: there is nothing to tap. */
@Composable
private fun StillText(text: String, style: androidx.compose.ui.text.TextStyle, color: Color = Hearth.colors.text) {
    val c = Hearth.colors
    val shown = remember(text, c) { androidx.compose.ui.text.buildAnnotatedString {
        Markdown.inline(text).forEach { s ->
            val plain = spansToAnnotated(listOf(s.copy(link = null)), c)
            if (s.link == null) append(plain) else { pushStyle(androidx.compose.ui.text.SpanStyle(color = c.textSecondary)); append(plain); pop() }
        }
    } }
    androidx.compose.material3.Text(shown, style = style, color = color)
}

/** A chart has its name over it; on a card of Home a table has too, and there the name is quieter. */
@Composable
private fun Titled(n: UiNode, content: @Composable () -> Unit) {
    val still = LocalStill.current; val c = Hearth.colors
    val title = n.s("title")?.let(LocalUiLive.current::fill)?.takeIf { it.isNotBlank() && (still || n.type == "chart") }
    if (title == null) { content(); return }
    Column(verticalArrangement = Arrangement.spacedBy(if (still) 6.dp else 8.dp)) { if (still) T(title, HearthType.body, c.textSecondary) else T(title, HearthType.title, c.text); content() }
}

/**
 * The work board: three lanes side by side (wrapping on a narrow screen), and a count in each lane header. It only shows:
 * shipping is said in words, so a ready item has no button.
 */
@Composable
fun BoardView(b: BoardBlock) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        b.title?.let { T(it, HearthType.rowTitle.copy(fontWeight = FontWeight.SemiBold)) }
        UiWrap(columns = 3) {
            BoardLane("Deployed", b.rows.filter { it.status == BoardStatus.Deployed }) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(c.success))
            }
            BoardLane("Ready — not deployed", b.rows.filter { it.status == BoardStatus.Ready }) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(c.accentText))
            }
            BoardLane("Next", b.rows.filter { it.status == BoardStatus.Next }) {
                Box(Modifier.size(8.dp).clip(CircleShape).border(1.5.dp, c.textMuted, CircleShape))
            }
        }
        b.footer?.let { T(it, HearthType.caption, c.textMuted) }
    }
}

@Composable
private fun BoardLane(name: String, rows: List<BoardRow>, dot: @Composable () -> Unit) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            dot()
            T(name, HearthType.label, c.textSecondary)
            T(rows.size.toString(), HearthType.label, c.textMuted)
        }
        rows.forEach { BoardItem(it) }
    }
}

@Composable
private fun BoardItem(r: BoardRow) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        T(r.title, HearthType.rowTitle)
        r.detail?.let { T(it, HearthType.body, c.textSecondary) }
        r.version?.let { T("v$it", HearthType.caption, c.textMuted) }
    }
}

@Composable
private fun MeterRing(f: Float, col: Color, text: String, modifier: Modifier) {
    val c = Hearth.colors
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxWidth().height(64.dp)) {
            val w = 6.dp.toPx(); val d = size.minDimension - w
            drawArc(c.track, 0f, 360f, false, Offset(w / 2, w / 2), Size(d, d), style = Stroke(w))
            drawArc(col, -90f, 360f * f, false, Offset(w / 2, w / 2), Size(d, d), style = Stroke(w, cap = StrokeCap.Round))
        }
        T(text, HearthType.label, c.text)
    }
}

/** The questions of a layout with more than one: a tap only picks, and one button sends every answer. [on]: not answered yet. */
private class Together(val root: UiNode, val id: String, val picked: Map<String, Set<Int>>, val on: Boolean, val pick: (String, Set<Int>) -> Unit) {
    @Composable
    fun Send() {
        val env = LocalReplyEnv.current; val msg = LocalMsg.current
        val given = picked.count { it.value.isNotEmpty() }; val all = UiAnswers.questions(root).size
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            T(if (on) "$given of $all answered" else "Sent", HearthType.caption, if (on) Hearth.colors.textSecondary else Hearth.colors.textMuted, Modifier.weight(1f))
            if (on) PillButton("Send", { env.send(UiAnswers.picks(root, "$id/choices", root.s("title").orEmpty(), picked)) }, enabled = given > 0 && !msg.streaming && !env.readOnly)
        }
    }
}

@Composable
private fun rememberTogether(root: UiNode, id: String): Together {
    val env = LocalReplyEnv.current; val live = LocalUiLive.current; val later = env.userAfter(LocalMsg.current.key)
    val all = UiAnswers.questions(root)
    val sent = UiAnswers.find(later, "$id/choices")?.let { UiAnswers.readPicks(root, it) }
        // An app from before this one answered a single question with a tap.
        ?: later.firstNotNullOfOrNull { t -> Ui18.splitChoiceAnswer(t)?.let { a -> all.indices.firstOrNull { "$id/${UiAnswers.questionName(it, all[it])}" == a.second }?.let { mapOf(UiAnswers.questionName(it, all[it]) to a.third.toSet()) } } }
    val picked = sent ?: all.mapIndexed { i, n -> UiAnswers.questionName(i, n).let { k -> k to live.get("p:$k").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet() } }.toMap()
    return Together(root, id, picked, sent == null) { k, on -> live.put("p:$k", on.sorted().joinToString(",").ifEmpty { null }) }
}

/** A choices node: tap sends the label (single) or toggles and sends (multi). Answered once the person speaks next. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UiChoices(n: UiNode, id: String, together: Together?, name: String) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val msg = LocalMsg.current
    val options = n.arr("options")!!.map { (it as JsonPrimitive).content }; val multi = n.b("multi")
    val next = env.userAfter(msg.key).firstOrNull()
    val answer = next?.let { Ui18.splitChoiceAnswer(it) }
    val picked: Set<Int>? = when {
        together != null -> if (together.on) null else together.picked[name].orEmpty()
        next == null -> null
        answer != null && answer.second == id -> answer.third.toSet()
        else -> options.indices.filter { options[it].equals(next.trim(), true) }.toSet()
    }
    val live = if (together != null) together.on && !msg.streaming && !env.readOnly else next == null && !msg.streaming && !env.readOnly
    var kept by remember { mutableStateOf(setOf<Int>()) }
    val sel = if (together != null) together.picked[name].orEmpty() else kept
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Beside other questions a question stands nearer to its own answers than to those above it.
        n.s("prompt")?.let { T(it, HearthType.rowTitle, modifier = Modifier.padding(top = if (together == null) 0.dp else 8.dp)) }
        options.forEachIndexed { i, o ->
            val on = if (picked != null) i in picked else i in sel
            val dim = picked != null && !on
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(if (on) c.accentMuted else c.surface).alpha(if (dim) 0.4f else 1f)
                    .clickable(enabled = live, role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Choose $o") {
                        val next = if (i in sel) sel - i else if (multi) sel + i else setOf(i)
                        if (together != null) together.pick(name, next) else if (multi) kept = next else env.send(Ui18.choiceAnswer(id, options, setOf(i)))
                    }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                T(o, HearthType.rowTitle.copy(fontWeight = FontWeight.Medium), c.text, Modifier.weight(1f))
                if (on) T("✓", HearthType.rowTitle, c.accentText)
            }
        }
        if (multi && picked == null && together == null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { PillButton("Send", { env.send(Ui18.choiceAnswer(id, options, sel)) }, enabled = sel.isNotEmpty() && live) }
    }
}


/**
 * Wraps children onto rows, 8 dp apart. [columns] > 0: that many equal columns (one column when the width is under that many times [least] dp);
 * 0: children keep their own width (at least 140 dp) and wrap. Plain measuring, no intrinsics and no subcomposition of its own, so it
 * is safe around tables and charts (1.12.1's FlowRow asked them for intrinsic sizes and they cannot answer: the app crashed).
 */
@Composable
private fun UiWrap(columns: Int, least: Int = 140, content: @Composable () -> Unit) {
    Layout(content, Modifier.fillMaxWidth(), object : MeasurePolicy {
        override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
            val gap = 8.dp.roundToPx(); val minW = least.dp.roundToPx()
            val full = if (constraints.hasBoundedWidth) constraints.maxWidth else minW * 2 + gap
            val cols = if (columns > 0 && full >= columns * minW + (columns - 1) * gap) columns else 1
            val placed = ArrayList<Triple<androidx.compose.ui.layout.Placeable, Int, Int>>()
            var x = 0; var y = 0; var rowH = 0; var inRow = 0
            val colW = if (columns > 0) (full - (cols - 1) * gap) / cols else 0
            for (m in measurables) {
                val c = if (columns > 0) Constraints.fixedWidth(colW) else Constraints(minWidth = minOf(minW, full), maxWidth = full)
                val pl = m.measure(c.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                if (inRow > 0 && (x + pl.width > full || (columns > 0 && inRow >= cols))) { y += rowH + gap; x = 0; rowH = 0; inRow = 0 }
                placed += Triple(pl, x, y); x += pl.width + gap; rowH = maxOf(rowH, pl.height); inRow++
            }
            val h = if (placed.isEmpty()) 0 else y + rowH
            return layout(full, h.coerceIn(constraints.minHeight, maxOf(constraints.minHeight, constraints.maxHeight))) { placed.forEach { (p, px, py) -> p.placeRelative(px, py) } }
        }
        // Nothing here needs to answer an ancestor's intrinsic query; give a plain, safe answer instead of throwing.
        override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int) = 0
        override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int) = 0
        override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) = 0
        override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int) = 0
    })
}
