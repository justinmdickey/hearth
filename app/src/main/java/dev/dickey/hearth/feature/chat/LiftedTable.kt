package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.dickey.hearth.reply.*
import dev.dickey.hearth.ui.theme.*
import kotlinx.serialization.json.JsonObject

private fun said(spans: List<Span>?) = spans.orEmpty().joinToString("") { it.text }

/** The widths of [LiftedTable]'s columns in dp, measured in the letters they are drawn in, or null: a word would be broken, or a cell is a paragraph. */
@Composable
internal fun rememberLift(t: MdBlock.Table, marks: List<List<JsonObject?>>?, width: Dp): Lift? {
    val tm = rememberTextMeasurer(); val d = LocalDensity.current
    return remember(t, marks, width, d) {
        fun wide(s: String, style: TextStyle) = if (s.isEmpty()) 0.0 else with(d) { tm.measure(s, style, maxLines = 1, softWrap = false).size.width.toDp().value.toDouble() }
        // A line breaks at a space, not at a hyphen or behind a dash in a number. Beside a bar the words stay one line.
        fun word(s: String) = s.split(' ').maxByOrNull { it.length }.orEmpty()
        fun word(r: Int, i: Int) = said(t.rows[r].getOrNull(i)).let { if (marks?.getOrNull(r)?.getOrNull(i)?.get("bar") != null) it else word(it) }
        val cols = t.header.indices.drop(1)
        fun mark(r: Int, i: Int) = UiPieces.markRoom(marks?.getOrNull(r)?.getOrNull(i)).toDouble()
        fun least(beside: Boolean) = cols.map { i ->
            maxOf(wide(word(said(t.header[i]).uppercase()), HearthType.captionHeading), t.rows.indices.maxOfOrNull { r -> wide(word(r, i), HearthType.body).let { if (beside) it + mark(r, i) else maxOf(it, mark(r, i)) } } ?: 0.0) + EDGE
        }
        val whole = cols.map { i -> t.rows.indices.maxOfOrNull { r -> wide(said(t.rows[r].getOrNull(i)), HearthType.body) } ?: 0.0 }
        fun fit(beside: Boolean) = UiPieces.tableLift(least(beside), whole, width.value.toDouble())?.let { Lift(it, beside) }
        fit(true) ?: if (marks == null) null else fit(false)
    }
}
/** The widths of the columns of a [LiftedTable], and whether a mark has room beside the words of its cell or stands under them. */
internal class Lift(val widths: List<Double>, val beside: Boolean)
/** The room at both sides of a cell, and one for what rounding takes. */
private const val EDGE = 13.0

/**
 * A table whose columns have no room beside each other on a phone. The first cell of a row is a line of its own, and the
 * others stand under it in columns that share the whole width: what is compared stands side by side, under its heading,
 * and nothing is out of sight. (The first cell in a column of its own leaves the third thing outside the screen.)
 */
@Composable
internal fun LiftedTable(t: MdBlock.Table, marks: List<List<JsonObject?>>?, order: TableOrder, lift: Lift) {
    val c = Hearth.colors; val still = LocalStill.current
    // Without a heading of its own the first column holds what is compared by, and the headings are the things; with one it holds the things.
    val things = said(t.header[0]).isNotBlank(); val cols = t.header.indices.drop(1)
    val label = if (things) HearthType.body.copy(fontWeight = FontWeight.SemiBold) else HearthType.caption
    fun RowScope.cell(i: Int): Modifier = Modifier.weight(lift.widths[i - 1].toFloat()).padding(start = 8.dp, end = 4.dp)
    fun Modifier.sorts(i: Int) = if (still) this else clickable(onClickLabel = "Sort by " + said(t.header[i]).ifBlank { "column ${i + 1}" }) { order.sort(i) }
    @Composable fun Heading(i: Int) = T(said(t.header[i]).uppercase() + order.mark(i), HearthType.captionHeading, if (order.col == i) c.accentText else if (things) c.textMuted else c.text)
    @Composable fun Words(r: Int, i: Int, style: TextStyle, color: Color, modifier: Modifier = Modifier) = LinkText(spansToAnnotated(t.rows[r].getOrNull(i).orEmpty(), c), style, color, modifier)
    @Composable fun Cell(r: Int, i: Int, modifier: Modifier) {
        val m = marks?.getOrNull(r)?.getOrNull(i); val mark = m?.takeIf { it.hasMark() }; val empty = said(t.rows[r].getOrNull(i)).isEmpty()
        val sign = @Composable { if (mark != null) Box(Modifier.heightIn(min = scaled(20)), contentAlignment = Alignment.CenterStart) { MarkView(mark) } }
        val words = @Composable {
            // A tone without a mark of its own is the color of the words; nothing is a quiet dash.
            if (!empty) Words(r, i, HearthType.body, if (m == null || mark != null) c.text else toneColor(UiPieces.str(m["tone"]), c))
            else if (mark == null) T("–", HearthType.body, c.textMuted)
        }
        // Under the words the mark leaves the first lines of a row on one height.
        if (lift.beside) Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) { sign(); words() } else Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) { words(); sign() }
    }
    Column(Modifier.fillMaxWidth()) {
        // The names of the rows are only worth a heading where there are enough of them to sort.
        if (things && !still && t.rows.size > SORT_FROM) Box(Modifier.sorts(0).heightIn(min = 40.dp).padding(start = 8.dp, end = 8.dp, top = 12.dp)) { Heading(0) }
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            cols.forEach { i -> Box(Modifier.sorts(i).then(cell(i)).fillMaxHeight().heightIn(min = 40.dp).padding(vertical = 8.dp), contentAlignment = Alignment.BottomStart) { Heading(i) } }
        }
        order.rows.forEach { r ->
            HorizontalDivider(color = c.hairline)
            Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Marked(marks?.getOrNull(r)?.getOrNull(0), Modifier.fillMaxWidth().padding(horizontal = 8.dp), fill = false) { mod -> Words(r, 0, label, if (things) c.text else c.textSecondary, mod) }
                Row(Modifier.fillMaxWidth()) { cols.forEach { i -> Cell(r, i, cell(i)) } }
            }
        }
    }
}
