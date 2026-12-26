package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.dickey.hearth.reply.LocalMsg
import dev.dickey.hearth.reply.LocalReplyEnv
import dev.dickey.hearth.ui.components.HIcon
import dev.dickey.hearth.ui.components.HIcons
import dev.dickey.hearth.ui.components.PillButton
import dev.dickey.hearth.ui.components.TextAction
import dev.dickey.hearth.ui.components.groupPart
import dev.dickey.hearth.ui.theme.Hearth
import dev.dickey.hearth.ui.theme.HearthType
import kotlinx.serialization.json.JsonObject

/**
 * A list, label and value lines or a table that the person puts in order or changes, and sends back with one tap ([UiSheet] has the
 * rules). What was changed is kept until it is sent; after that it shows what was sent, read from the person's own message.
 */
@Composable
internal fun SheetPart(n: UiNode, sheet: UiSheet, id: String) {
    val c = Hearth.colors; val env = LocalReplyEnv.current; val msg = LocalMsg.current
    val sent = UiAnswers.find(env.userAfter(msg.key), id)?.let(sheet::read)
    var kept by remember(id, sheet) { mutableStateOf(sheet.restore(env.blocks.get("sheet:$id")) ?: sheet.start()) }
    var undo by remember(id, sheet) { mutableStateOf<Pair<String, List<SheetRow>>?>(null) }
    // Typed under the list and not added yet.
    var line by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val now = sent ?: kept
    // All of it stands there while the answer is still being written: nothing moves when it is done.
    val mine = sent == null && !env.readOnly; val on = mine && !msg.streaming
    fun put(next: List<SheetRow>, back: Pair<String, List<SheetRow>>? = null) {
        if (!on) return
        kept = next; undo = back; env.blocks.put("sheet:$id", if (sheet.changed(next)) sheet.write(next) else null)
    }
    Column(Modifier.fillMaxWidth().groupPart(first = true, last = true)) {
        if (sheet.title.isNotBlank()) T(sheet.title, HearthType.title, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp))
        if (sheet.kind == "list") SheetList(n, sheet, now, { sent ?: kept }, mine, on, line, { line = it }, ::put) else SheetGrid(sheet, now, on) { put(it) }
        undo?.takeIf { on }?.let { (what, before) ->
            HorizontalDivider(color = c.hairline)
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) { T("Removed $what", HearthType.body, c.textSecondary, Modifier.weight(1f), maxLines = 1); TextAction("Undo", { put(before) }) }
        }
        HorizontalDivider(color = c.hairline)
        // The room under the lines is the same before and after it was sent.
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, if (sent != null) Alignment.Start else Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            if (sent != null) T("Sent", HearthType.caption, c.textMuted)
            else {
                val changed = sheet.changed(now)
                if (changed) PillButton("Reset", { focus.clearFocus(); put(sheet.start()) }, enabled = on, quiet = true)
                // An order that is right as it is can be sent too; without a change there are no changes to send.
                if (sheet.edit.isEmpty()) PillButton("Send order", { env.send(sheet.answer(id, now)) }, enabled = on)
                // A line that was typed goes along, also when "Add" was not tapped.
                else PillButton("Send changes", { val all = sheet.add(now, line); if (all != now) put(all); line = ""; env.send(sheet.answer(id, all)) }, enabled = on && (changed || line.isNotBlank()))
            }
        }
    }
}

// ---------- a list ----------

/** What tells one line from the others wherever it stands: the line it was, or for one that was added its place among those. */
private fun lineKey(now: List<SheetRow>, at: Int): Int? = now.getOrNull(at)?.let { r -> if (r.from >= 0) r.from else -1 - now.take(at).count { it.from < 0 } }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SheetList(n: UiNode, sheet: UiSheet, now: List<SheetRow>, read: () -> List<SheetRow>, mine: Boolean, on: Boolean, line: String, onLine: (String) -> Unit, put: (List<SheetRow>, Pair<String, List<SheetRow>>?) -> Unit) {
    val c = Hearth.colors; val live = LocalUiLive.current
    var open by remember(sheet) { mutableIntStateOf(-1) }
    var held by remember(sheet) { mutableIntStateOf(-1) }        // the line that is being dragged, and how far from its place it is
    var off by remember(sheet) { mutableFloatStateOf(0f) }
    val tall = remember(sheet) { HashMap<Int, Int>() }
    // Read at the moment something happens: two steps of a drag may come before the lines are drawn again.
    val rows by rememberUpdatedState(read); val change by rememberUpdatedState(put)
    fun move(from: Int, to: Int) { val all = rows(); if (to !in all.indices) return; change(sheet.move(all, from, to), null); if (open == from) open = to }
    fun drop(at: Int) { val before = rows(); val gone = before[at].cells.first(); open = -1; change(sheet.drop(before, at), gone to before) }
    /** A line that was pulled over more than half of its neighbor takes that one's place. */
    fun pull(by: Float) {
        off += by
        while (held >= 0) {
            val next = tall[lineKey(rows(), held + 1)]; val before = tall[lineKey(rows(), held - 1)]
            if (next != null && off > next / 2f) { off -= next; move(held, held + 1); held++ }
            else if (before != null && off < -before / 2f) { off += before; move(held, held - 1); held-- }
            else break
        }
    }
    now.forEachIndexed { i, r ->
        val item = n.arr("items")?.getOrNull(r.from) as? JsonObject
        val name = lineKey(now, i) ?: 0
        key(name) {
            val at by rememberUpdatedState(i); val text = r.cells.first(); val drags = held == i
            val changed = r.from < 0 || text != sheet.rows[r.from].first()
            Column(
                Modifier.fillMaxWidth().zIndex(if (drags) 1f else 0f).graphicsLayer { translationY = if (drags) off else 0f }.onSizeChanged { tall[name] = it.height }
                    .then(if (drags) Modifier.background(c.raised) else Modifier),
            ) {
                if (i > 0 && !drags) HorizontalDivider(color = c.hairline)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).then(if (!on) Modifier else Modifier.semantics {
                        customActions = listOfNotNull(
                            CustomAccessibilityAction("Move up") { move(i, i - 1); true }.takeIf { sheet.arrange && i > 0 },
                            CustomAccessibilityAction("Move down") { move(i, i + 1); true }.takeIf { sheet.arrange && i < now.lastIndex },
                            CustomAccessibilityAction("Remove") { drop(i); true }.takeIf { sheet.grows && now.size > 1 },
                        )
                    }.clickable(onClickLabel = if (open == i) "Close" else if (sheet.grows) "Edit" else "Move") { open = if (open == i) -1 else i }).padding(start = 16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    T(if (sheet.arrange) "${i + 1}." else "•", HearthType.rowTitle, c.textSecondary, Modifier.widthIn(min = with(LocalDensity.current) { 22.dp * fontScale }))
                    Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                        // An open line is typed over right where it stands.
                        if (open == i && on && sheet.grows) SheetField(text, sheet.rows.getOrNull(r.from)?.first() ?: text, "Line ${i + 1}", Modifier.fillMaxWidth(), lines = 4) { change(sheet.set(rows(), at, 0, it), null) }
                        else UiWords(text, HearthType.rowTitle, if (changed && sheet.grows) c.accentText else c.text)
                        item?.let { UiPieces.str(it["detail"]) }?.let { UiWords(live.fill(it), HearthType.body, c.textSecondary) }
                    }
                    if (item != null && item.hasMark()) MarkView(item)
                    if (sheet.grows && mine && !(on && open == i)) HIcon(HIcons.Edit, null, c.textMuted, 18.dp)
                    if (sheet.arrange && mine) Box(Modifier.size(48.dp).pointerInput(sheet, on) {
                        if (on) detectVerticalDragGestures({ held = at; off = 0f; open = -1 }, { held = -1; off = 0f }, { held = -1; off = 0f }) { e, by -> e.consume(); pull(by) }
                    }, contentAlignment = Alignment.Center) { HIcon(HIcons.Grip, "Drag to move", c.textSecondary, 20.dp) }
                    else Box(Modifier.width(8.dp))
                }
                if (open == i && on) Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (sheet.arrange) { PillButton("Move up", { move(i, i - 1) }, enabled = i > 0, quiet = true); PillButton("Move down", { move(i, i + 1) }, enabled = i < now.lastIndex, quiet = true) }
                        if (sheet.grows) PillButton("Remove", { drop(i) }, enabled = now.size > 1, quiet = true)
                    }
                }
            }
        }
    }
    if (sheet.grows && mine && now.size < UiSheet.MOST) {
        HorizontalDivider(color = c.hairline)
        fun add() { if (line.isNotBlank()) { change(sheet.add(rows(), line), null); onLine("") } }
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(10.dp)).background(c.raised).border(1.dp, c.track, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.CenterStart) {
                if (line.isEmpty()) T("Add a line", HearthType.rowTitle, c.textMuted, maxLines = 1)
                BasicTextField(line, onLine, enabled = on, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Add a line" }, singleLine = true, textStyle = HearthType.rowTitle.copy(color = c.text), cursorBrush = SolidColor(c.accentText),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { add() }))
            }
            TextAction("Add", ::add, enabled = on && line.isNotBlank())
        }
    }
}

// ---------- a table, or labels with values ----------

@Composable
private fun SheetGrid(sheet: UiSheet, now: List<SheetRow>, on: Boolean, put: (List<SheetRow>) -> Unit) {
    val c = Hearth.colors; val scale = LocalDensity.current.fontScale
    val cols = sheet.heads.indices.toList(); val sum = sheet.totalNow(now); val named = sheet.heads.any { it.isNotBlank() }
    val right = remember(sheet) { TableLogic.rights(sheet.rows, cols.size) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // As wide as what was proposed needs, with room to type a longer one: no column moves while a value is typed.
        val wide: List<Dp> = remember(sheet, scale) { cols.map { i -> val most = (sheet.rows + listOfNotNull(sheet.total)).maxOf { it[i].length }; maxOf(sheet.heads[i].length * 8.5f * scale + 4f, if (i in sheet.edit) maxOf(80f, (most + 1) * 8.5f * scale + 26f) else most * 8.5f * scale + 6f).dp } }
        val label = wide[0].coerceAtMost(if (cols.size == 2) 140.dp else 88.dp)
        val grid = label + wide.drop(1).fold(0.dp) { a, b -> a + b + 8.dp } <= maxWidth - 32.dp
        @Composable fun cell(r: SheetRow, at: Int, i: Int, m: Modifier, total: Boolean = false) {
            val text = r.cells[i]; val align = if (right[i] && grid) TextAlign.End else TextAlign.Start
            if (total || i !in sheet.edit) { T(text.ifEmpty { "–" }, HearthType.rowTitle.copy(fontWeight = if (total) FontWeight.SemiBold else FontWeight.Normal), if (total) c.text else c.textSecondary, m.padding(start = if (grid) 0.dp else 11.dp, end = if (grid && i in sheet.edit) 11.dp else 0.dp), align = align); return }
            val was = sheet.rows[r.from][i]
            SheetField(text, was, listOf(r.cells.first(), sheet.heads[i]).filter { it.isNotBlank() }.joinToString(", "), m, align, on, number = TableLogic.amount(was) != null) { put(sheet.set(now, at, i, it)) }
        }
        Column(Modifier.fillMaxWidth()) {
            if (grid && named) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                cols.forEach { i -> T(sheet.heads[i].uppercase(), HearthType.captionHeading, c.textMuted, if (i == 0) Modifier.weight(1f) else Modifier.width(wide[i]).padding(end = if (i in sheet.edit) 11.dp else 0.dp), maxLines = 1, align = if (right[i]) TextAlign.End else null) }
            }
            (now + listOfNotNull(sum?.let { SheetRow(-1, it) })).forEachIndexed { at, r ->
                val total = r.from < 0
                if (at > 0 || grid && named) HorizontalDivider(color = if (total) c.track else c.hairline)
                val bold = HearthType.rowTitle.copy(fontWeight = if (total || !grid && named) FontWeight.SemiBold else FontWeight.Normal)
                if (grid) Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    cols.forEach { i -> if (i == 0) T(r.cells[0], bold, c.text, Modifier.weight(1f)) else cell(r, at, i, Modifier.width(wide[i]), total) }
                } else Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    T(r.cells[0], bold, c.text)
                    cols.drop(1).forEach { i ->
                        if (total && r.cells[i].isBlank()) return@forEach
                        if (sheet.heads[i].isBlank()) cell(r, at, i, Modifier.fillMaxWidth(), total)
                        else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { T(sheet.heads[i], HearthType.body, c.textSecondary, Modifier.weight(0.4f)); cell(r, at, i, Modifier.weight(0.6f), total) }
                    }
                }
            }
        }
    }
}

// ---------- a value to type over ----------

/**
 * A value in a field. Every letter counts at once, so a tap on Send never misses the last one; how it is written ("950" over "$900" is
 * "$950") shows when the field is left. Emptied, it is [was] again.
 */
@Composable
private fun SheetField(value: String, was: String, label: String, modifier: Modifier, align: TextAlign = TextAlign.Start, enabled: Boolean = true, number: Boolean = false, lines: Int = 1, onChange: (String) -> Unit) {
    val c = Hearth.colors; val focus = LocalFocusManager.current
    var field by remember { mutableStateOf(TextFieldValue(value)) }
    var inside by remember { mutableStateOf(false) }
    if (!inside && field.text != value) field = TextFieldValue(value)
    LaunchedEffect(inside) { if (inside) { androidx.compose.runtime.withFrameNanos { }; field = field.copy(selection = TextRange(0, field.text.length)) } }
    val shape = RoundedCornerShape(10.dp)
    val style: TextStyle = HearthType.rowTitle.copy(color = if (value != was) c.accentText else if (enabled) c.text else c.textSecondary, textAlign = align)
    // Sent, it is no field any more: the frame goes and the words stay where they are.
    Box(
        modifier.heightIn(min = 44.dp).then(if (enabled) Modifier.clip(shape).background(c.raised).border(1.dp, if (inside) c.accentText else c.track, shape) else Modifier).padding(horizontal = 11.dp, vertical = 8.dp),
        contentAlignment = if (align == TextAlign.End) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        if (!enabled) FindText(value, style = style, modifier = Modifier.fillMaxWidth())
        else BasicTextField(
            field, { f -> if (f.text != field.text) onChange(f.text.ifBlank { was }); field = f }, Modifier.fillMaxWidth().onFocusChanged { inside = it.isFocused }.semantics { contentDescription = label },
            singleLine = lines == 1, maxLines = lines, textStyle = style, cursorBrush = SolidColor(c.accentText),
            keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Decimal else KeyboardType.Text, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        )
    }
}
