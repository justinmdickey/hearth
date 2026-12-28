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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.ui.components.HSwitch
import dev.dickey.hearth.ui.components.PickChip
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthColors
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * The newer parts of the `ui` block: values a person sets and the words that follow them, marks beside words,
 * drawings, lanes, a timer. The rules live in [UiPieces] and [UiDraw]; this file only draws.
 */

/** The values of one block as they are now, and where what the person set is kept. */
internal class UiLive(val vars: Map<String, Double> = emptyMap(), private val key: String = "", private val state: MutableMap<String, String>? = null, private val kept: (String) -> String? = { null }, private val keep: (String, String?) -> Unit = { _, _ -> }) {
    /** What the person did to a part of this block. Kept with the block, so that it is still so after a restart. */
    fun get(part: String): String? = (state?.get("$key:$part") ?: kept(part))?.ifEmpty { null }
    fun put(part: String, value: String?) { state?.put("$key:$part", value.orEmpty()); keep(part, value) }
    fun with(vars: Map<String, Double>) = UiLive(vars, key, state, kept, keep)
    /** Where every setter stands: a slider or a switch by its value, a pick by the place of its option. */
    fun at(setters: List<UiSetter>): Map<String, Double> = setters.associate { s -> s.name to (get((if (s.type == "pick") "i:" else "v:") + s.name)?.toDoubleOrNull() ?: s.first) }
    fun fill(s: String): String = UiPieces.fill(s, vars)
    fun figure(s: String): String = UiPieces.figure(s, vars)
    fun set(name: String, v: Double) = put("v:$name", v.toString())
}

internal val LocalUiLive = compositionLocalOf { UiLive() }

/** Everything inside reads the block's values from here; a value the person changed redraws what follows it. */
@Composable
internal fun UiLiveScope(b: UiBlock, content: @Composable () -> Unit) {
    val env = LocalReplyEnv.current
    val key = LocalMsg.current.key + "#" + b.index + "ui"
    val id = blockId(b.index)
    val names = remember(b) { UiPieces.vars(b.root.p).keys.toList() }
    val setters = remember(b) { UiAnswers.setters(b.root) }
    // Where a value was not touched here, it stands where it stood when it was sent: from another device, or before.
    val sent = if (setters.isEmpty()) emptyMap() else UiAnswers.find(env.userAfter(LocalMsg.current.key), "$id/set")?.let { UiAnswers.readSet(setters, it) }.orEmpty()
    fun was(part: String): String? = sent[part.substringAfter(':')]?.let { at -> val s = setters.firstOrNull { it.name == part.substringAfter(':') }; if (part.startsWith("i:")) at.toInt().toString() else if (part.startsWith("v:")) (if (s?.type == "pick") s.numbers.getOrNull(at.toInt()) else at)?.toString() else null }
    val first = UiLive(emptyMap(), key, env.state, { env.blocks.get("ui:$id:$it") ?: was(it) }, { part, v -> env.blocks.put("ui:$id:$part", v) })
    val set = HashMap<String, Double>()
    for (n in names) first.get("v:$n")?.toDoubleOrNull()?.let { set[n] = it }
    CompositionLocalProvider(LocalUiLive provides first.with(if (names.isEmpty()) emptyMap() else UiPieces.vars(b.root.p, set)), content = content)
}

internal fun toneColor(t: String?, c: HearthColors, plain: Color = c.text): Color = when (t) {
    "muted" -> c.textMuted; "accent" -> c.accentText; "good" -> c.success; "warn" -> c.warning; "bad" -> c.error; "info" -> c.info; else -> plain
}

/** A size that grows with the person's text size. */
@Composable
internal fun scaled(v: Int): Dp = with(LocalDensity.current) { v.sp.toDp() }

// ---------- marks ----------

/** One of the small icons, drawn from its strokes. */
@Composable
internal fun IconMark(name: String, tint: Color, size: Dp = scaled(18)) {
    val strokes = remember(name) { UiPieces.strokes(name) }
    Canvas(Modifier.size(size).semantics { contentDescription = name }) {
        val k = this.size.minDimension / 24f
        val p = Path()
        for (s in strokes) when (s.op) {
            'M' -> p.moveTo(s.n[0] * k, s.n[1] * k)
            'L' -> p.lineTo(s.n[0] * k, s.n[1] * k)
            'Q' -> p.quadraticTo(s.n[0] * k, s.n[1] * k, s.n[2] * k, s.n[3] * k)
            'Z' -> p.close()
            'O' -> p.addOval(Rect(Offset(s.n[0] * k, s.n[1] * k), s.n[2] * k))
        }
        drawPath(p, tint, style = Stroke(1.75f * k, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

internal fun JsonObject.hasMark() = "bar" in this || "ring" in this || "dots" in this || "spark" in this || "icon" in this

/** The mark of a list item, a pair or a table cell: a small bar, a ring, dots or an icon. It says in words what it shows. */
@Composable
internal fun MarkView(m: JsonObject) {
    val c = Hearth.colors; val vars = LocalUiLive.current.vars
    val tone = UiPieces.str(m["tone"])?.takeIf { it != "plain" }
    val col = if (tone == null) c.accent else toneColor(tone, c)
    val words = UiPieces.markWords(m, vars).orEmpty()
    val said = Modifier.semantics { contentDescription = words }
    when {
        "bar" in m -> {
            val f = ((UiPieces.value(m["bar"], vars) ?: 0.0) / 100).coerceIn(0.0, 1.0).toFloat()
            Box(said.width(64.dp).height(8.dp).clip(RoundedCornerShape(4.dp)).background(c.track)) { Box(Modifier.fillMaxWidth(f).height(8.dp).clip(RoundedCornerShape(4.dp)).background(col)) }
        }
        "dots" in m -> {
            val of = (UiPieces.num(m["of"]) ?: 5.0).toInt().coerceIn(1, 10); val d = UiPieces.num(m["dots"]) ?: 0.0
            Row(said, horizontalArrangement = Arrangement.spacedBy(3.dp)) { repeat(of) { i -> Box(Modifier.size(8.dp).clip(CircleShape).background(if (i < d) col else c.track)) } }
        }
        "ring" in m -> {
            val f = ((UiPieces.value(m["ring"], vars) ?: 0.0) / 100).coerceIn(0.0, 1.0).toFloat()
            Canvas(said.size(20.dp)) {
                val w = 4.dp.toPx(); val d = size.minDimension - w
                drawArc(c.track, 0f, 360f, false, Offset(w / 2, w / 2), Size(d, d), style = Stroke(w))
                drawArc(col, -90f, 360f * f, false, Offset(w / 2, w / 2), Size(d, d), style = Stroke(w))
            }
        }
        "spark" in m -> SparkLine(UiPieces.spark(m).orEmpty(), col, said.width(64.dp).height(20.dp))
        "icon" in m -> IconMark(UiPieces.str(m["icon"]).orEmpty(), if (tone == null) c.text else toneColor(tone, c))
    }
}

/** The course of a value as a thin line that ends in a dot: the newest number, which stands beside it in words. */
@Composable
internal fun SparkLine(values: List<Double?>, col: Color, modifier: Modifier) {
    val runs = remember(values) { UiPieces.sparkRuns(values) }
    Canvas(modifier) {
        val dot = 2.5.dp.toPx(); val line = Stroke(1.75.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun at(p: Pair<Float, Float>) = Offset(dot + p.first * (size.width - 2 * dot), dot + p.second * (size.height - 2 * dot))
        for (run in runs) {
            val path = Path().apply { moveTo(at(run[0]).x, at(run[0]).y); run.forEach { lineTo(at(it).x, at(it).y) } }
            drawPath(path, col, style = line)
        }
        runs.lastOrNull()?.lastOrNull()?.let { drawCircle(col, dot, at(it)) }
    }
}

/** Whether something is on the screen: it hangs on [modifier], and scrolled out of sight it is not. */
internal class OnScreen {
    var seen by mutableStateOf(true)
        private set
    val modifier: Modifier = Modifier.onGloballyPositioned { seen = !it.boundsInWindow().isEmpty }
}

/**
 * The words of a figure that counts down to [until]. They are worked out again only when they change (at most a minute
 * apart, so that a changed clock is noticed), and only while [place] is on the screen.
 */
@Composable
internal fun countdownWords(until: String, place: OnScreen): UiTime.Said {
    val still = LocalStill.current || LocalReplyEnv.current.reduceMotion
    val zone = java.time.ZoneId.systemDefault(); val clock = LocalUiClock.current
    val at = remember(until, zone) { UiTime.millis(until, zone) } ?: return UiTime.Said("", 0)
    val day = remember(until) { UiTime.isDay(until) }
    var now by remember(until) { mutableLongStateOf(clock()) }
    val owner = LocalLifecycleOwner.current
    val seen = place.seen
    LaunchedEffect(owner, at, still, seen) {
        if (seen) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { now = clock(); kotlinx.coroutines.delay(UiTime.countdown(UiTime.left(at, now, day, zone), still, day).next.coerceIn(20L, 60_000L)) }
        }
    }
    return UiTime.countdown(UiTime.left(at, now, day, zone), still, day)
}

/** The time of day, for figures that count down; a test sets its own. */
internal val LocalUiClock = androidx.compose.runtime.staticCompositionLocalOf<() -> Long> { System::currentTimeMillis }

/** Words with their mark: an icon stands in front of them, any other mark after them. */
@Composable
internal fun Marked(m: JsonObject?, modifier: Modifier = Modifier, fill: Boolean = true, content: @Composable (Modifier) -> Unit) {
    if (m == null || !m.hasMark()) { content(modifier); return }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // In a table the mark stands right behind its words; in a row of its own it goes to the far end.
        val words = if (fill) Modifier.weight(1f) else Modifier
        if ("icon" in m && "bar" !in m && "ring" !in m && "dots" !in m && "spark" !in m) { MarkView(m); content(words) } else { content(words); MarkView(m) }
    }
}

// ---------- values a person sets ----------

@Composable
internal fun SliderPart(n: UiNode) {
    val c = Hearth.colors; val live = LocalUiLive.current
    val name = n.s("name").orEmpty(); val lo = n.n("min") ?: 0.0; val hi = n.n("max") ?: 1.0
    val v = (live.vars[name] ?: n.n("value") ?: lo).coerceIn(lo, hi)
    val shown = UiPieces.withUnit(UiPieces.number(v), n.s("unit"))
    Column(Modifier.fillMaxWidth()) {
        KvRow(n.s("label") ?: name, shown, HearthType.body, HearthType.title, c.textSecondary, c.text)
        if (!LocalStill.current) Slider(
            v.toFloat(), { live.set(name, UiPieces.snap(it.toDouble(), lo, hi, n.n("step"))) }, valueRange = lo.toFloat()..hi.toFloat(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = n.s("label") ?: name },
            colors = SliderDefaults.colors(thumbColor = c.accent, activeTrackColor = c.accent, inactiveTrackColor = c.track),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PickPart(n: UiNode) {
    val c = Hearth.colors; val live = LocalUiLive.current
    val name = n.s("name").orEmpty(); val opts = n.arr("options") ?: JsonArray(emptyList())
    val first = maxOf(0, opts.indexOfFirst { it == n.p["value"] })
    val at = live.get("i:$name")?.toIntOrNull()?.takeIf { it in opts.indices } ?: first
    fun words(i: Int): String = UiPieces.num(opts[i])?.let { UiPieces.withUnit(UiPieces.number(it), n.s("unit")) } ?: UiPieces.str(opts[i]).orEmpty()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        n.s("label")?.let { T(it, HearthType.body, c.textSecondary) }
        if (LocalStill.current) T(words(at), HearthType.title)
        else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            opts.indices.forEach { i -> PickChip(words(i), i == at, { live.put("i:$name", i.toString()); live.set(name, UiPieces.option(opts[i], i)) }) }
        }
    }
}

@Composable
internal fun TogglePart(n: UiNode) {
    val c = Hearth.colors; val live = LocalUiLive.current
    val name = n.s("name").orEmpty(); val on = (live.vars[name] ?: 0.0) != 0.0
    val row = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Row(if (LocalStill.current) row else row.toggleable(on, role = Role.Switch) { live.set(name, if (it) 1.0 else 0.0) }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        T(n.s("label") ?: name, HearthType.rowTitle, c.text, Modifier.weight(1f))
        if (LocalStill.current) T(if (on) "On" else "Off", HearthType.body, c.textSecondary) else HSwitch(on)
    }
}

/** A countdown. It keeps counting while it is off the screen: what is kept is when it ends, not a count. */
@Composable
internal fun TimerPart(n: UiNode) {
    val c = Hearth.colors; val live = LocalUiLive.current
    val total = (n.n("seconds") ?: 0.0).toInt()
    val key = "t:" + n.p.toString().hashCode()
    val state = live.get(key)
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val runs = UiPieces.timerRuns(state, total, now)
    LaunchedEffect(state) { while (UiPieces.timerRuns(live.get(key), total, System.currentTimeMillis())) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(250) }; now = System.currentTimeMillis() }
    val left = UiPieces.timerLeft(state, total, now)
    Row(Modifier.fillMaxWidth().figure(12), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            n.s("label")?.let { T(it, HearthType.body, c.textSecondary) }
            T(UiPieces.clock(left), HearthType.title.copy(fontSize = 30.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"), if (left == 0) c.textSecondary else c.text)
            if (left == 0) T("Done", HearthType.caption, c.textSecondary)
        }
        if (!LocalStill.current) {
            PillButton(if (runs) "Pause" else "Start", { val t = System.currentTimeMillis(); now = t; live.put(key, UiPieces.timerTap(live.get(key), total, t)) })
            PillButton("Reset", { live.put(key, null); now = System.currentTimeMillis() }, enabled = state != null, quiet = true)
        }
    }
}

// ---------- lists that are ticked or opened ----------

@Composable
internal fun ListPart(n: UiNode) {
    val c = Hearth.colors; val live = LocalUiLive.current; val still = LocalStill.current
    val base = "l:" + n.p.toString().hashCode()
    val check = n.b("check"); val reveal = n.b("reveal")
    val items = n.arr("items").orEmpty()
    val bare = UiPieces.listBare(n.b("ordered"), items)
    // Rows with a second line stand further apart than the two lines of a row; rows that are pressed have their own height.
    val apart = if (check || reveal) 0.dp else if (items.any { it is JsonObject && "detail" in it }) 10.dp else if (bare) 6.dp else 4.dp
    Column(verticalArrangement = Arrangement.spacedBy(apart)) {
        n.arr("items")?.forEachIndexed { i, it ->
            val o = it as? JsonObject
            val t = live.fill(if (o != null) UiPieces.str(o["text"]).orEmpty() else (it as? JsonPrimitive)?.content.orEmpty())
            val d = o?.let { x -> UiPieces.str(x["detail"]) }?.let(live::fill)
            val on = live.get("$base:$i") == "1"
            val icon = o != null && "icon" in o && "bar" !in o && "ring" !in o && "dots" !in o && "spark" !in o
            val tap = (check || (reveal && d != null)) && !still
            val row = if (tap) Modifier.fillMaxWidth().heightIn(min = 44.dp).toggleable(on, role = if (check) Role.Checkbox else Role.Button) { v -> live.put("$base:$i", if (v) "1" else null) } else Modifier.fillMaxWidth()
            Row(row, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = if (tap) Alignment.CenterVertically else Alignment.Top) {
                when {
                    check -> Box(Modifier.size(scaled(18)).clip(RoundedCornerShape(5.dp)).background(if (on) c.accent else Color.Transparent).border(1.5.dp, if (on) c.accent else c.textMuted, RoundedCornerShape(5.dp)), contentAlignment = Alignment.Center) { if (on) IconMark("check", c.onAccent, scaled(14)) }
                    icon -> Box(Modifier.height(scaled(24)), contentAlignment = Alignment.Center) { MarkView(o!!) }
                    // One row with an icon in front, and every row keeps that place: the words stand under each other.
                    UiPieces.listIcons(items) && !n.b("ordered") -> T("•", HearthType.rowTitle, c.textSecondary, Modifier.width(scaled(18)), align = androidx.compose.ui.text.style.TextAlign.Center)
                    bare -> {}
                    else -> T(if (n.b("ordered")) "${i + 1}." else "•", HearthType.rowTitle, c.textSecondary, Modifier.width(scaled(20)))
                }
                Column(Modifier.weight(1f)) {
                    UiWords(t, HearthType.rowTitle, if (check && on) c.textSecondary else c.text)
                    if (d != null) { if (reveal && !on && !still) T("Tap to show", HearthType.caption, c.textMuted) else UiWords(d, HearthType.body, c.textSecondary) }
                }
                if (o != null && !icon && o.hasMark()) Box(Modifier.align(Alignment.CenterVertically)) { MarkView(o) }
            }
        }
    }
}

/** A line of words with bold, italic, code and links as in a chat; a link here opens like one anywhere else. */
@Composable
internal fun UiWords(text: String, style: TextStyle, color: Color) {
    val c = Hearth.colors
    val shown = remember(text, c) { spansToAnnotated(Markdown.inline(text), c) }
    LinkText(shown, style = style, color = color)
}

// ---------- a table that is never cut off ----------

/** The grid with marks in its cells; a column of long words is written under each row with its heading in front. */
@Composable
private fun tableWidths(t: MdBlock.Table, marks: List<List<JsonObject?>>?, scale: Float, sorted: Int? = null): List<Float> = t.header.indices.map { col ->
    fun words(spans: List<Span>?) = spans.orEmpty().joinToString("") { it.text }
    var cell = (words(t.header[col]).length + if (col == sorted) 2 else 0) * 9.5f * scale   // a sorted column has an arrow behind its heading
    t.rows.forEachIndexed { r, row -> cell = maxOf(cell, words(row.getOrNull(col)).length.coerceAtMost(28) * 9.5f * scale + UiPieces.markRoom(marks?.getOrNull(r)?.getOrNull(col))) }
    cell + 16f
}

@Composable
internal fun UiTable(t: MdBlock.Table, marks: List<List<JsonObject?>>?, under: List<Int>, index: Int, side: List<Double>? = null) {
    val c = Hearth.colors; val still = LocalStill.current
    fun words(spans: List<Span>?) = spans.orEmpty().joinToString("") { it.text }
    val cols = t.header.indices.filter { it !in under }
    val said = remember(t) { t.rows.map { r -> r.map { words(it) } } }
    val order = rememberTableOrder(index, said)
    // The first column takes what the others leave and may wrap; every other column is as wide as its longest
    // words (and its mark), so a number is never broken and a heading never cut short.
    val wide = tableWidths(t, marks, LocalDensity.current.fontScale, order.col)
    fun RowScope.cell(k: Int, i: Int): Modifier = if (side != null) Modifier.weight(side[i].toFloat()) else if (k == 0) Modifier.weight(1f) else Modifier.width(wide[i].dp)
    // As in every table of the app: headings in capitals, a column of numbers set to the right.
    val right = t.header.indices.map { i -> i > 0 && t.right.getOrNull(i) == true && marks?.none { it.getOrNull(i)?.hasMark() == true } != false }
    val end = androidx.compose.ui.text.style.TextAlign.End
    Column(Modifier.fillMaxWidth()) {
        TableFilter(order, said.size)
        // A grid of one column has no heading row: its other columns stand under each row behind their headings.
        if (cols.size > 1) Row(Modifier.fillMaxWidth()) {
            cols.forEachIndexed { k, i -> T(words(t.header[i]).uppercase() + order.mark(i), HearthType.captionHeading, if (order.col == i) c.accentText else c.textMuted, cell(k, i).then(if (still) Modifier else Modifier.clickable(onClickLabel = "Sort by " + words(t.header[i]).ifBlank { "column ${i + 1}" }) { order.sort(i) }).padding(horizontal = 8.dp, vertical = 12.dp), maxLines = if (side != null) 2 else 1, align = if (right[i]) end else null) }
        }
        order.rows.forEach { r ->
            val row = t.rows[r]
            HorizontalDivider(color = c.hairline)
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    cols.forEachIndexed { k, i ->
                        val m = marks?.getOrNull(r)?.getOrNull(i); val text = words(row.getOrNull(i))
                        Marked(m, cell(k, i).padding(horizontal = 8.dp), fill = false) { mod ->
                            // A tone without a mark of its own is the color of the words.
                            if (text.isNotEmpty() || m == null) T(text, HearthType.rowTitle, if (m == null || m.hasMark()) c.text else toneColor(UiPieces.str(m["tone"]), c), mod, align = if (right[i]) end else null)
                            else Spacer(Modifier.width(0.dp))
                        }
                    }
                }
                under.forEach { i ->
                    val text = words(row.getOrNull(i)); val h = words(t.header[i]); val m = marks?.getOrNull(r)?.getOrNull(i)?.takeIf { it.hasMark() }
                    if (text.isEmpty() && m == null) return@forEach
                    // With nothing left in the grid the names stand under each other, and so do the values behind them; a mark goes with its words.
                    if (cols.size == 1 && h.isNotBlank()) Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        T(h, HearthType.caption, c.textMuted, Modifier.weight(0.4f))
                        Row(Modifier.weight(0.6f), horizontalArrangement = Arrangement.spacedBy(8.dp)) { if (text.isNotEmpty()) T(text, HearthType.body, c.text, Modifier.weight(1f, fill = false)); m?.let { MarkView(it) } }
                    } else Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        T(if (h.isBlank()) text else "$h: $text".trimEnd(' ', ':'), HearthType.body, c.textSecondary, Modifier.weight(1f, fill = false)); m?.let { MarkView(it) }
                    }
                }
            }
        }
    }
}

/** A table of a `ui` block: as it always was when it fits and has only words; otherwise the grid above. */
@Composable
internal fun UiTablePart(n: UiNode, index: Int) {
    val live = LocalUiLive.current
    val t = Ui18.tableOf(n, live.vars) ?: return
    val marks = Ui18.cellsOf(n)
    val scale = LocalDensity.current.fontScale.toDouble()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        fun words(spans: List<Span>?) = spans.orEmpty().joinToString("") { it.text }
        val heads = t.header.map { words(it).length }
        val lens = t.header.indices.map { i -> t.rows.maxOfOrNull { r -> words(r.getOrNull(i)).length } ?: 0 }
        val first = UiPieces.tableUnder(lens, heads, maxWidth.value.toDouble(), 8 * scale)
        val fits = UiPieces.tableFits(lens, heads, first, maxWidth.value.toDouble(), 8 * scale)
        val side = if (first.isEmpty() && fits) null else UiPieces.tableSide(t.header.indices.map { i -> t.rows.map { r -> words(r.getOrNull(i)) } }, maxWidth.value.toDouble(), 8 * scale)
        // What is left of the grid when the long columns, and those without room, are written under each row.
        val under = run {
            val marked = t.header.indices.map { i -> marks?.any { it.getOrNull(i)?.hasMark() == true } == true }
            val room = UiPieces.tableRoom(first, tableWidths(t, marks, scale.toFloat()).map { it.toDouble() }, marked, maxWidth.value.toDouble(), 96 * scale)
            UiPieces.tableAlone(room, t.header.map { words(it).isNotBlank() }, marked)
        }
        // Things with one long note each stay a grid with the note under each row: their figures stand beside their names.
        val noted = fits && under.size == 1 && words(t.header[0]).isNotBlank()
        val lift = if ((first.isEmpty() && fits) || side != null || noted) null else rememberLift(t, marks, maxWidth)
        if (lift != null) {
            val order = rememberTableOrder(index, remember(t) { t.rows.map { r -> r.map { words(it) } } })
            Column(Modifier.fillMaxWidth()) { TableFilter(order, t.rows.size); LiftedTable(t, marks, order, lift) }
        } else if (marks == null && (first.isEmpty() || !fits || side != null)) TableView(t, index)
        else if (side != null) UiTable(t, marks, emptyList(), index, side)
        else UiTable(t, marks, under, index)
    }
}

// ---------- one whole and its parts ----------

/** A stacked bar with one label is the split of one whole: one full-width bar, and each part named once with its value and its share. */
@Composable
internal fun ShareBar(b: MdBlock.Chart) {
    val c = Hearth.colors
    val colors = listOf(c.accent, c.info, c.success, c.warning, c.textSecondary, c.error, c.textMuted)
    val parts = b.series.map { it.name to (it.values.firstOrNull()?.takeIf { v -> !v.isNaN() && v > 0 } ?: 0.0) }
    val sum = parts.sumOf { it.second }.takeIf { it > 0 } ?: 1.0
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().height(16.dp).clip(RoundedCornerShape(8.dp)), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            parts.forEachIndexed { k, p -> if (p.second > 0) Box(Modifier.weight((p.second / sum).toFloat().coerceAtLeast(0.004f)).height(16.dp).background(colors[k % colors.size])) }
        }
        parts.forEachIndexed { k, p ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(colors[k % colors.size]))
                KvRow(p.first, UiPieces.withUnit(UiPieces.number(p.second), b.unit) + " · " + UiPieces.share(p.second, sum), HearthType.body, HearthType.body, c.textSecondary, c.text)
            }
        }
        T("Total " + UiPieces.withUnit(UiPieces.number(sum), b.unit), HearthType.caption, c.textMuted)
    }
}

// ---------- lanes ----------

/** Rows over one shared scale: a week of days, a day of hours, the beds of a garden over the months. */
@Composable
internal fun LanesPart(n: UiNode) {
    val c = Hearth.colors; val live = LocalUiLive.current
    val labels = n.arr("labels")?.map { (it as? JsonPrimitive)?.content.orEmpty() } ?: return
    val count = labels.size
    val tm = rememberTextMeasurer(); val density = LocalDensity.current
    fun wide(t: String, style: TextStyle) = with(density) { tm.measure(t, style, maxLines = 1, softWrap = false).size.width.toDp() }
    val barText = HearthType.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    val head = HearthType.caption.copy(fontSize = 11.sp)
    val side = scaled(58)
    Column(Modifier.fillMaxWidth().figure(12), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        n.s("title")?.let { T(live.fill(it), HearthType.title) }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val track = maxWidth - side - 8.dp
            val cell = track / count
            // Scale labels that would run into each other are thinned out evenly; the first is always written.
            val step = UiPieces.laneStep(count, (labels.maxOfOrNull { wide(it, head) } ?: 0.dp).value.toDouble() + 4, track.value.toDouble())
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Spacer(Modifier.width(side))
                    Box(Modifier.width(track).height(scaled(16))) {
                        labels.forEachIndexed { i, l -> if (i % step == 0) Box(Modifier.offset(x = cell * i).width(cell * step.coerceAtMost(count - i)), contentAlignment = if (step == 1) Alignment.Center else Alignment.CenterStart) { T(l, head, c.textMuted, maxLines = 1) } }
                    }
                }
                val rest = ArrayList<Pair<String, List<Pair<String, String>>>>()
                n.arr("rows")?.forEach { r ->
                    val row = r as? JsonObject ?: return@forEach
                    val out = ArrayList<Pair<String, String>>()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        T(UiPieces.str(row["label"]).orEmpty(), HearthType.caption, c.textSecondary, Modifier.width(side), maxLines = 2)
                        Box(Modifier.width(track).height(30.dp).clip(RoundedCornerShape(6.dp)).background(c.raised)) {
                            Canvas(Modifier.width(track).height(30.dp)) { for (i in 1 until count) drawLine(c.hairline, Offset(size.width * i / count, 0f), Offset(size.width * i / count, size.height), 1.dp.toPx()) }
                            (row["items"] as? JsonArray)?.forEach { e ->
                                val item = e as? JsonObject ?: return@forEach
                                val from = UiPieces.num(item["from"]) ?: return@forEach; val to = UiPieces.num(item["to"]) ?: (from + 1)
                                val w = cell * (to - from).toFloat() - 3.dp
                                val label = UiPieces.str(item["label"])?.let(live::fill)
                                val fits = label == null || wide(label, barText) + 8.dp <= w
                                if (label != null && !fits) out += labels.getOrNull(from.toInt()).orEmpty() to label
                                val tone = UiPieces.str(item["tone"])?.takeIf { t -> t != "plain" } ?: "accent"
                                val muted = tone == "muted"
                                Box(Modifier.offset(x = cell * from.toFloat(), y = 3.dp).width(w.coerceAtLeast(2.dp)).height(24.dp).clip(RoundedCornerShape(5.dp)).background(if (muted) c.track else if (tone == "accent") c.accent else toneColor(tone, c)).semantics { contentDescription = label.orEmpty() }, contentAlignment = Alignment.CenterStart) {
                                    if (label != null && fits) T(label, barText, if (muted) c.textSecondary else if (tone == "accent") c.onAccent else c.background, Modifier.padding(horizontal = 4.dp), maxLines = 1)
                                }
                            }
                        }
                    }
                    rest += UiPieces.str(row["label"]).orEmpty() to out
                }
                // A label too long for its bar is not cut: the bar is bare and the label is written under the lanes, a line a lane.
                UiPieces.laneNotes(rest).forEach { T(it, HearthType.caption, c.textSecondary) }
            }
        }
    }
}

// ---------- a drawing ----------

@Composable
internal fun DrawPart(n: UiNode) {
    val c = Hearth.colors; val live = LocalUiLive.current
    val read = remember(n, live.vars) { UiDraw.shapes(n.p, live.vars) }
    val caption = n.s("caption")?.let(live::fill); val alt = n.s("alt")?.let(live::fill)
    // Nothing left to draw (a value moved a shape out of what can be worked out): its words, never an empty frame.
    if (read.isEmpty()) { Column(Modifier.fillMaxWidth().figure(12)) { T(caption ?: alt ?: "This drawing could not be drawn", HearthType.body, c.textSecondary) }; return }
    val w = n.n("width") ?: 100.0
    val tm = rememberTextMeasurer(); val density = LocalDensity.current; val scale = density.fontScale.toDouble()
    val text = HearthType.caption
    Column(Modifier.fillMaxWidth().figure(12), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // A drawing beside controls keeps its frame, so it does not jump as he moves them.
            val (shapes, h) = if (live.vars.isEmpty()) UiDraw.crop(read, w, n.n("height") ?: 60.0, maxWidth.value.toDouble()) else read to (n.n("height") ?: 60.0)
            val f = UiDraw.fit(w, h, maxWidth.value.toDouble())
            val labels = UiDraw.place(UiDraw.wants(shapes, f[0], w, h), f[1], f[2], scale) { t, size -> with(density) { tm.measure(t, text.copy(fontSize = size.sp), maxLines = 1, softWrap = false).size.width.toDp().value.toDouble() } }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Canvas(Modifier.align(Alignment.CenterHorizontally).width(f[1].dp).height(f[2].dp).semantics { contentDescription = alt ?: caption ?: "Drawing" }) {
                    val k = (f[0].dp.toPx())
                    for (s in shapes) drawShape(s, k, c)
                    for (l in labels.placed) {
                        val laid = tm.measure(l.text, text.copy(fontSize = l.size.sp, color = toneColor(l.tone, c)), maxLines = 1, softWrap = false)
                        drawText(laid, topLeft = Offset(l.x.dp.toPx() - laid.size.width / 2f, l.y.dp.toPx() - laid.size.height / 2f))
                    }
                }
                if (labels.key.isNotEmpty()) T(labels.key.joinToString(" · "), HearthType.caption, c.textSecondary)
            }
        }
        caption?.let { T(it, HearthType.caption, c.textSecondary) }
    }
}

private fun DrawScope.drawShape(s: UiDraw.Shape, k: Float, c: HearthColors) {
    val line = toneColor(s.tone, c, c.textSecondary)
    val soft = if (s.tone == "plain") c.track else line.copy(alpha = 0.28f)
    val stroke = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun x(v: Double) = (v * k).toFloat()
    when (s.kind) {
        "rect" -> {
            val at = Offset(x(s.x), x(s.y)); val size = Size(x(s.w), x(s.h)); val r = CornerRadius(4.dp.toPx())
            if (s.share != null) { val cut = UiDraw.shareBox(s).second; clipRect(x(cut[0]), x(cut[1]), x(cut[0] + cut[2]), x(cut[1] + cut[3])) { drawRoundRect(line, at, size, r) } }
            else if (s.fill) drawRoundRect(soft, at, size, r)
            drawRoundRect(line, at, size, r, style = stroke)
        }
        "circle" -> {
            val at = Offset(x(s.x), x(s.y))
            if (s.share != null) { val cut = UiDraw.shareBox(s).second; clipRect(x(cut[0]), x(cut[1]), x(cut[0] + cut[2]), x(cut[1] + cut[3])) { drawCircle(line, x(s.r), at) } }
            else if (s.fill) drawCircle(soft, x(s.r), at)
            drawCircle(line, x(s.r), at, style = stroke)
        }
        "arc" -> {
            val sweep = (((s.to - s.from) % 360 + 360) % 360).toFloat()
            val box = Offset(x(s.x - s.r), x(s.y - s.r)); val size = Size(x(2 * s.r), x(2 * s.r))
            if (s.fill) drawArc(soft, s.from.toFloat() - 90f, sweep, true, box, size)
            drawArc(line, s.from.toFloat() - 90f, sweep, s.fill, box, size, style = stroke)
        }
        "line" -> {
            drawLine(line, Offset(x(s.x), x(s.y)), Offset(x(s.x2), x(s.y2)), 1.5.dp.toPx(), StrokeCap.Round)
            if (s.arrow) {
                val an = atan2(s.y2 - s.y, s.x2 - s.x); val len = 7.dp.toPx()
                val p = Path().apply {
                    moveTo(x(s.x2), x(s.y2))
                    lineTo(x(s.x2) - len * cos(an + 0.45).toFloat(), x(s.y2) - len * sin(an + 0.45).toFloat())
                    lineTo(x(s.x2) - len * cos(an - 0.45).toFloat(), x(s.y2) - len * sin(an - 0.45).toFloat())
                    close()
                }
                drawPath(p, line)
            }
        }
        "path" -> {
            val p = Path().apply {
                moveTo(x(s.points[0].first), x(s.points[0].second))
                if (s.smooth && s.points.size > 2) UiDraw.curve(s.points, s.closed).forEach { q -> cubicTo(x(q[0]), x(q[1]), x(q[2]), x(q[3]), x(q[4]), x(q[5])) }
                else s.points.drop(1).forEach { q -> lineTo(x(q.first), x(q.second)) }
                if (s.closed) close()
            }
            if (s.fill && s.closed) drawPath(p, soft)
            drawPath(p, line, style = stroke)
        }
    }
}
