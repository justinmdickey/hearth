package dev.dickey.hearth.feature.chat

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** The scale of a chart with lines or columns, and the chart in words. Pure; the desktop's is in `rich_chart.rs`, with the same numbers. */
object ChartAxis {
    /** Round numbers from at or under [lo] to at or over [hi], about [want] steps apart. */
    fun ticks(lo: Double, hi: Double, want: Double = 4.0): List<Double> {
        val raw = (hi - lo).coerceAtLeast(java.lang.Double.MIN_NORMAL) / want
        val ten = 10.0.pow(floor(log10(raw)))
        val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0).map { it * ten }.firstOrNull { it >= raw * 0.999 } ?: raw
        val first = floor(lo / step + 1e-9); val last = ceil(hi / step - 1e-9)
        if (!step.isFinite() || step <= 0 || !(last - first <= 20)) return listOf(lo, hi)
        // Written with the digits the step has: no tail of 0.1 + 0.2.
        return (0..(last - first).toInt()).map { floor(abs((first + it) * step) * 1e9 + 0.5) / 1e9 * (if (first + it < 0) -1 else 1) }
    }

    /** The scale of [b]: 0, every value and the reference are on it. */
    fun of(b: MdBlock.Chart): List<Double> {
        val all = b.series.flatMap { it.values }.filter { !it.isNaN() } + listOfNotNull(b.ref?.value) + 0.0
        val lo = all.min(); val hi = all.max()
        return ticks(lo, if (hi <= lo) lo + 1 else hi)
    }

    /** What stands at each of the [ticks]. */
    fun labels(b: MdBlock.Chart, ticks: List<Double> = of(b)): List<String> { val unit = UiPieces.axisUnit(b.unit).first; return ticks.map { chartValue(it, unit) } }

    /** Every how many labels one is written, so that they do not touch: [widest] is the widest of them, [apart] how far one is from the next. */
    fun every(widest: Double, apart: Double): Int = if (apart <= 0) 1 else ceil((widest + 10) / apart).toInt().coerceAtLeast(1)

    /** Which of the points of one line get a dot: all when there are few; of many only one between two gaps, which has no line to it. */
    fun dot(values: List<Double>, i: Int): Boolean = values.size <= 16 || values.getOrElse(i - 1) { Double.NaN }.isNaN() && values.getOrElse(i + 1) { Double.NaN }.isNaN()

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
