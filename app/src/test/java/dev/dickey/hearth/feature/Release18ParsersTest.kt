package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.*
import dev.dickey.hearth.reply.CalcExpr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.8: every parser against the contract's own examples, and what makes each one malformed (shown as code). */
class Release18ParsersTest {
    private fun one(md: String) = Markdown.parse(md).single()
    private fun fence(name: String, body: String, fence: String = "```") = "$fence$name\n$body\n$fence"
    private fun isCode(md: String) = one(md) is MdBlock.Code

    // ---- fences ----

    @Test fun `fences take three or more backticks or tildes and close on the same character and length`() {
        assertTrue(one("~~~choices\n- a\n- b\n~~~") is ChoicesBlock)
        val d = one("````details More\nHere is code:\n```kotlin\nval x = 1\n```\nend\n````") as DetailsBlock
        assertEquals("More", d.summary); assertTrue("```kotlin" in d.body)
        assertTrue(isCode("```choices\n- a\n- b"))                                    // never closed
        val inner = Markdown.parse("````text\n```choices\n- a\n- b\n```\n````").single() as MdBlock.Code
        assertEquals("text", inner.lang)                                              // a block inside a longer fence is not a block
    }

    // ---- choices ----

    @Test fun `choices parse, and the malformed ones are code`() {
        val c = one(fence("choices", "Which day suits you?\n- Tuesday 3 PM\n- Wednesday 10 AM\n- Friday 9 AM")) as ChoicesBlock
        assertEquals("Which day suits you?", c.question); assertEquals(3, c.options.size)
        assertNull((one(fence("choices", "- a\n- b")) as ChoicesBlock).question)
        assertTrue(isCode(fence("choices", "- only one")))
        assertTrue(isCode(fence("choices", "- 1\n- 2\n- 3\n- 4\n- 5")))
        assertTrue(isCode(fence("choices", "Q?\n- a\n- b\nsecond line")))
        assertTrue(isCode(fence("choices", "- a\n- A")))                              // duplicate ignoring case
        assertTrue(isCode(fence("choices", "- a\n- " + "x".repeat(61))))
    }

    @Test fun `a choices block is live until the person speaks, then shows the pick or locks`() {
        val o = listOf("Tuesday 3 PM", "Friday 9 AM")
        assertEquals(Blocks18.ChoiceState.Live, Blocks18.choiceState(o, null))
        assertEquals(Blocks18.ChoiceState.Picked(1), Blocks18.choiceState(o, " friday 9 am "))
        assertEquals(Blocks18.ChoiceState.Locked, Blocks18.choiceState(o, "something else"))
    }

    // ---- form ----

    private val tripForm = "destination | text | Destination | required | placeholder=Where to?\nnights | number | Nights | min=1 | max=30 | step=1 | default=3\nstart | date | Start date | default=2026-12-24\nleave | time | Leave at | default=08:30\nseat | choice | Seat | options=Window, Aisle, No preference | default=Window\nextras | multi | Extras | options=Bags, Meal, Lounge | default=Bags, Meal\nflex | toggle | Flexible dates | default=off\nsubmit: Book it"

    @Test fun `the contract's form parses`() {
        val f = Markdown.parse(fence("form Trip details", tripForm)).single() as FormBlock
        assertEquals("Trip details", f.title); assertEquals("Book it", f.submit); assertEquals(7, f.fields.size)
        assertTrue(f.fields[0].required); assertEquals("Where to?", f.fields[0].placeholder)
        assertEquals(1.0, f.fields[1].min!!, 0.0); assertEquals(30.0, f.fields[1].max!!, 0.0); assertEquals("3", f.fields[1].default)
        assertEquals(listOf("Window", "Aisle", "No preference"), f.fields[4].options); assertEquals("Bags,Meal", f.fields[5].default); assertEquals("false", f.fields[6].default)
        assertEquals("Form", (one(fence("form", "a | text | A")) as FormBlock).title); assertEquals("Submit", (one(fence("form", "a | text | A")) as FormBlock).submit)
    }

    @Test fun `the form answer is exactly the contract's message`() {
        val f = Markdown.parse(fence("form Trip details", tripForm)).single() as FormBlock
        val v = mapOf("destination" to "Lisbon", "nights" to "4", "start" to "2026-12-24", "leave" to "08:30", "seat" to "Window", "extras" to "Bags,Meal", "flex" to "false")
        val expected = "Trip details submitted:\n- Destination: Lisbon\n- Nights: 4\n- Start date: 2026-12-24\n- Leave at: 08:30\n- Seat: Window\n- Extras: Bags, Meal\n- Flexible dates: no\n\n" +
            "```json\n{\"hearth\":\"form\",\"id\":\"e17:0\",\"title\":\"Trip details\",\"values\":{\"destination\":\"Lisbon\",\"nights\":4,\"start\":\"2026-12-24\",\"leave\":\"08:30\",\"seat\":\"Window\",\"extras\":[\"Bags\",\"Meal\"],\"flex\":false}}\n```"
        assertEquals(expected, Blocks18.formAnswer(f, "e17:0", v))
        val (readable, id) = Blocks18.splitFormAnswer(expected)!!
        assertEquals("e17:0", id); assertTrue(readable.endsWith("- Flexible dates: no")); assertTrue("json" !in readable)
        assertNull(Blocks18.splitFormAnswer("just a message with ```json\n{\"a\":1}\n```"))
    }

    @Test fun `blank values, decimals, multi none and line breaks in the answer`() {
        val f = Markdown.parse(fence("form", "t | text | Note\nn | number | Amount\nd | date | Day\nc | choice | Pick | options=a, b\nm | multi | Many | options=x, y\nz | toggle | On")).single() as FormBlock
        val a = Blocks18.formAnswer(f, "e1:0", mapOf("t" to "line one\nline two", "n" to "2.50", "m" to "", "z" to "true"))
        assertTrue("- Note: line one line two" in a); assertTrue("- Amount: 2.5" in a); assertTrue("- Day: (blank)" in a); assertTrue("- Pick: (blank)" in a); assertTrue("- Many: none" in a); assertTrue("- On: yes" in a)
        assertTrue("\"n\":2.5" in a && "\"d\":null" in a && "\"c\":null" in a && "\"m\":[]" in a && "\"z\":true" in a)
    }

    @Test fun `submit waits for every required field`() {
        val f = Markdown.parse(fence("form", "a | text | A | required\nb | multi | B | required | options=x, y\nn | number | N | required | min=1 | max=5")).single() as FormBlock
        assertEquals(false, Blocks18.canSubmit(f, Blocks18.initialValues(f)))
        assertEquals(false, Blocks18.canSubmit(f, mapOf("a" to "hi", "b" to "x", "n" to "9")))
        assertEquals(true, Blocks18.canSubmit(f, mapOf("a" to "hi", "b" to "x", "n" to "3")))
    }

    @Test fun `malformed forms are code`() {
        listOf("destination | text", "seat | choice | Seat", "n | number | N | options=a,b", "a | text | A\na | text | B", "submit: Go\na | text | A",
            "a | text | A | required | required", "A | text | A", "a | colour | A", "a | toggle | A | required", "n | number | N | min=5 | max=1", "n | number | N | default=9 | max=5",
            "d | date | D | default=2026-13-40", "t | time | T | default=25:00", "c | choice | C | options=a, b | default=z", "a | text | A | wat=1", "").forEach { assertTrue(it, isCode(fence("form", it))) }
        assertTrue(isCode(fence("form", (1..13).joinToString("\n") { "f$it | text | F$it" })))
    }

    // ---- map ----

    @Test fun `map places and routes`() {
        val p = one(fence("map", "Place: Café Central\nAddress: Herrengasse 14, Vienna\nLat: 48.2104\nLng: 16.3664\nNote: Closed Mondays")) as MapBlock
        assertEquals(MapKind.Place, p.kind); assertEquals("geo:48.2104,16.3664?q=48.2104,16.3664(Caf%C3%A9%20Central)", Blocks18.mapUri(p))
        val noLat = one(fence("map", "Place: Café Central\nAddress: Herrengasse 14")) as MapBlock
        assertEquals("geo:0,0?q=Caf%C3%A9%20Central%2C%20Herrengasse%2014", Blocks18.mapUri(noLat))
        val r = one(fence("map", "From: Vienna\nTo: Salzburg\nDistance: 295 km\nDuration: 2 h 50 min\nMode: drive")) as MapBlock
        assertEquals("https://www.google.com/maps/dir/?api=1&origin=Vienna&destination=Salzburg&travelmode=driving", Blocks18.mapUri(r))
        assertTrue("travelmode=walking" in Blocks18.mapUri(r.copy(mode = "walk")) && "travelmode=bicycling" in Blocks18.mapUri(r.copy(mode = "bike")) && "travelmode=transit" in Blocks18.mapUri(r.copy(mode = "transit")))
        assertTrue("origin=1%2C2" in Blocks18.mapUri(r.copy(fromLat = 1.0, fromLng = 2.0)))
    }

    @Test fun `malformed maps are code`() {
        listOf("Note: nothing", "Place: A\nFrom: B\nTo: C", "From: A", "Place: A\nLat: 1", "Place: A\nLat: 91\nLng: 0", "Place: A\nLat: 1\nLng: 181", "Place: A\nColour: red",
            "From: A\nTo: B\nMode: fly", "From: A\nTo: B\nLat: 1\nLng: 1", "Place: A\nPlace: B").forEach { assertTrue(it, isCode(fence("map", it))) }
    }

    // ---- weather ----

    private val weather = "Place: Vienna, Austria\nUnits: F, mph, in\nUpdated: 2026-12-19T09:00\nNow: 41 | cloudy | feels 36 | wind 12 | humidity 78\nHour: 2026-12-19T10:00 | 42 | cloudy | 10\nHour: 2026-12-19T11:00 | 43 | partly-cloudy | 5\nHour: 2026-12-19T12:00 | 44 | clear | 0\nDay: 2026-12-19 | 35 | 44 | rain | 0.12\nDay: 2026-12-20 | 33 | 41 | snow | 0.30"

    @Test fun `the contract's weather block parses`() {
        val w = one(fence("weather", weather)) as WeatherBlock
        assertEquals("Vienna, Austria", w.place); assertEquals(false, w.metric); assertEquals(41.0, w.now!!.temp, 0.0); assertEquals(36.0, w.now!!.feels!!, 0.0); assertEquals(78.0, w.now!!.humidity!!, 0.0)
        assertEquals(3, w.hours.size); assertEquals(10.0, w.hours[0].rain!!, 0.0); assertEquals(2, w.days.size); assertEquals(0.12, w.days[0].amount!!, 0.0)
        assertEquals(true, (one(fence("weather", "Place: Graz\nUnits: C, km/h, mm\nNow: 3 | mist")) as WeatherBlock).metric)     // unknown condition word is fine
    }

    @Test fun `malformed weather is code`() {
        listOf("Units: F, mph, in\nNow: 1 | clear", "Place: A\nNow: 1 | clear", "Place: A\nUnits: K, mph, in\nNow: 1 | clear", "Place: A\nUnits: F, mph, in", "Place: A\nUnits: F, mph, in\nNow: hot | clear",
            "Place: A\nUnits: F, mph, in\nHour: 2026-12-19T10:00 | 1 | clear", "Place: A\nUnits: F, mph, in\nDay: 2026-13-01 | 1 | 2 | rain",
            "Place: A\nUnits: F, mph, in\n" + (1..49).joinToString("\n") { "Hour: 2026-12-19T%02d:00 | 1 | clear".format(it % 24) }).forEach { assertTrue(it, isCode(fence("weather", it))) }
    }

    // ---- audio and device ----

    @Test fun `audio and device`() {
        val a = one(fence("audio", "Title: Morning briefing\nSrc: files/briefing.mp3\nDuration: 0:42")) as AudioBlock
        assertEquals("Morning briefing", a.title); assertEquals("briefing.mp3", Blocks18.audioPath(a.src)); assertEquals("0:42", a.duration)
        assertEquals("a.wav", (one(fence("audio", "Src: files/audio/a.wav")) as AudioBlock).title)
        listOf("Title: x", "Src: other/a.mp3", "Src: files/../a.mp3", "Src: files/a.mp3?x=1", "Src: https://x/files/a.mp3", "Src: files/a.txt", "Src: files/a.mp3\nColour: red", "Src: files/a.mp3\nDuration: soon").forEach { assertTrue(it, isCode(fence("audio", it))) }
        val d = one(fence("device", "Entity: light.kitchen\nName: Kitchen light")) as DeviceBlock
        assertEquals("light.kitchen", d.entity); assertEquals("Kitchen light", d.name)
        listOf("Name: x", "Entity: Light.kitchen", "Entity: kitchen", "Entity: light.kitchen\nColour: red").forEach { assertTrue(it, isCode(fence("device", it))) }
    }

    // ---- chart, details, diff, timeline, compare, steps ----

    @Test fun `multi series and stacked charts, with gaps`() {
        val c = one(fence("chart bar stacked", "unit: \$ thousand\n| Month | Food | Rent | Fun |\n|---|---|---|---|\n| Oct | 1.2 | 2.0 | 0.4 |\n| Nov | 1.4 | - | |")) as MdBlock.Chart
        assertTrue(c.stacked); assertEquals(3, c.series.size); assertEquals("\$ thousand", c.unit)
        assertTrue(c.series[1].values[1].isNaN() && c.series[2].values[1].isNaN()); assertEquals(1.4, c.series[0].values[1], 0.0)
        assertTrue(!(one(fence("chart bar", "| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |")) as MdBlock.Chart).stacked)
        assertTrue(!(one(fence("chart line stacked", "| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |")) as MdBlock.Chart).stacked)
        // malformed charts fall back to the plain table, or code
        assertTrue(one(fence("chart bar wat", "| a | b |\n|---|---|\n| x | 1 |\n| y | 2 |")) !is MdBlock.Chart)
        assertTrue(one(fence("chart bar", "| a | b |\n|---|---|\n| x | 1 |")) !is MdBlock.Chart)                          // one row
        assertTrue(one(fence("chart bar", "| a | b |\n|---|---|\n| x | 1 |\n| y | many |")) !is MdBlock.Chart)
        assertTrue(one(fence("chart bar", "| a | 1 | 2 | 3 | 4 | 5 | 6 | 7 |\n|---|---|---|---|---|---|---|---|\n| x | 1 | 1 | 1 | 1 | 1 | 1 | 1 |\n| y | 1 | 1 | 1 | 1 | 1 | 1 | 1 |")) !is MdBlock.Chart)   // 7 series
    }

    @Test fun `details hold ordinary markdown but not another details`() {
        val d = one("````details More about the warranty\nCovers parts and labor for **2 years**.\n\n- Excludes water damage\n````") as DetailsBlock
        assertEquals("More about the warranty", d.summary)
        assertEquals("Details", (one("```details\nbody\n```") as DetailsBlock).summary)
        assertTrue(isCode("```details x\n\n```"))
        val inner = Markdown.parse(d.body, inDetails = true); assertTrue(inner.any { it is MdBlock.Item })
        assertTrue(Markdown.parse("```details\nx\n```", inDetails = true).single() is MdBlock.Code)
    }

    @Test fun `diff lines are coloured by their first character`() {
        val d = one(fence("diff src/app.py", "diff --git a b\nindex 1..2\n--- a/x\n+++ b/x\n@@ -1,3 +1,3 @@\n def total(xs):\n-    return sum(xs)\n+    return sum(x for x in xs if x)")) as DiffBlock
        assertEquals("src/app.py", d.title)
        assertEquals(listOf(DiffKind.Header, DiffKind.Header, DiffKind.Header, DiffKind.Header, DiffKind.Hunk, DiffKind.Context, DiffKind.Del, DiffKind.Add), d.lines.map { it.kind })
        assertTrue(one(fence("diff", "just text")) is DiffBlock)
    }

    @Test fun `timeline compare and steps`() {
        val t = one(fence("timeline Project plan", "Dec 20 | Kickoff | Everyone in the room\nJan 8 | Design review\nFeb 1 | Beta | Invite 20 testers")) as TimelineBlock
        assertEquals(3, t.events.size); assertNull(t.events[1].detail)
        listOf("Dec 20 | Kickoff", "a | b\nc |", "a | b | c | d\ne | f").forEach { assertTrue(it, isCode(fence("timeline", it))) }
        val c = one(fence("compare Two laptops", "Aria | Brisa\nPrice | \$199 | \$299\nBattery | 40 min | 70 min\nWeight | 1.2 kg | 1.5 kg\nPick: Brisa")) as CompareBlock
        assertEquals(1, c.pick); assertEquals(3, c.rows.size)
        assertEquals(0, (one(fence("compare", "A | B\na | 1 | 2\nb | 3 | 4\nPick: LEFT")) as CompareBlock).pick)
        listOf("A | B\na | 1 | 2", "A\na | 1 | 2\nb | 3 | 4", "A | B\na | 1\nb | 3 | 4", "A | B\na | 1 | 2\nb | 3 | 4\nPick: C", "A | B\na | 1 | 2\nPick: A\nb | 3 | 4").forEach { assertTrue(it, isCode(fence("compare", it))) }
        val s = one(fence("steps Change a tire", "1. Loosen the lug nuts | Turn counter-clockwise.\n2) Jack up the car | Under the frame.\n3. Swap the tire")) as StepsBlock
        assertEquals(3, s.steps.size); assertNull(s.steps[2].second)
        listOf("1. Only one", "1. a\n3. b", "1. a\n2.", "a\nb").forEach { assertTrue(it, isCode(fence("steps", it))) }
    }

    @Test fun `block ids count per kind within a message`() {
        val l = Markdown.parse(fence("choices", "- a\n- b") + "\n\n" + fence("form", "a | text | A") + "\n\n" + fence("choices", "- c\n- d") + "\n\n" + fence("steps", "1. a\n2. b"))
        assertEquals(listOf(0, 0, 1, 0), l.map { when (it) { is ChoicesBlock -> it.index; is FormBlock -> it.index; is StepsBlock -> it.index; else -> -1 } })
    }

    // ---- calc ----

    private fun calc(e: String, vars: Map<String, Double> = emptyMap()): Double? = CalcExpr.parse(e, vars.keys)?.let { CalcExpr.eval(it, vars) }

    @Test fun `calc test vectors from the contract`() {
        mapOf("2^3^2" to 512.0, "-2^2" to -4.0, "round(2.675, 2)" to 2.68, "round(-2.5)" to -3.0, "log(1000)" to 3.0, "log(8, 2)" to 3.0, "ln(e)" to 1.0, "sqrt(16) + 1" to 5.0,
            "max(1, 5, 3)" to 5.0, "7 % 3" to 1.0, "10 / 4" to 2.5, "1e3" to 1000.0, "pow(2, 10)" to 1024.0, "cbrt(27)" to 3.0, "trunc(-2.7)" to -2.0, "log2(8)" to 3.0, "abs(-3)" to 3.0).forEach { (e, v) ->
            assertEquals(e, v, calc(e) ?: Double.NaN, 1e-9)
        }
        assertEquals(Math.PI, calc("pi")!!, 1e-12)
        assertEquals(6.0, calc("e * 2", mapOf("e" to 3.0))!!, 0.0)                    // an input named like a constant wins
        listOf("1/0", "sqrt(-1)", "ln(0)", "nope(1)", "sqrt(1, 2)", "(1 + 2", "x + 1").forEach { assertNull(it, calc(it)) }
        assertNull(CalcExpr.parse("1+".repeat(300) + "1", emptySet()))                // over 400 characters
        assertNull(CalcExpr.parse("(".repeat(25) + "1" + ")".repeat(25), emptySet())) // nested too deep
    }

    @Test fun `a calc line that cannot be read shows a dash but the block still works`() {
        val c = one(fence("calc", "Principal = slider 1000 to 50000, start 10000\nRate = slider 1 to 12, start 5\nFinal: {round(Principal * (1 + Rate / 100) ^ 2, 2)} dollars\nBad: {nope(Rate)} units\nignored line")) as MdBlock.Calc
        assertEquals(2, c.lines.size)
        val vars = c.inputs.associate { it.name to it.start }
        assertEquals(11025.0, CalcExpr.eval((c.lines[0].parts[1] as CalcPart.Value).expr, vars)!!, 1e-9)
        assertNull(CalcExpr.eval((c.lines[1].parts[1] as CalcPart.Value).expr, vars))
        listOf("A = slider 1 to 5, start 9\nR: {A}", "A = slider 5 to 1\nR: {A}", "A = slider 1 to 5\nA = slider 1 to 5\nR: {A}", "A = slider 1 to 5", "R: {1}").forEach { assertTrue(it, isCode(fence("calc", it))) }
    }

    // ---- ui ----

    private fun ui(body: String, info: String = "") = Markdown.parse("```ui $info\n$body\n```").single()
    private val uiJson = """{"type":"stack","children":["A sentence.",{"type":"stat","label":"Steps","value":"8,200","unit":"today"},{"type":"stack","row":true,"children":[{"type":"notice","level":"warning","text":"Low"},{"type":"tags","items":["a","b"]}]},{"type":"section","title":"More","collapsed":true,"children":[{"type":"pairs","items":[{"label":"x","value":"1"}],"total":{"label":"Sum","value":"1"}}]},{"type":"choices","id":"food","options":["Pizza","Tacos"]},{"type":"mystery","text":"fallback text","children":[{"type":"stat","label":"x","value":"1"}]}]}"""

    @Test fun `a ui block parses from json and from tags to the same kind of tree`() {
        val b = ui(uiJson, "Dashboard") as UiBlock
        assertEquals("Dashboard", b.title); assertEquals("stack", b.root.type); assertEquals(6, b.root.kids.size)
        assertEquals("text", b.root.kids[0].type); assertEquals("fallback text\n\nx · 1", b.root.kids[5].s("text")); assertEquals("text", b.root.kids[5].type)   // unknown node: its words and those of what it holds
        val t = ui("<stack><stat label=\"Steps\" value=\"8,200\"/><tags items=\"a|b\"/><notice level=\"info\">Hello &amp; bye</notice></stack>") as UiBlock
        assertEquals(listOf("stat", "tags", "notice"), t.root.kids.map { it.type }); assertEquals("Hello & bye", t.root.kids[2].s("text")); assertEquals(2, t.root.kids[1].arr("items")!!.size)
    }

    @Test fun `a bad ui block is shown as code`() {
        listOf("""{"type":"stat","label":"x"}""", """{"type":"notice","level":"loud","text":"x"}""", """{"type":"card","title":"#ff0000","children":["x"]}""",
            """{"type":"tabs","tabs":[{"title":"a","children":[]}]}""", """{"type":"choices","options":["only"]}""", """{"type":"sources","items":[{"title":"x","url":"http://x"}]}""",
            """{"type":"form","children":[{"type":"form","children":[]}]}""", """{"type":"field","name":"a","label":"A","kind":"text"}""", "not json",
            """{"type":"image","src":"files/../x.png","alt":"a"}""").forEach { assertTrue(it, ui(it) is dev.dickey.hearth.feature.chat.UiFailed) }
    }

    @Test fun `too many children are cut to twelve, not refused`() {
        val b = ui("""{"type":"stack","children":[""" + (1..13).joinToString(",") { "\"t$it\"" } + "]}") as UiBlock
        assertEquals(12, b.root.kids.size); assertEquals("t12", b.root.kids.last().s("text")); assertEquals(false, b.partial)
    }

    @Test fun `ui form and choices answers`() {
        val f = ui("""{"type":"form","title":"Trip","children":[{"type":"field","name":"city","label":"City","kind":"text","required":true},{"type":"field","name":"n","label":"N","kind":"slider","min":1,"max":5,"default":"2"}]}""") as UiBlock
        val form = Ui18.formOf(f.root)!!; assertEquals(2, form.fields.size); assertTrue(Blocks18.formAnswer(form, "e1:0", mapOf("city" to "Rome", "n" to "2")).startsWith("Trip submitted:"))
        val a = Ui18.choiceAnswer("e5:0/food", listOf("Pizza", "Tacos", "Soup"), setOf(2, 0))
        assertEquals("Pizza, Soup\n\n```json\n{\"hearth\":\"choice\",\"id\":\"e5:0/food\",\"choice\":[1,3],\"labels\":[\"Pizza\",\"Soup\"]}\n```", a)
        val (readable, id, idx) = Ui18.splitChoiceAnswer(a)!!; assertEquals("Pizza, Soup", readable); assertEquals("e5:0/food", id); assertEquals(listOf(0, 2), idx)
    }

    /** A reply the live server's model wrote for the ui block (recorded, no personal data). */
    @Test fun `a ui block as the real model wrote it renders as a card with a stat and choices`() {
        val reply = "Test acknowledged.\n\n```ui\n{\"type\":\"card\",\"title\":\"Pick\",\"children\":[{\"type\":\"stat\",\"label\":\"Items\",\"value\":\"3\"},{\"type\":\"choices\",\"id\":\"food\",\"options\":[\"Pizza\",\"Tacos\"]}]}\n```"
        val b = Markdown.parse(reply).filterIsInstance<UiBlock>().single()
        assertEquals(listOf("stat", "choices"), b.root.kids.map { it.type })
    }
}
