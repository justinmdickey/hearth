package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.Blocks18
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.Ui18
import dev.dickey.hearth.feature.chat.UiBlock
import dev.dickey.hearth.feature.chat.UiDraw
import dev.dickey.hearth.feature.chat.UiPieces
import dev.dickey.hearth.feature.chat.UiTrim
import dev.dickey.hearth.feature.chat.chartValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The newer parts of the `ui` block (issue #38): values and the words that follow them, drawings, tables, timers. Invented data only. */
class UiPiecesTest {
    private val replies = listOf("workout", "budget", "garden", "tip", "vacuums", "running", "planets", "heatpump", "controls", "fits", "moments", "asked")
    private fun reply(name: String) = javaClass.classLoader!!.getResource("fixtures/ui-pieces/$name.md")!!.readText()
    private fun ui(md: String): UiBlock = Markdown.parse(md).filterIsInstance<UiBlock>().single()
    private fun doc(name: String) = Json.parseToJsonElement((File("../docs/fixtures/$name").takeIf { it.exists() } ?: File("docs/fixtures/$name")).readText()).jsonObject
    private fun part(json: String) = Ui18.parse("", json)

    @Test fun `every example reply is read whole`() {
        for (r in replies) { val b = ui(reply(r)); assertFalse("$r lost a part", b.partial) }
    }

    @Test fun `this app says in hello that it reads the newer parts`() {
        assertEquals("ui2", UiTrim.FEATURE); assertEquals(2, UiTrim.VERSION)
    }

    @Test fun `words follow the values they are worked out from`() {
        val rate = mapOf("rate" to 18.0)
        assertEquals(15.55, UiPieces.calc("round(86.40 * rate / 100, 2)", rate)!!, 1e-9)
        assertEquals("Each pays 33.98", UiPieces.fill("Each pays {round(86.40 * (1 + rate / 100) / 3, 2)}", rate))
        assertEquals("34.56", UiPieces.fill("{round(86.40 * (1 + rate / 100) / 3, 2)}", mapOf("rate" to 20.0)))
        assertEquals("1,234.5", UiPieces.number(1234.5)); assertEquals("3", UiPieces.number(3.0)); assertEquals("-0.13", UiPieces.number(-0.125))
        // What cannot be worked out is a dash, never a 0, a blank or the formula itself.
        assertEquals("\u2014 left", UiPieces.fill("{rate / nothing} left", rate))
        // A figure never shows its formula: worked out without any set value, or a dash.
        assertEquals("{sum_all / 7}", UiPieces.fill("{sum_all / 7}", emptyMap())); assertEquals("\u2014", UiPieces.figure("{sum_all / 7}", emptyMap()))
        assertEquals("37", UiPieces.figure("{round(22 / 60 * 100, 0)}", emptyMap())); assertEquals("about 5", UiPieces.figure("about 5", emptyMap()))
        // Steps written as JSON are the same steps.
        val st = Blocks18.steps("", """{"type":"steps","title":"Jump start","items":[{"text":"Park close","detail":"Engines off."},"Clamp red"]}""")
        assertEquals("Jump start" to listOf("Park close" to "Engines off.", "Clamp red" to null), st?.title to st?.steps)
        assertNull(Blocks18.steps("", """{"type":"steps","items":[{"text":"Only one"}]}""")); assertNull(Blocks18.steps("", "{not json"))
        assertEquals("\u2014", UiPieces.fill("{1 / 0}", rate))
        // A block without values leaves braces alone: they are only words there.
        assertEquals("{rate}", UiPieces.fill("{rate}", emptyMap()))
    }

    @Test fun `a small line and its words`() {
        assertEquals("50 to 0.25, lowest 0.25, highest 63", UiPieces.sparkWords(listOf(50.0, null, 48.0, 63.0, 0.25)))
        assertEquals(listOf(listOf(0f to 1f, 0.25f to 0f), listOf(0.75f to 0.5f)), UiPieces.sparkRuns(listOf(1.0, 3.0, null, 2.0, null)))
        assertEquals(listOf(listOf(0f to 0.5f, 1f to 0.5f)), UiPieces.sparkRuns(listOf(4.0, 4.0)))
    }

    @Test fun `a value the person sets moves everything named after it`() {
        val root = ui(reply("controls")).root.p
        val first = UiPieces.vars(root)
        assertEquals(10.0, first.getValue("km"), 0.0); assertEquals(6.0, first.getValue("pace"), 0.0); assertEquals(0.0, first.getValue("hills"), 0.0); assertEquals(60.0, first.getValue("mins"), 0.0)
        val set = UiPieces.vars(root, mapOf("km" to 20.0, "hills" to 1.0))
        assertEquals(132.0, set.getValue("mins"), 0.0)
        assertEquals("1 L", UiPieces.fill("{round(mins / 20 * 0.15, 1)} L", set))
    }

    @Test fun `the parts of a pile add up to its length, bars side by side do not`() {
        val series = listOf(listOf(40.0, 120.0, Double.NaN), listOf(60.0, -90.0, 30.0))
        assertEquals(210.0, UiPieces.barsMost(series, piled = true), 0.0)
        assertEquals(120.0, UiPieces.barsMost(series, piled = false), 0.0)
        assertEquals(0.0, UiPieces.barsMost(listOf(listOf(Double.NaN)), piled = true), 0.0)
    }

    @Test fun `a part that breaks a rule is its words and the rest stays`() {
        // A slider nothing follows, a pick with one option, a timer of no length: each is words, none is an empty frame.
        val b = part("""{"type":"stack","children":[{"type":"text","text":"Before"},{"type":"slider","name":"a","label":"Amount","min":1,"max":5},{"type":"pick","name":"p","label":"Plan","options":["Only one"]},{"type":"timer","seconds":0,"label":"Tea"},{"type":"toggle","name":"t"}]}""")
        assertNotNull(b); assertTrue(b!!.partial)
        assertTrue(b.root.kids.all { it.type == "text" && it.s("text").orEmpty().isNotBlank() })
        assertEquals(listOf("Before", "Amount", "Plan"), b.root.kids.take(3).map { it.s("text")!!.lineSequence().first() })
        // A drawing loses only the shape that cannot be read.
        val d = part("""{"type":"stack","children":[{"type":"draw","caption":"Bed","shapes":[{"shape":"rect","x":0,"y":0,"w":50,"h":20,"label":"Peas"},{"shape":"rect","x":0,"y":0,"w":"{nothing * 2}","h":20}]}]}""")
        assertEquals("draw", d!!.root.kids.single().type); assertEquals(1, d.root.kids.single().arr("shapes")!!.size); assertTrue(d.partial)
        // A drawing with nothing left is its caption and its labels.
        val words = part("""{"type":"stack","children":[{"type":"draw","caption":"The bed from above","shapes":[{"shape":"blob","label":"Peas"}]}]}""")!!.root.kids.single()
        assertEquals("text", words.type); assertTrue(words.s("text")!!.contains("The bed from above")); assertTrue(words.s("text")!!.contains("Peas"))
    }

    @Test fun `a shape whose numbers stop working out is left out, never drawn wrong`() {
        val n = part("""{"type":"stack","children":[{"type":"slider","name":"n","min":0,"max":10,"value":4},{"type":"draw","shapes":[{"shape":"rect","x":0,"y":0,"w":"{40 / n}","h":10,"label":"{n} wide"},{"shape":"circle","x":50,"y":30,"r":5}]}]}""")!!.root.kids[1]
        val now = UiDraw.shapes(n.p, mapOf("n" to 4.0))
        assertEquals(listOf("rect", "circle"), now.map { it.kind }); assertEquals(10.0, now[0].w, 0.0); assertEquals("4 wide", now[0].label)
        assertEquals(listOf("circle"), UiDraw.shapes(n.p, mapOf("n" to 0.0)).map { it.kind })
    }

    @Test fun `money is written with its sign in front`() {
        assertEquals("$33.98", UiPieces.withUnit("33.98", "$")); assertEquals("$74.90", UiPieces.withUnit("74.9", "$")); assertEquals("-$1,200.50", UiPieces.withUnit("-1,200.5", "$")); assertEquals("7.5 kg", UiPieces.withUnit("7.5", "kg")); assertEquals("-$5", UiPieces.withUnit("-5", "$")); assertEquals("€12", UiPieces.withUnit("12", "€"))
        assertEquals("72%", UiPieces.withUnit("72", "%")); assertEquals("21°C", UiPieces.withUnit("21", "°C")); assertEquals("5 kg", UiPieces.withUnit("5", "kg"))
        assertEquals("$740", UiPieces.withUnit("$740", "$")); assertEquals("5 kg", UiPieces.withUnit("5 kg", "kg")); assertEquals("5", UiPieces.withUnit("5", null))
        assertTrue(chartValue(1450.0, "$").startsWith("$")); assertEquals("\u2013", chartValue(Double.NaN, "$"))
        assertEquals("42%", UiPieces.share(1450.0, 3460.0)); assertEquals("0%", UiPieces.share(1.0, 0.0))
    }

    @Test fun `a table that is too wide puts its longest column under each row`() {
        // Model, Price, Rating, Reviews, Notes: the notes are long.
        val lens = listOf(13, 4, 5, 5, 44); val heads = listOf(5, 5, 6, 7, 5)
        assertEquals(listOf(4), UiPieces.tableUnder(lens, heads, 328.0, 8.0))
        assertTrue(UiPieces.tableFits(lens, heads, listOf(4), 328.0, 8.0))
        assertEquals(emptyList<Int>(), UiPieces.tableUnder(lens, heads, 700.0, 8.0))                       // wide enough: nothing moves
        assertEquals(listOf(4), UiPieces.tableUnder(lens, heads, 328.0 * 1.3, 8.0 * 1.3))                   // large type: the same answer
        // Two long columns: the longest goes first, then the next. The first column never moves.
        assertEquals(listOf(1, 2), UiPieces.tableUnder(listOf(40, 30, 20, 4), listOf(4, 4, 4, 4), 200.0, 8.0))
        // Many short columns: none is moved (the table stacks as it always did).
        val short = List(8) { 5 }
        assertEquals(emptyList<Int>(), UiPieces.tableUnder(short, short, 328.0, 8.0)); assertFalse(UiPieces.tableFits(short, short, emptyList(), 328.0, 8.0))
        assertEquals(emptyList<Int>(), UiPieces.tableUnder(listOf(10, 60), listOf(4, 4), 100.0, 8.0))   // two columns stay a grid
        // Three things compared in words, with room for a few on each line: they stay side by side.
        assertTrue(UiPieces.tableRoomy(4, 700.0, 8.0)); assertFalse(UiPieces.tableRoomy(4, 600.0, 8.0))
        assertEquals(emptyList<Int>(), UiPieces.tableUnder(listOf(12, 40, 30, 35), listOf(0, 5, 5, 8), 700.0, 8.0))
        assertEquals("one long note is not a comparison", listOf(3), UiPieces.tableUnder(listOf(12, 8, 8, 90), listOf(0, 5, 5, 8), 330.0, 8.0))
    }

    @Test fun `two things compared in short words stay side by side on a phone`() {
        val cells = listOf(listOf("Price", "Upkeep"), listOf("$600 and a battery", "none"), listOf("$300", "oil, plug and filter"))
        val side = UiPieces.tableSide(cells, 380.0, 8.0)!!
        assertEquals(380.0, side.sum(), 0.01); assertEquals(side[1], side[2], 0.01); assertTrue(side[0] < side[1])
        assertEquals("a word would be broken", null, UiPieces.tableSide(listOf(listOf("Responsibilities"), listOf("a"), listOf("b")), 380.0, 8.0))
        assertEquals("sentences", null, UiPieces.tableSide(listOf(listOf("Price"), listOf("a ".repeat(23)), listOf("b")), 380.0, 8.0))
        assertEquals("four columns", null, UiPieces.tableSide(cells + listOf(listOf("x", "y")), 380.0, 8.0))
        assertEquals("large type", null, UiPieces.tableSide(cells, 200.0, 8.0 * 1.6))
    }

    @Test fun `what is compared stands side by side under a line with its name`() {
        // Columns of one width, unless the longest word of one needs more: the others give it what they have to spare.
        assertEquals(listOf(120.0, 120.0, 120.0), UiPieces.tableLift(listOf(60.0, 80.0, 100.0), listOf(200.0, 90.0, 300.0), 360.0))
        assertEquals(listOf(106.0, 98.0, 156.0), UiPieces.tableLift(listOf(80.0, 57.0, 156.0), listOf(80.0, 80.0, 144.0), 360.0)!!.map { Math.round(it).toDouble() })
        assertEquals("a word would be broken", null, UiPieces.tableLift(listOf(140.0, 120.0, 130.0), listOf(140.0, 120.0, 130.0), 360.0))
        assertEquals("a cell is a paragraph", null, UiPieces.tableLift(listOf(60.0, 60.0, 60.0), listOf(700.0, 60.0, 60.0), 360.0))
        assertEquals("nothing to stand beside", null, UiPieces.tableLift(listOf(60.0), listOf(60.0), 360.0))
        assertEquals("too many", null, UiPieces.tableLift(List(6) { 30.0 }, List(6) { 30.0 }, 360.0))
    }

    @Test fun `every row keeps the place of the icon when one row has one, and figures are not left alone`() {
        fun items(s: String) = Json.parseToJsonElement(s).jsonArray
        assertTrue(UiPieces.listIcons(items("""[{"text":"a","icon":"star"},{"text":"b"}]""")))
        assertFalse(UiPieces.listIcons(items("""["a",{"text":"b","icon":null}]""")))
        assertFalse("a bar goes to the far end", UiPieces.listIcons(items("""[{"text":"a","icon":"star","bar":40}]""")))
        assertEquals(listOf(2, 2), UiPieces.statRows(List(4) { Triple(5, 5, false) }, 388.0, 1.0).map { it.size })
    }

    @Test fun `a timer counts from when it was started and keeps its place when paused`() {
        assertEquals("1:30", UiPieces.clock(90)); assertEquals("0:05", UiPieces.clock(5)); assertEquals("1:01:40", UiPieces.clock(3700)); assertEquals("0:00", UiPieces.clock(-3))
        assertEquals(90, UiPieces.timerLeft(null, 90, 1_000)); assertFalse(UiPieces.timerRuns(null, 90, 1_000))
        val run = UiPieces.timerTap(null, 90, 1_000)
        assertEquals("r:91000", run); assertTrue(UiPieces.timerRuns(run, 90, 1_000))
        assertEquals(60, UiPieces.timerLeft(run, 90, 31_000)); assertEquals(60, UiPieces.timerLeft(run, 90, 30_500 + 500))
        val paused = UiPieces.timerTap(run, 90, 31_000)
        assertEquals("p:60", paused); assertEquals(60, UiPieces.timerLeft(paused, 90, 999_000)); assertFalse(UiPieces.timerRuns(paused, 90, 999_000))
        assertEquals("r:160000", UiPieces.timerTap(paused, 90, 100_000))
        assertEquals(0, UiPieces.timerLeft(run, 90, 200_000)); assertFalse(UiPieces.timerRuns(run, 90, 200_000))
        assertEquals("r:290000", UiPieces.timerTap(run, 90, 200_000))                                   // run out: the next tap starts it again from the top
        assertEquals(90, UiPieces.timerLeft("nonsense", 90, 0))
    }

    @Test fun `a slider stops on its step`() {
        assertEquals(6.5, UiPieces.snap(6.52, 3.0, 10.0, 0.125), 1e-9); assertEquals(17.0, UiPieces.snap(17.4, 1.0, 42.0, null), 0.0)
        assertEquals(0.37, UiPieces.snap(0.3712, 0.0, 1.0, null), 1e-9); assertEquals(10.0, UiPieces.snap(99.0, 3.0, 10.0, 0.125), 0.0); assertEquals(3.0, UiPieces.snap(-4.0, 3.0, 10.0, 1.0), 0.0)
    }

    @Test fun `scale labels are thinned out before they run into each other`() {
        assertEquals(listOf("Run: jog", "Finish: stretch", "Bike: warm up (0) · tempo (10)", "alone"), UiPieces.laneNotes(listOf("Run" to listOf("0" to "jog", "4" to "jog"), "Rest" to emptyList(), "Finish" to listOf("20" to "stretch"), "Bike" to listOf("0" to "warm up", "10" to "tempo"), "" to listOf("" to "alone"))))
        assertEquals(listOf(false, false, true, true, false), listOf("kg", "km/h", "18% of income", "per day", null).map(UiPieces::unitUnder))
        fun rows(w: Double, scale: Double, vararg f: Triple<Int, Int, Boolean>) = UiPieces.statRows(f.toList(), w, scale).map { it.size }
        assertEquals(listOf(3), rows(388.0, 1.0, Triple(3, 5, false), Triple(5, 6, false), Triple(4, 5, false)))
        assertEquals(listOf(2, 1), rows(388.0, 1.0, Triple(10, 6, false), Triple(6, 1, true), Triple(16, 5, false)))   // the long one gets its own line
        assertEquals(listOf(1, 2), rows(388.0, 1.0, Triple(10, 13, true), Triple(13, 5, false), Triple(14, 6, false)))
        assertEquals(listOf(1, 1), rows(388.0, 1.6, Triple(3, 6, false), Triple(9, 6, true)))
        assertEquals(emptyList<Int>(), rows(388.0, 1.0))
        fun items(s: String) = kotlinx.serialization.json.Json.parseToJsonElement(s) as kotlinx.serialization.json.JsonArray
        assertEquals(listOf(false, true, true, false, false), listOf(UiPieces.listBare(false, items("""["a",{"text":"b"}]""")), UiPieces.listBare(false, items("""[{"text":"b","bar":40}]""")), UiPieces.listBare(false, items("""["a",{"text":"b","detail":"more"}]""")), UiPieces.listBare(true, items("""[{"text":"b","detail":"more"}]""")), UiPieces.listBare(false, items("""[{"text":"b","icon":"sun"}]"""))))
        assertEquals(1, UiPieces.laneStep(7, 30.0, 230.0)); assertEquals(3, UiPieces.laneStep(31, 20.0, 230.0)); assertEquals(1, UiPieces.laneStep(0, 20.0, 230.0))
    }

    @Test fun `a mark says in words what it shows`() {
        fun m(json: String) = Json.parseToJsonElement(json).jsonObject
        assertEquals("35 of 100", UiPieces.markWords(m("""{"bar":35}"""), emptyMap())); assertEquals("3 of 5", UiPieces.markWords(m("""{"dots":3}"""), emptyMap()))
        assertEquals("50 of 100", UiPieces.markWords(m("""{"ring":"{n * 5}"}"""), mapOf("n" to 10.0))); assertEquals("leaf", UiPieces.markWords(m("""{"icon":"leaf"}"""), emptyMap()))
        assertNull(UiPieces.markWords(m("""{"text":"x"}"""), emptyMap()))
    }

    @Test fun `the icons are the shared table and every one can be drawn`() {
        val shared = doc("ui-icons.json").getValue("icons").jsonObject
        assertEquals(shared.keys.toList(), UiPieces.icons); assertEquals(UiPieces.icons, UiPieces.iconPaths.keys.toList())
        for ((name, path) in shared) {
            assertEquals(name, path.jsonPrimitive.content, UiPieces.iconPaths[name])
            val strokes = UiPieces.strokes(name)
            assertTrue(name, strokes.isNotEmpty() && strokes.first().op in "MO")
            for (s in strokes) assertEquals("$name ${s.op}", mapOf('M' to 2, 'L' to 2, 'Q' to 4, 'Z' to 0, 'O' to 3).getValue(s.op), s.n.size)
            assertTrue(name, strokes.all { s -> s.n.all { it in 0f..24f } })
        }
    }

    @Test fun `the labels of a drawing go where the shared cases say`() {
        val cases = doc("ui-draw.json").getValue("cases").jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 13)
        for (c in cases) {
            val name = c.getValue("name").jsonPrimitive.content
            val p = c.getValue("part").jsonObject; val scale = c.getValue("scale").jsonPrimitive.double
            val (shapes, high) = UiDraw.crop(UiDraw.shapes(p, emptyMap()), UiPieces.num(p["width"]) ?: 100.0, UiPieces.num(p["height"]) ?: 60.0, c.getValue("avail").jsonPrimitive.double)
            assertEquals(name, c.getValue("height").jsonPrimitive.double, high, 0.01)
            val f = UiDraw.fit(UiPieces.num(p["width"]) ?: 100.0, high, c.getValue("avail").jsonPrimitive.double)
            c.getValue("fit").jsonArray.forEachIndexed { i, v -> assertEquals(name, v.jsonPrimitive.double, f[i], 0.01) }
            val wants = UiDraw.wants(shapes, f[0], UiPieces.num(p["width"]) ?: 100.0, high)
            val wanted = c.getValue("wants").jsonArray.map { it.jsonObject }
            assertEquals(name, wanted.size, wants.size)
            wanted.forEachIndexed { i, w ->
                assertEquals(name, w.getValue("text").jsonPrimitive.content, wants[i].text); assertEquals(name, w.getValue("tone").jsonPrimitive.content, wants[i].tone)
                assertEquals(name, w.getValue("x").jsonPrimitive.double, wants[i].x, 0.01); assertEquals(name, w.getValue("y").jsonPrimitive.double, wants[i].y, 0.01)
                val room = (w["room"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.double
                if (room == null) assertNull(name, wants[i].room) else assertEquals(name, room, wants[i].room!!, 0.01)
            }
            val got = UiDraw.place(wants, f[1], f[2], scale) { t, size -> t.length * 0.56 * size * scale }
            val placed = c.getValue("placed").jsonArray.map { it.jsonObject }
            assertEquals(name, placed.map { it.getValue("text").jsonPrimitive.content }, got.placed.map { it.text })
            placed.forEachIndexed { i, w ->
                assertEquals(name, w.getValue("size").jsonPrimitive.int, got.placed[i].size); assertEquals(name, w.getValue("tone").jsonPrimitive.content, got.placed[i].tone)
                assertEquals(name, w.getValue("x").jsonPrimitive.double, got.placed[i].x, 0.01); assertEquals(name, w.getValue("y").jsonPrimitive.double, got.placed[i].y, 0.01)
            }
            assertEquals(name, (c.getValue("key") as JsonArray).map { it.jsonPrimitive.content }, got.key)
            // The rules themselves, whatever the case: nothing under 11, nothing outside the drawing, no label on another.
            assertTrue(name, got.placed.all { it.size >= 11 })
            for (a in got.placed.indices) for (b in 0 until a) {
                val wa = got.placed[a].text.length * 0.56 * got.placed[a].size * scale; val wb = got.placed[b].text.length * 0.56 * got.placed[b].size * scale
                val apart = Math.abs(got.placed[a].x - got.placed[b].x) >= (wa + wb) / 2 || Math.abs(got.placed[a].y - got.placed[b].y) >= 14 * scale * 0.9
                assertTrue("$name: ${got.placed[a].text} lies on ${got.placed[b].text}", apart || got.placed[a].text.length <= 2)
            }
        }
    }

    @Test fun `a share is cut straight from its side and a curve goes through its points`() {
        val s = UiDraw.shapes(Json.parseToJsonElement("""{"shapes":[{"shape":"circle","x":50,"y":30,"r":10,"share":0.25,"side":"right"},{"shape":"rect","x":0,"y":0,"w":40,"h":20,"share":0.5}]}""").jsonObject, emptyMap())
        assertEquals(listOf(55.0, 20.0, 5.0, 20.0), UiDraw.shareBox(s[0]).second.toList()); assertEquals(listOf(0.0, 10.0, 40.0, 10.0), UiDraw.shareBox(s[1]).second.toList())
        val curve = UiDraw.curve(listOf(0.0 to 0.0, 10.0 to 10.0, 20.0 to 0.0), closed = false)
        assertEquals(2, curve.size); assertEquals(10.0, curve[0][4], 0.0); assertEquals(10.0, curve[0][5], 0.0); assertEquals(20.0, curve[1][4], 0.0)
        assertEquals(3, UiDraw.curve(listOf(0.0 to 0.0, 10.0 to 10.0, 20.0 to 0.0), closed = true).size)
    }

    @Test fun `columns beside the first keep their width and the rest goes under the row`() {
        // Room for all of them: nothing more goes under.
        assertEquals(listOf(4), UiPieces.tableRoom(listOf(4), listOf(120.0, 60.0, 126.0, 80.0, 300.0), listOf(false, false, true, false, false), 388.0, 96.0))
        // Large type: the widest column without a mark goes under, the one with the bar stays.
        assertEquals(listOf(3, 4), UiPieces.tableRoom(listOf(4), listOf(150.0, 78.0, 150.0, 102.0, 300.0), listOf(false, false, true, false, false), 388.0, 124.0))
        // Never the first column, and it ends when nothing is left to move.
        assertEquals(listOf(1), UiPieces.tableRoom(emptyList(), listOf(100.0, 900.0), listOf(false, false), 388.0, 96.0))
    }

    @Test fun `a named figure hands on its value before it was rounded and money as shown`() {
        val root = Json.parseToJsonElement("""{"type":"stack","children":[{"type":"slider","name":"miles","min":100,"max":2000,"value":600},{"type":"stat","name":"gallons","label":"Gas","value":"{round(miles / 28, 1)}"},{"type":"stat","name":"cans","label":"Cans","value":"{round(miles / 28, 0)}"},{"type":"stat","name":"more","label":"More","value":"{round(miles / 28, 1) + 1}"},{"type":"stat","name":"monthly","label":"Monthly","value":"{round(1000 / 3, 2)}","unit":"$"}]}""")
        val vars = UiPieces.vars(root)
        assertEquals("75", UiPieces.fill("{round(gallons * 3.5, 2)}", vars))   // not 74.9, the cost of the rounded amount
        assertEquals(21.0, vars.getValue("cans"), 0.0); assertEquals(22.4, vars.getValue("more"), 1e-9)
        assertEquals("999.99", UiPieces.fill("{monthly * 3}", vars))           // money is what is paid
        assertEquals("{min(a, b) * (c + 1)}", UiPieces.str(UiPieces.exact(JsonPrimitive("round(min(a, b) * (c + 1), 1)"))))
        for (same in listOf("{round(a, 0)}", "{round(a)}", "{round(a, 1) * 2}", "{round(a, 1) + round(b, 1)}", "{ceil(a)}", "{round(a, n)}")) assertEquals(same, UiPieces.str(UiPieces.exact(JsonPrimitive(same))))
    }

    @Test fun `sum avg min and max take a whole list of given numbers`() {
        assertEquals("49.5 7.07 10 1", UiPieces.fill("{sum(6.5, 7, 5.5, 8, 7.5, 6, 9)} {round(avg(6.5, 7, 5.5, 8, 7.5, 6, 9), 2)} {max(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)} {min(a, 3)}", mapOf("a" to 1.0)))
    }

    @Test fun `compare written as a part is the table it means`() {
        fun norm(json: String) = UiPieces.normPart(Json.parseToJsonElement(json).jsonObject).toString()
        assertEquals("""{"type":"table","title":"Rent or buy","columns":["","Rent","Buy"],"rows":[["Cost","low","high"],["Risk","none",{"text":"some","icon":"warn"}]]}""",
            norm("""{"type":"compare","title":"Rent or buy","left":"Rent","right":"Buy","rows":[{"label":"Cost","left":"low","right":"high"},["Risk","none",{"text":"some","icon":"warn"}]]}"""))
        assertEquals("""{"type":"table","columns":["Thing","A","B"],"rows":[["Speed","1","2"],["Price","3","4"]]}""", norm("""{"type":"compare","columns":["Thing","A","B"],"rows":[["Speed","1","2"],["Price",3,4]]}"""))
        assertEquals("""{"type":"table","columns":["","Tea","Coffee"],"rows":[["Caffeine","less","more"],["Taste","mild","strong"]]}""", norm("""{"type":"compare","a":"Tea","b":"Coffee","items":[{"name":"Caffeine","a":"less","b":"more"},{"name":"Taste","values":["mild","strong"]}]}"""))
        assertEquals("""{"type":"stack","children":[{"type":"table","title":"Drinks","columns":["","Tea","Coffee"],"rows":[["Caffeine","low","high"]]},{"type":"notice","level":"success","title":"Pick","text":"Tea"}]}""", norm("""{"type":"compare","name":"Drinks","text":"Tea | Coffee\nCaffeine | low | high\nPick: Tea"}"""))
        assertEquals("""{"type":"stack","children":[{"type":"text","text":"One"},{"type":"pairs","items":[]}]}""", norm("""{"type":"compare","children":[{"type":"text","text":"One"},{"type":"pairs","items":[]}]}"""))
        val unread = """{"type":"compare","A":"x","B":"y","rows":["a","b"]}"""
        assertEquals(unread, norm(unread))
    }

    @Test fun `a heading row needs two names`() {
        // "", Overwatered, Underwatered: one column went under, one name would be left: both go under.
        assertEquals(listOf(1, 2), UiPieces.tableAlone(listOf(1), listOf(false, true, true), listOf(false, false, false)))
        // Item, Price, Notes: two names are left, the grid stays.
        assertEquals(listOf(2), UiPieces.tableAlone(listOf(2), listOf(true, true, true), listOf(false, false, false)))
        // A column of marks stays in the grid; and nothing under, nothing changes.
        assertEquals(listOf(2), UiPieces.tableAlone(listOf(2), listOf(false, true, true), listOf(false, true, false)))
        assertEquals(emptyList<Int>(), UiPieces.tableAlone(emptyList(), listOf(false, true), listOf(false, false)))
    }

    @Test fun `a money sign behind a number goes in front`() {
        assertEquals("$2,078", UiPieces.moneyFront("2,078 $")); assertEquals("650 \u2013 $5196 gross", UiPieces.moneyFront("650 \u2013 5196 $ gross"))
        assertEquals("\u20ac12.50 a head", UiPieces.moneyFront("12.50\u20ac a head")); assertEquals("-$5", UiPieces.moneyFront("-5 $"))
        assertEquals("$3 and $4", UiPieces.moneyFront("3 $ and 4$"))
        for (same in listOf("$2,078", "5 US$", "A$ 5", "about $", "x2 $", "$5 $", "5 \$x", "1. $")) assertEquals(same, UiPieces.moneyFront(same))
        assertEquals("$2,078", UiPieces.figure("{round(a, 0)} $", mapOf("a" to 2078.0)))
        // A money sign with words behind it as a unit: the sign in front, the words behind.
        assertEquals("$180" to "/mo", UiPieces.statParts("180", "$/mo")); assertEquals("$251" to "less", UiPieces.statParts("251", "$ less")); assertEquals("$9.50" to null, UiPieces.statParts("9.5", "$"))
        assertEquals("12" to "km", UiPieces.statParts("12", "km")); assertEquals("12 km" to null, UiPieces.statParts("12 km", "km"))
        assertEquals("$5,196 per month", UiPieces.withUnit("5,196", "$ per month")); assertEquals("$40/h", UiPieces.withUnit("40", "$/h")); assertEquals("5 \$x", UiPieces.withUnit("5", "\$x"))
        assertEquals("$5,196 per month", chartValue(5196.0, "$ per month"))
        assertEquals("$" to "per month", UiPieces.axisUnit("$ per month")); assertEquals("" to "hours of sleep", UiPieces.axisUnit("hours of sleep")); assertEquals("kg" to "", UiPieces.axisUnit("kg")); assertEquals("$" to "", UiPieces.axisUnit("$"))
        assertEquals("$650 \u00b7 $487 per month", UiPieces.moneyValues(listOf("650", "487"), "$ per month")); assertEquals("$1 \u00b7 $2", UiPieces.moneyValues(listOf("1", "2"), "$")); assertNull(UiPieces.moneyValues(listOf("1"), "kg"))
    }

    @Test fun `bars stand upright only when every label fits under its group`() {
        assertTrue(UiPieces.barsUpright(listOf(30.0, 40.0, 34.0), 150.0))
        assertFalse(UiPieces.barsUpright(listOf(30.0, 46.0, 34.0), 150.0))
        assertFalse(UiPieces.barsUpright(emptyList(), 150.0))
    }

    @Test fun `words outside a shape do not name what lies inside it`() {
        // Three rings, one inside the other, and words written over the outer rim: they stay there, not at the small middle one.
        val rings = UiDraw.shapes(Json.parseToJsonElement("""{"shapes":[{"shape":"circle","x":50,"y":32,"r":28},{"shape":"circle","x":50,"y":32,"r":15.3},{"shape":"circle","x":50,"y":32,"r":5.4},{"shape":"label","x":50,"y":6,"text":"Crust and mantle"}]}""").jsonObject, emptyMap())
        assertEquals(emptyMap<Int, Int>(), UiDraw.owners(rings, 3.9, 100.0, 64.0))
        // A seat in a room with its name right under it: both lie inside the room, so the name is the seat's.
        val room = UiDraw.shapes(Json.parseToJsonElement("""{"shapes":[{"shape":"rect","x":0,"y":0,"w":100,"h":60},{"shape":"circle","x":50,"y":30,"r":4},{"shape":"label","x":50,"y":38,"text":"Armchair"}]}""").jsonObject, emptyMap())
        assertEquals(mapOf(2 to 1), UiDraw.owners(room, 3.9, 100.0, 60.0))
    }

    @Test fun `a formula of numbers is worked out also where nothing can be set`() {
        assertEquals("2,855 km thick", UiPieces.fill("{2890 - 35} km thick", emptyMap()))
        assertEquals("Use {name} and {a + b} here", UiPieces.fill("Use {name} and {a + b} here", emptyMap()))
        assertEquals("\u2014 km", UiPieces.fill("{a + 1} km", mapOf("b" to 2.0)))
    }

    @Test fun `small slips that have one meaning are read as meant`() {
        fun norm(json: String) = UiPieces.normPart(Json.parseToJsonElement(json).jsonObject).toString()
        assertEquals("""{"type":"table","columns":["","Cloud","Ridge"],"rows":[["Price","899","1,150"],["Rating","4.6","4.4"]]}""", norm("""{"type":"compare","names":"Cloud | Ridge","rows":["Price | 899 | 1,150","Rating | 4.6 | 4.4"]}"""))
        assertEquals("""{"type":"stack","children":[{"type":"text","text":"Method"},{"type":"list","ordered":true,"items":[{"text":"Heat the oil","detail":"medium heat"},{"text":"Add the onion"},{"text":"Blend"}]}]}""", norm("""{"type":"steps","title":"Method","lines":["1. Heat the oil | medium heat","2) Add the onion","Blend"]}"""))
        assertEquals("""{"type":"list","ordered":true,"items":[{"text":"Soak","detail":"20 minutes"},{"text":"Drain"}]}""", norm("""{"type":"steps","items":[{"title":"Soak","text":"20 minutes"},{"text":"Drain"}]}"""))
        assertEquals("""{"type":"steps","lines":["1. One",{"n":2}]}""", norm("""{"type":"steps","lines":["1. One",{"n":2}]}"""))
        assertEquals("""{"type":"table","columns":["Sign","Too wet"],"rows":[["Soil",{"text":"Soggy","icon":"warn","tone":"bad"}],["Leaves","soft"],["Pot",{"text":"Heavy","icon":"info"}],["Note","[sic] {not json}"]]}""",
            norm("""{"type":"table","columns":["Sign","Too wet"],"rows":[["Soil",[{"text":"Soggy","icon":"warn","tone":"bad"}]],["Leaves",["soft"]],["Pot","[[{\"text\":\"Heavy\",\"icon\":\"info\"}]]"],["Note","[sic] {not json}"]]}"""))
        assertEquals("""{"type":"chart","kind":"bar","labels":["Last week"],"stacked":true}""", norm("""{"type":"chart","kind":"stacked","labels":["Last week"]}"""))
        assertEquals("""{"type":"form","children":[{"type":"field","name":"role","label":"The job"},{"type":"text","text":"x"}]}""", norm("""{"type":"form","children":[{"name":"role","label":"The job"},{"type":"text","text":"x"}]}"""))
        assertEquals("""{"type":"field","name":"format","options":["Video call","Phone","In person"]}""", norm("""{"type":"field","name":"format","options":"Video call, Phone, In person"}"""))
        val line = """{"type":"chart","kind":"line","labels":["a"]}"""
        assertEquals(line, norm(line))
    }
}
