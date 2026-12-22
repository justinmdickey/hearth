package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.unit.Constraints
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.ui.components.PillButton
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

@Composable
private fun UiViewBody(b: UiBlock) {
    val id = blockId(b.index)
    val formIds = remember(b) { val l = ArrayList<UiNode>(); fun w(n: UiNode) { if (n.type == "form") l += n; n.kids.forEach(::w); n.tabs.forEach { it.second.forEach(::w) } }; w(b.root); l }
    val choiceIds = remember(b) { val l = ArrayList<UiNode>(); fun w(n: UiNode) { if (n.type == "choices") l += n; n.kids.forEach(::w); n.tabs.forEach { it.second.forEach(::w) } }; w(b.root); l }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        UiNodeView(b.root, UiCtx(id, formIds, choiceIds, b.index))
        if (b.partial) androidx.compose.material3.Text("Part of this layout could not be drawn", style = HearthType.caption, color = Hearth.colors.textMuted)
    }
}

/** The layout could not be drawn: one quiet line, and the text behind a collapsed "Show source". Never the raw text as the bubble. */
@Composable
fun UiFailedView(b: UiFailed) {
    val c = Hearth.colors
    var open by rememberSaveable(b.source) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface).padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        androidx.compose.material3.Text("This layout could not be drawn", style = HearthType.body, color = c.textSecondary)
        androidx.compose.material3.Text(if (open) "Hide source" else "Show source", style = HearthType.caption, color = c.accentText, modifier = Modifier.heightIn(min = 32.dp).clickable { open = !open })
        if (open) androidx.compose.material3.Text(b.source, style = HearthType.caption, color = c.textMuted, modifier = Modifier.fillMaxWidth())
    }
}

private class UiCtx(val blockId: String, val forms: List<UiNode>, val choices: List<UiNode>, val index: Int) {
    fun formId(n: UiNode): String { val k = forms.indexOf(n); return if (k <= 0) blockId else "$blockId.$k" }
    fun choiceId(n: UiNode): String = blockId + "/" + (n.s("id") ?: "c${choices.indexOf(n)}")
}

private fun UiNode.tone(c: HearthColors): Color = when (s("level")) { "success" -> c.success; "warning" -> c.warning; "error" -> c.error; "info" -> c.info; else -> c.textSecondary }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UiNodeView(n: UiNode, x: UiCtx) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val msg = LocalMsg.current
    when (n.type) {
        "stack" -> if (n.b("row")) UiWrap(columns = 0) {
            n.kids.forEach { k -> Box { UiNodeView(k, x) } }
        } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { n.kids.forEach { UiNodeView(it, x) } }
        "grid" -> UiWrap(columns = 2) {
            n.kids.forEach { k -> Box { UiNodeView(k, x) } }
        }
        "card" -> Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            n.s("title")?.let { T(it, HearthType.title, if (n.s("level") != null) n.tone(c) else c.text) }
            n.kids.forEach { UiNodeView(it, x) }
        }
        "section" -> {
            var open by rememberSaveable(x.blockId, n.s("title")) { mutableStateOf(!n.b("collapsed")) }
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = if (open) "Close" else "Open") { open = !open }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    T(n.s("title").orEmpty(), HearthType.rowTitle.copy(fontWeight = FontWeight.Medium), modifier = Modifier.weight(1f)); T(if (open) "−" else "+", HearthType.title, c.textSecondary)
                }
                if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { n.kids.forEach { UiNodeView(it, x) } }
            }
        }
        "tabs" -> {
            var at by rememberSaveable(x.blockId, n.tabs.firstOrNull()?.first) { mutableIntStateOf(0) }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    n.tabs.forEachIndexed { i, (t, _) ->
                        Box(Modifier.heightIn(min = 34.dp).clip(RoundedCornerShape(17.dp)).background(if (i == at) c.accentMuted else c.raised).clickable { at = i }.padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                            T(t, HearthType.label, if (i == at) c.accentText else c.textSecondary)
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { n.tabs.getOrNull(at)?.second?.forEach { UiNodeView(it, x) } }
            }
        }
        "text" -> { val blocks = remember(n) { Markdown.parse(n.s("text").orEmpty()) }; Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { blocks.forEachIndexed { i, b -> BlockView(b, 2000 + i, false) } } }
        "stat" -> Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface).padding(horizontal = 16.dp, vertical = 12.dp)) {
            T(n.s("label").orEmpty(), HearthType.body, c.textSecondary)
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                T(n.s("value").orEmpty(), HearthType.title.copy(fontSize = androidx.compose.ui.unit.TextUnit(22f, androidx.compose.ui.unit.TextUnitType.Sp), fontWeight = FontWeight.Bold), if (n.s("level") != null) n.tone(c) else c.text)
                n.s("unit")?.let { T(it, HearthType.body, c.textSecondary) }
            }
            n.s("delta")?.let { d -> T((when (n.s("trend")) { "up" -> "↑ "; "down" -> "↓ "; else -> "" }) + d, HearthType.caption, c.textMuted) }
        }
        "meter" -> {
            val lo = n.n("min") ?: 0.0; val hi = n.n("max") ?: 100.0; val v = n.n("value") ?: 0.0
            val f = (if (hi > lo) (v - lo) / (hi - lo) else 0.0).coerceIn(0.0, 1.0).toFloat()
            val col = if (n.s("level") != null) n.tone(c) else c.accentText
            val text = Blocks18.plain(v) + (n.s("unit") ?: "")
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
            // every state still carries a word and never colour alone.
            val tint = when (level) { "success" -> c.successTint; "warning" -> c.warningTint; "error" -> c.errorTint; else -> c.infoTint }
            val head = n.s("title") ?: when (level) { "success" -> "Success"; "warning" -> "Warning"; "error" -> "Error"; else -> "Info" }
            Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min).clip(RoundedCornerShape(10.dp)).background(tint)) {
                Box(Modifier.padding(vertical = 8.dp).width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(tone))
                Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    T(head, HearthType.label, c.text)
                    T(n.s("text").orEmpty(), HearthType.body, c.textSecondary)
                }
            }
        }
        "tags" -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            n.arr("items")?.forEach { t -> Box(Modifier.heightIn(min = 28.dp).clip(RoundedCornerShape(14.dp)).background(c.surface).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) { T((t as? JsonPrimitive)?.content.orEmpty(), HearthType.body, c.textSecondary) } }
        }
        "pairs" -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            @Composable fun row(o: JsonObject, bold: Boolean) = KvRow(
                (o["label"] as? JsonPrimitive)?.content.orEmpty(), (o["value"] as? JsonPrimitive)?.content.orEmpty(),
                HearthType.rowTitle, HearthType.rowTitle.copy(fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal), if (bold) c.text else c.textSecondary)
            n.arr("items")?.forEach { (it as? JsonObject)?.let { o -> row(o, false) } }
            (n.p["total"] as? JsonObject)?.let { androidx.compose.material3.HorizontalDivider(color = c.track); row(it, true) }
        }
        "list" -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            n.arr("items")?.forEachIndexed { i, it ->
                val (t, d) = if (it is JsonObject) (it["text"] as? JsonPrimitive)?.content.orEmpty() to (it["detail"] as? JsonPrimitive)?.content else (it as? JsonPrimitive)?.content.orEmpty() to null
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { T(if (n.b("ordered")) "${i + 1}." else "•", HearthType.rowTitle, c.textSecondary, Modifier.widthIn(min = 20.dp)); Column { T(t, HearthType.rowTitle); d?.let { T(it, HearthType.body, c.textSecondary) } } }
            }
        }
        "sources" -> Blocks18.sources(n.arr("items")!!.joinToString("\n") { i -> val o = i as JsonObject; listOfNotNull((o["title"] as JsonPrimitive).content.replace("|", "/"), ((o["url"] ?: o["file"]) as JsonPrimitive).content, (o["note"] as? JsonPrimitive)?.content?.replace("|", "/")).joinToString(" | ") })?.let { SourcesView(it) }
        "image" -> PictureView(MdBlock.Picture(n.s("alt").orEmpty(), Markdown.safePath(n.s("src").orEmpty()).orEmpty()))
        "chart" -> Ui18.chartOf(n)?.let { ChartView(it, 3000 + x.index) }
        "table" -> Ui18.tableOf(n)?.let { TableView(it, 3100 + x.index) }
        "timeline" -> Ui18.timelineOf(n)?.let { TimelineView(it) }
        "board" -> Ui18.boardOf(n)?.let { BoardView(it) }
        "overlap" -> Ui18.overlapOf(n)?.let { OverlapView(it) }
        "map" -> Ui18.mapOf(n)?.let { MapView(it) }
        "weather" -> Ui18.weatherOf(n)?.let { WeatherView(it) }
        "audio" -> Ui18.audioOf(n)?.let { AudioView(it) }
        "device" -> Ui18.deviceOf(n)?.let { DeviceView(it) }
        "form" -> Ui18.formOf(n)?.let { FormView(it, x.formId(n)) }
        "button" -> {
            val live = env.userAfter(msg.key).isEmpty() && !msg.streaming
            if (n.s("send") != null || n.s("submit") == null) PillButton(n.s("label").orEmpty(), { env.send(n.s("send") ?: n.s("label").orEmpty()) }, enabled = live)
        }
        "choices" -> UiChoices(n, x.choiceId(n))
    }
}

/**
 * The work board: three lanes side by side (wrapping on a narrow screen), a count in each lane header, and a Ship it
 * button on every ready item that sends that item's own message, never a bare "ship it".
 */
@Composable
fun BoardView(b: BoardBlock) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
    val c = Hearth.colors; val env = LocalReplyEnv.current; val msg = LocalMsg.current
    val send = r.send
    val live = send != null && env.userAfter(msg.key).isEmpty() && !msg.streaming
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            T(r.title, HearthType.rowTitle)
            r.detail?.let { T(it, HearthType.body, c.textSecondary) }
            r.version?.let { T("v$it", HearthType.caption, c.textMuted) }
        }
        if (send != null) PillButton("Ship it", { env.send(send) }, enabled = live)
    }
}

private fun fmtMin(m: Int) = "%02d:%02d".format(m / 60, m % 60)

/** Consecutive (minutes, isFree) pieces of [start, end] cut at every free-interval edge. */
private fun overlapSegments(start: Int, end: Int, free: List<Pair<Int, Int>>): List<Pair<Int, Boolean>> {
    val cuts = sortedSetOf(start, end)
    free.forEach { cuts += it.first; cuts += it.second }
    val pts = cuts.toList()
    return pts.zipWithNext().mapNotNull { (a, b) -> if (b > a) (b - a) to free.any { a >= it.first && b <= it.second } else null }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.OverlapBar(segments: List<Pair<Int, Boolean>>, allFree: Boolean) {
    val c = Hearth.colors
    Row(Modifier.weight(1f).height(14.dp).clip(RoundedCornerShape(7.dp))) {
        segments.forEach { (mins, on) -> Box(Modifier.weight(mins.toFloat()).fillMaxHeight().background(if (on) if (allFree) c.accentMuted else c.accentText else c.track)) }
    }
}

/** One person's free time on a track, and below it the span where everyone is free. */
@Composable
fun OverlapView(b: Ui18.OverlapData) {
    val c = Hearth.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        b.title?.let { androidx.compose.material3.Text(it, style = HearthType.rowTitle.copy(fontWeight = FontWeight.SemiBold), color = c.text) }
        androidx.compose.material3.Text(fmtMin(b.start) + "\u2013" + fmtMin(b.end), style = HearthType.caption, color = c.textMuted)
        b.people.forEach { p ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                androidx.compose.material3.Text(p.name, style = HearthType.rowTitle, color = c.text, maxLines = 1, modifier = Modifier.width(76.dp))
                OverlapBar(overlapSegments(b.start, b.end, p.free), allFree = false)
            }
        }
        val cuts = sortedSetOf(b.start, b.end)
        b.people.forEach { p -> p.free.forEach { cuts += it.first; cuts += it.second } }
        val allFree = cuts.toList().zipWithNext().mapNotNull { (a, bb) -> if (bb > a) (bb - a) to b.people.all { p -> p.free.any { a >= it.first && bb <= it.second } } else null }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            androidx.compose.material3.Text("All free", style = HearthType.rowTitle, color = c.textSecondary, maxLines = 1, modifier = Modifier.width(76.dp))
            OverlapBar(allFree, allFree = true)
        }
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

/** A choices node: tap sends the label (single) or toggles and sends (multi). Answered once the person speaks next. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UiChoices(n: UiNode, id: String) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val msg = LocalMsg.current
    val options = n.arr("options")!!.map { (it as JsonPrimitive).content }; val multi = n.b("multi")
    val next = env.userAfter(msg.key).firstOrNull()
    val answer = next?.let { Ui18.splitChoiceAnswer(it) }
    val picked: Set<Int>? = when {
        next == null -> null
        answer != null && answer.second == id -> answer.third.toSet()
        else -> options.indices.filter { options[it].equals(next.trim(), true) }.toSet()
    }
    val live = next == null && !msg.streaming
    var sel by remember { mutableStateOf(setOf<Int>()) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        n.s("prompt")?.let { T(it, HearthType.rowTitle) }
        options.forEachIndexed { i, o ->
            val on = if (picked != null) i in picked else i in sel
            val dim = picked != null && !on
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp)).background(if (on) c.accentMuted else c.surface).alpha(if (dim) 0.4f else 1f)
                    .clickable(enabled = live, role = androidx.compose.ui.semantics.Role.Button, onClickLabel = "Choose $o") {
                        if (multi) sel = if (i in sel) sel - i else sel + i else env.send(Ui18.choiceAnswer(id, options, setOf(i)))
                    }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                T(o, HearthType.rowTitle.copy(fontWeight = FontWeight.Medium), c.text, Modifier.weight(1f))
                if (on) T("✓", HearthType.rowTitle, c.accentText)
            }
        }
        if (multi && picked == null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { PillButton("Send", { env.send(Ui18.choiceAnswer(id, options, sel)) }, enabled = sel.isNotEmpty() && live) }
    }
}


/**
 * Wraps children onto rows, 8 dp apart. [columns] > 0: that many equal columns (one column when the width is under 2 x 140 dp);
 * 0: children keep their own width (at least 140 dp) and wrap. Plain measuring, no intrinsics and no subcomposition of its own, so it
 * is safe around tables and charts (1.12.1's FlowRow asked them for intrinsic sizes and they cannot answer: the app crashed).
 */
@Composable
private fun UiWrap(columns: Int, content: @Composable () -> Unit) {
    Layout(content, Modifier.fillMaxWidth(), object : MeasurePolicy {
        override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
            val gap = 8.dp.roundToPx(); val minW = 140.dp.roundToPx()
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
