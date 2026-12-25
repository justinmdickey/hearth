package dev.dickey.hearth.feature.chat

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** The scale of a chart with lines or columns, and the chart in words. Pure; the desktop's is `rich_axis.rs`, and both are tested against `chart-axis.json`. */
object ChartAxis {
    /** A line whose smallest value is at least this part of its largest leaves zero out: from zero it would keep to the upper part of the plot. */
    private const val NEAR = 0.6
    /** What such a scale shows at least, as a part of the level: less is noise and must look like it. */
    private const val LEAST = 0.02
    /** A value closer to an end of such a scale than this part of a step gets one more step of room. */
    private const val EDGE = 0.1

    /** Round numbers from at or under [lo] to at or over [hi], about [want] steps apart, a step being at least [least]. */
    fun ticks(lo: Double, hi: Double, want: Double = 4.0, least: Double = 0.0): List<Double> {
        val raw = (hi - lo).coerceAtLeast(java.lang.Double.MIN_NORMAL) / want
        val ten = 10.0.pow(floor(log10(raw)))
        val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0).map { it * ten }.firstOrNull { it >= raw * 0.999 }.let { maxOf(it ?: raw, least) }
        val first = floor(lo / step + 1e-9); val last = ceil(hi / step - 1e-9)
        if (!step.isFinite() || step <= 0 || !(last - first <= 20)) return listOf(lo, hi)
        // Written with the digits the step has: no tail of 0.1 + 0.2.
        return (0..(last - first).toInt()).map { floor(abs((first + it) * step) * 1e9 + 0.5) / 1e9 * (if (first + it < 0) -1 else 1) }
    }

    /** The scale of [b]: every value and the reference are on it, and 0 unless it is a line chart far from it ([close]). */
    fun of(b: MdBlock.Chart): List<Double> {
        val said = b.series.flatMap { it.values }.filter { !it.isNaN() } + listOfNotNull(b.ref?.value)
        if (b.kind == ChartKind.Line && said.isNotEmpty()) {
            if (said.min() > 0) close(said, b.unit.trim().startsWith("%"))?.let { return it }
            else if (said.max() < 0) close(said.map { -it }, false)?.let { up -> return up.asReversed().map { -it } }
        }
        val lo = minOf(0.0, said.minOrNull() ?: 0.0); val hi = maxOf(0.0, said.maxOrNull() ?: 0.0)
        return ticks(lo, if (hi <= lo) lo + 1 else hi)
    }

    /** A scale without zero for values over zero that lie close together, or null. [share]: percentages, which do not pass 100 when no value does. */
    private fun close(all: List<Double>, share: Boolean): List<Double>? {
        val lo = all.min(); val hi = all.max(); if (lo < hi * NEAR) return null
        val more = maxOf(0.0, hi * LEAST - (hi - lo)) / 2; val full = share && hi <= 100
        val over = if (full) maxOf(0.0, hi + more - 100) else 0.0
        // Between whole numbers there is nothing to read.
        val t = ticks(lo - more - over, hi + more - over, least = if (all.all { it == floor(it) }) 1.0 else 0.0)
        val step = t[1] - t[0]
        val under = if (lo - t.first() < step * EDGE) listOf(t.first() - step) else emptyList()
        val above = if (t.last() - hi < step * EDGE && !(full && t.last() + step > 100)) listOf(t.last() + step) else emptyList()
        return (under + t + above).map { floor(it * 1e9 + 0.5) / 1e9 }
    }

    /** What stands at each of the [ticks]: all with as many decimals as the one that needs the most. */
    fun labels(b: MdBlock.Chart, ticks: List<Double> = of(b)): List<String> {
        val unit = UiPieces.axisUnit(b.unit).first; val near = (ticks.last() - ticks.first()) * 1e-6
        val digits = (0..8).firstOrNull { d -> val ten = 10.0.pow(d); ticks.all { abs(floor(it * ten + 0.5) / ten - it) <= near } } ?: 9
        return ticks.map { chartText("%,.${digits}f".format(java.util.Locale.US, it), unit) }
    }

    /** Every how many labels one is written, so that they do not touch: [widest] is the widest of them, [apart] how far one is from the next. */
    fun every(widest: Double, apart: Double): Int = if (apart <= 0) 1 else ceil((widest + 10) / apart).toInt().coerceAtLeast(1)

    /** Which of the points of one line get a dot: all when there are few; of many only one between two gaps, which has no line to it. */
    fun dot(values: List<Double>, i: Int): Boolean = values.size <= 16 || values.getOrElse(i - 1) { Double.NaN }.isNaN() && values.getOrElse(i + 1) { Double.NaN }.isNaN()

    /**
     * The series that are hidden after a tap on number [i] of [n] in the legend. The last one that is shown cannot be hidden: a tap on it
     * brings them all back, so there is always something to see and always a way back.
     */
    fun hide(hidden: Set<Int>, i: Int, n: Int): Set<Int> = (if (i in hidden) hidden - i else hidden + i).let { if (it.size >= n) emptySet() else it }

    /** The values of one label: "30 · 20 · 50%". */
    fun values(b: MdBlock.Chart, r: Int): String {
        if (b.series.size == 1) return chartValue(b.series[0].values[r], b.unit)
        val bare = b.series.map { chartValue(it.values[r], "") }
        return UiPieces.moneyValues(bare, b.unit) ?: (bare.joinToString(" · ") + if (b.unit.isEmpty()) "" else chartValue(0.0, b.unit).removePrefix("0"))
    }

    /** All of a chart in words, for a screen reader. */
    fun spoken(b: MdBlock.Chart): String = buildList {
        add(if (b.kind == ChartKind.Bar) "Bar chart" else "Line chart")
        if (b.series.size > 1) add(b.series.joinToString(", ") { it.name })
        b.labels.forEachIndexed { r, l -> add("$l ${values(b, r)}") }
        b.ref?.let { add((it.label.ifEmpty { "Reference" }) + " " + chartValue(it.value, b.unit)) }
    }.joinToString(". ")
}
