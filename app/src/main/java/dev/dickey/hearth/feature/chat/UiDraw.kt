package dev.dickey.hearth.feature.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlin.math.abs

/**
 * The geometry of a `draw` part and where its labels go, with no drawing in it (the desktop app has the same rules in
 * `rich_pieces.rs`, and both are tested against `docs/fixtures/ui-draw.json`).
 *
 * Labels are placed after the shapes, by rule, so that none lies on another and none is ever smaller than 11 on the screen:
 * 1. A label of a circle or a rect goes inside when it fits at 12, or at 11; otherwise under the shape, at 11.
 * 2. A label is pushed sideways to stay inside the drawing.
 * 3. A label that would lie on an earlier one moves down a line, up a line, down two, up two; the first free place wins.
 * 4. A label with no free place, or wider than the drawing, gets a number at its spot and is listed under the drawing
 *    with that number, so its words are never lost.
 */
object UiDraw {
    /** One shape with its numbers worked out (drawing units). [kind]: rect, circle, arc, line, path, label. */
    class Shape(
        val kind: String, val tone: String, val fill: Boolean,
        val x: Double = 0.0, val y: Double = 0.0, val w: Double = 0.0, val h: Double = 0.0, val r: Double = 0.0,
        val from: Double = 0.0, val to: Double = 0.0, val x2: Double = 0.0, val y2: Double = 0.0,
        val points: List<Pair<Double, Double>> = emptyList(), val arrow: Boolean = false, val closed: Boolean = false, val smooth: Boolean = false,
        /** How much of a rect or circle is filled, counted from [side]; null: not a share. */
        val share: Double? = null, val side: String = "bottom", val label: String? = null,
    )

    /** A label before it is placed, in screen units: where it wants to be, the room it has inside its shape and the line under the shape. */
    class Want(val x: Double, val y: Double, val text: String, val tone: String, val room: Double? = null, val under: Double? = null)
    class Placed(val x: Double, val y: Double, val text: String, val tone: String, val size: Int)
    class Labels(val placed: List<Placed>, val key: List<String>)

    private fun flag(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.booleanOrNull == true

    /** The shapes of a checked `draw` part with the block's values as they are now. A shape whose numbers no longer work out is left out. */
    fun shapes(p: JsonObject, vars: Map<String, Double>): List<Shape> {
        val out = ArrayList<Shape>()
        for (e in (p["shapes"] as? JsonArray).orEmpty()) {
            val o = e as? JsonObject ?: continue
            fun n(k: String): Double? = UiPieces.value(o[k], vars)
            val tone = UiPieces.str(o["tone"]) ?: "plain"; val fill = flag(o, "fill")
            val label = (UiPieces.str(o["label"]) ?: UiPieces.str(o["text"]))?.let { UiPieces.fill(it, vars) }
            val share = if ("share" in o) (n("share") ?: continue).coerceIn(0.0, 1.0) else null
            val side = UiPieces.str(o["side"]) ?: "bottom"
            when (UiPieces.str(o["shape"])) {
                "rect" -> out += Shape("rect", tone, fill, x = n("x") ?: continue, y = n("y") ?: continue, w = maxOf(0.0, n("w") ?: continue), h = maxOf(0.0, n("h") ?: continue), share = share, side = side, label = label)
                "circle" -> {
                    val x = n("x") ?: continue; val y = n("y") ?: continue; val r = maxOf(0.0, n("r") ?: continue)
                    if (share == null && "from" in o && "to" in o) out += Shape("arc", tone, fill, x = x, y = y, r = r, from = n("from") ?: continue, to = n("to") ?: continue, label = label)
                    else out += Shape("circle", tone, fill, x = x, y = y, r = r, share = share, side = side, label = label)
                }
                "line" -> out += Shape("line", tone, fill, x = n("x1") ?: continue, y = n("y1") ?: continue, x2 = n("x2") ?: continue, y2 = n("y2") ?: continue, arrow = flag(o, "arrow"), label = label)
                "path" -> {
                    val pts = (o["points"] as? JsonArray).orEmpty().map { pt -> val a = pt as? JsonArray ?: return@map null; (UiPieces.value(a.getOrNull(0), vars) ?: return@map null) to (UiPieces.value(a.getOrNull(1), vars) ?: return@map null) }
                    if (pts.size < 2 || pts.any { it == null }) continue
                    out += Shape("path", tone, fill, points = pts.filterNotNull(), closed = flag(o, "closed") || fill, smooth = flag(o, "smooth"), label = label)
                }
                "label" -> out += Shape("label", tone, false, x = n("x") ?: continue, y = n("y") ?: continue, label = label ?: continue)
            }
        }
        return out
    }

    /** The box a share is cut from, and the part of it that is filled: x, y, w, h. */
    fun shareBox(s: Shape): Pair<DoubleArray, DoubleArray> {
        val b = if (s.kind == "rect") doubleArrayOf(s.x, s.y, s.w, s.h) else doubleArrayOf(s.x - s.r, s.y - s.r, 2 * s.r, 2 * s.r)
        val f = s.share ?: 0.0
        val cut = when (s.side) {
            "left" -> doubleArrayOf(b[0], b[1], b[2] * f, b[3])
            "right" -> doubleArrayOf(b[0] + b[2] * (1 - f), b[1], b[2] * f, b[3])
            "top" -> doubleArrayOf(b[0], b[1], b[2], b[3] * f)
            else -> doubleArrayOf(b[0], b[1] + b[3] * (1 - f), b[2], b[3] * f)
        }
        return b to cut
    }

    /** The control points of a curve through [pts] (Catmull-Rom, tension 1/6): for each piece c1x, c1y, c2x, c2y, x, y. */
    fun curve(pts: List<Pair<Double, Double>>, closed: Boolean): List<DoubleArray> {
        val n = pts.size
        fun at(i: Int) = if (closed) pts[((i % n) + n) % n] else pts[i.coerceIn(0, n - 1)]
        return (0 until if (closed) n else n - 1).map { i ->
            val p0 = at(i - 1); val p1 = at(i); val p2 = at(i + 1); val p3 = at(i + 2)
            doubleArrayOf(p1.first + (p2.first - p0.first) / 6, p1.second + (p2.second - p0.second) / 6, p2.first - (p3.first - p1.first) / 6, p2.second - (p3.second - p1.second) / 6, p2.first, p2.second)
        }
    }

    /** What each shape's words ask for, in screen units ([s] screen units for one drawing unit). */
    fun wants(shapes: List<Shape>, s: Double, w: Double = 100.0, h: Double = 60.0): List<Want> {
        val own = owners(shapes, s, w, h)
        return shapes.mapIndexedNotNull { i, sh -> want(sh, s, own[i]?.let { shapes[it] }) }
    }

    private fun box(sh: Shape): DoubleArray = if (sh.kind == "rect") doubleArrayOf(sh.x, sh.y, sh.x + sh.w, sh.y + sh.h) else doubleArrayOf(sh.x - sh.r, sh.y - sh.r, sh.x + sh.r, sh.y + sh.r)

    private fun holds(o: Shape, x: Double, y: Double) = if (o.kind == "rect") x >= o.x && x <= o.x + o.w && y >= o.y && y <= o.y + o.h else kotlin.math.hypot(x - o.x, y - o.y) <= o.r

    /**
     * A free label that names a small shape near it is that shape's label, so it stays by it: for each label (by index) the
     * index of the shape. Small: too narrow to hold the words. Near: straight under, over or beside it (first), then the
     * nearest, within 0.4 of the drawing's shorter side, with no other outline between the two. Each shape once, and only one without a label of its own.
     */
    fun owners(shapes: List<Shape>, s: Double, w: Double, h: Double): Map<Int, Int> {
        val own = HashMap<Int, Int>(); val taken = HashSet<Int>()
        shapes.forEachIndexed { li, l ->
            val text = l.label ?: return@forEachIndexed
            if (l.kind != "label") return@forEachIndexed
            val tw = 0.56 * 11 * text.length
            var best: Triple<Double, Double, Int>? = null
            shapes.forEachIndexed { si, sh ->
                if (sh.kind !in setOf("rect", "circle", "arc") || sh.label != null || si in taken) return@forEachIndexed
                val b = box(sh)
                if ((b[2] - b[0]) * s >= tw) return@forEachIndexed
                val dx = maxOf(b[0] - l.x, 0.0, l.x - b[2]); val dy = maxOf(b[1] - l.y, 0.0, l.y - b[3])
                if (dx * s > tw / 2 && dy * s > 7) return@forEachIndexed
                val d = kotlin.math.hypot(dx, dy)
                if (d > 0.4 * minOf(w, h)) return@forEachIndexed
                // Words outside a shape do not name what lies inside it: no other outline between the two.
                val cx = (b[0] + b[2]) / 2; val cy = (b[1] + b[3]) / 2
                if (shapes.withIndex().any { (oi, o) -> oi != si && o.kind in setOf("rect", "circle") && holds(o, l.x, l.y) != holds(o, cx, cy) }) return@forEachIndexed
                val off = minOf(dx, dy); val now = best
                if (now == null || off < now.first || (off == now.first && d < now.second)) best = Triple(off, d, si)
            }
            best?.let { own[li] = it.third; taken += it.third }
        }
        return own
    }

    private fun want(sh: Shape, s: Double, owner: Shape?): Want? {
        val t = sh.label ?: return null
        if (owner != null) { val b = box(owner); return Want((b[0] + b[2]) / 2 * s, (b[1] + b[3]) / 2 * s, t, sh.tone, (b[2] - b[0]) * s - (if (owner.kind == "rect") 4 else 2), b[3] * s) }
        val inside = if (sh.fill) sh.tone else "plain"
        return when (sh.kind) {
            "rect" -> Want((sh.x + sh.w / 2) * s, (sh.y + sh.h / 2) * s, t, if (sh.share != null) "plain" else inside, sh.w * s - 4, (sh.y + sh.h) * s)
            "circle", "arc" -> Want(sh.x * s, sh.y * s, t, if (sh.share != null) "plain" else inside, sh.r * 2 * s - (if (sh.share != null) 4 else 2), (sh.y + sh.r) * s)
            "line" -> Want((sh.x + sh.x2) / 2 * s, (sh.y + sh.y2) / 2 * s - 8, t, sh.tone)
            "path" -> Want(sh.points.sumOf { it.first } / sh.points.size * s, sh.points.sumOf { it.second } / sh.points.size * s, t, inside)
            else -> Want(sh.x * s, sh.y * s, t, sh.tone)
        }
    }

    /**
     * Where every label goes on a drawing [w] by [h] screen units. [scale] is the text scale of the screen (1 = normal),
     * [width] how wide words are at a text size (12 or 11, before [scale]).
     */
    fun place(wants: List<Want>, w: Double, h: Double, scale: Double, width: (String, Int) -> Double): Labels {
        class Box(val x: Double, val y: Double, val w: Double)
        val put = ArrayList<Box>(); val out = ArrayList<Placed>(); val key = ArrayList<String>()
        val line = 14 * scale
        for (l in wants) {
            var size = 12; var y = l.y
            if (l.room != null && width(l.text, 12) > l.room) { size = 11; if (width(l.text, 11) > l.room && l.under != null) y = l.under + 9 * scale }
            // A label that left its shape stays right under it, or one line lower: further away nobody knows whose it is.
            val moved = y != l.y
            fun fit(text: String, y0: Double, steps: IntArray = intArrayOf(0, 1, -1, 2, -2)): Box? {
                val tw = width(text, size)
                if (tw > w) return null
                val x = l.x.coerceIn(tw / 2, w - tw / 2)
                fun hit(yy: Double) = yy - line / 2 < 0 || yy + line / 2 > h || put.any { b -> abs(b.x - x) < (b.w + tw) / 2 + 2 && abs(b.y - yy) < line * 0.9 }
                for (k in steps) { val yy = y0 + k * line; if (!hit(yy)) return Box(x, yy, tw) }
                return null
            }
            var text = l.text
            var at = if (moved) fit(text, y, intArrayOf(0, 1)) else fit(text, y)
            if (at == null) {
                key += "${key.size + 1} ${l.text}"; text = key.size.toString(); size = 11
                // Its number goes right over the shape, so a small shape stays to be seen.
                val over = if (moved && l.under != null) fit(text, 2 * l.y - l.under - 9 * scale, intArrayOf(0)) else null
                at = over ?: fit(text, l.y) ?: Box(l.x.coerceIn(minOf(4.0, w / 2), maxOf(w - 4.0, w / 2)), l.y.coerceIn(minOf(line / 2, h / 2), maxOf(h - line / 2, h / 2)), width(text, size))
            }
            put += at
            out += Placed(at.x, at.y, text, if (text == l.text) l.tone else "plain", size)
        }
        return Labels(out, key)
    }

    /** Empty bands above and below what is drawn are cut away when they are a tenth of the height or more, down to a margin of 8% of the width: the shapes moved up, and the height left. */
    fun crop(shapes: List<Shape>, w: Double, h: Double, avail: Double): Pair<List<Shape>, Double> {
        val m = 0.08 * w
        val own = owners(shapes, fit(w, h, avail)[0], w, h)
        val ys = shapes.flatMapIndexed { i, s ->
            when (if (i in own) "owned" else s.kind) {
                "owned" -> emptyList()   // it is written at its shape
                "rect" -> listOf(s.y, s.y + s.h)
                "circle", "arc" -> listOf(s.y - s.r, s.y + s.r)
                "line" -> listOf(s.y, s.y2)
                "path" -> s.points.map { it.second }
                else -> listOf(s.y - m / 2, s.y + m / 2)
            }
        }
        if (ys.isEmpty()) return shapes to h
        val up = maxOf(0.0, ys.min() - m)
        val left = maxOf(1.0, minOf(h - up, ys.max() - up + m))
        if (h - left < 0.1 * h) return shapes to h   // a sliver is not worth moving anything
        // A label that belongs to a shape stays with it, whatever is cut away.
        val at = shapes.mapIndexed { i, s -> own[i]?.let { shapes[it] }?.let { o -> if (o.kind == "rect") (o.x + o.w / 2) to (o.y + o.h / 2) else o.x to o.y } ?: (s.x to s.y) }
        return shapes.mapIndexed { i, s -> Shape(s.kind, s.tone, s.fill, at[i].first, at[i].second - up, s.w, s.h, s.r, s.from, s.to, s.x2, s.y2 - up, s.points.map { it.first to it.second - up }, s.arrow, s.closed, s.smooth, s.share, s.side, s.label) } to left
    }

    /** How large a drawing [w] by [h] is drawn in [avail] screen units of width: never taller than 1.25 times the width it has, so it leaves room on a phone. Scale, then width and height on the screen. */
    fun fit(w: Double, h: Double, avail: Double): DoubleArray {
        val s = minOf(avail / w, avail * 1.25 / h)
        return doubleArrayOf(s, w * s, h * s)
    }
}
