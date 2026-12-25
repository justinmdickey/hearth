package dev.dickey.hearth.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color

/** How one label/value row is laid out at a given width. Pure, so it can be tested without drawing. */
object KvLayout {
    enum class Mode { Inline, Beside, Stacked }
    data class Plan(val mode: Mode, val labelW: Int, val valueW: Int)

    /**
     * [labelMin] is the label's longest word, [labelMax] its full width on one line, [valueMax] the value on one line.
     * Rule: both fit on one line, value right-aligned (Inline); a short value (at most half of the row) stays there and a long
     * label wraps beside it, so that the figures of a list stand under each other. Else the label keeps at least its longest word and at most
     * 40% of the row, the value wraps beside it (Beside); if the value would get less than 35% of the row, the row stacks.
     */
    fun plan(width: Int, gap: Int, labelMin: Int, labelMax: Int, valueMax: Int, valueMin: Int): Plan {
        if (labelMax + gap + valueMax <= width) return Plan(Mode.Inline, labelMax, valueMax)
        if (valueMax <= width / 2 && width - gap - valueMax >= labelMin) return Plan(Mode.Inline, width - gap - valueMax, valueMax)
        val labelW = labelMax.coerceAtMost((width * 0.4f).toInt()).coerceAtLeast(labelMin).coerceAtMost(width)
        val valueW = width - gap - labelW
        val need = maxOf(valueMin, (width * 0.35f).toInt())
        return if (valueW >= need) Plan(Mode.Beside, labelW, valueW) else Plan(Mode.Stacked, width, width)
    }
}

/** A label with a value. Never breaks a label mid-word: the value wraps (left-aligned), or the row stacks. Right-aligned when it fits on one line. */
@Composable
fun KvRow(label: String, value: String, labelStyle: TextStyle, valueStyle: TextStyle, labelColor: Color, valueColor: Color = Color.Unspecified, modifier: Modifier = Modifier) {
    val v = if (valueColor == Color.Unspecified) dev.dickey.hearth.ui.theme.Hearth.colors.text else valueColor
    Layout(
        content = { T(label, labelStyle, labelColor); T(value, valueStyle, v, align = TextAlign.Start) },
        modifier = modifier.fillMaxWidth(),
    ) { ms, c ->
        val (lm, vm) = ms
        val w = c.maxWidth; val gap = 12.dp.roundToPx()
        val p = KvLayout.plan(w, gap, lm.minIntrinsicWidth(Int.MAX_VALUE), lm.maxIntrinsicWidth(Int.MAX_VALUE), vm.maxIntrinsicWidth(Int.MAX_VALUE), vm.minIntrinsicWidth(Int.MAX_VALUE))
        when (p.mode) {
            KvLayout.Mode.Inline -> {
                val l = lm.measure(Constraints(maxWidth = p.labelW)); val r = vm.measure(Constraints(maxWidth = p.valueW))
                val h = maxOf(l.height, r.height)
                layout(w, h) { l.placeRelative(0, 0); r.placeRelative(w - r.width, 0) }
            }
            KvLayout.Mode.Beside -> {
                val l = lm.measure(Constraints(maxWidth = p.labelW)); val r = vm.measure(Constraints(maxWidth = p.valueW))
                val h = maxOf(l.height, r.height)
                layout(w, h) { l.placeRelative(0, 0); r.placeRelative(w - p.valueW, 0) }
            }
            KvLayout.Mode.Stacked -> {
                val l = lm.measure(Constraints(maxWidth = w)); val r = vm.measure(Constraints(maxWidth = w))
                layout(w, l.height + r.height) { l.placeRelative(0, 0); r.placeRelative(0, l.height) }
            }
        }
    }
}
