package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.LenientJson
import dev.dickey.hearth.feature.chat.Ui18
import dev.dickey.hearth.feature.chat.UiNode
import dev.dickey.hearth.feature.chat.UiPieces
import dev.dickey.hearth.feature.chat.UiTime
import dev.dickey.hearth.feature.chat.UiTrim
import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cases the server, this app and the desktop app must read alike (`fixtures/ui-parity.json`, the same file byte for
 * byte in the server repo and here). A limit changed in [UiTrim] and not in the file fails the first test; a case that
 * comes out differently fails the second. Invented data only.
 */
class UiParityTest {
    private val shared = HJson.parseToJsonElement(javaClass.classLoader!!.getResource("fixtures/ui-parity.json")!!.readText()).jsonObject
    private val cases = shared.getValue("cases").jsonArray.map { it.jsonObject }
    private fun JsonObject.text(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun JsonObject.words(k: String): List<String> = getValue(k).jsonArray.map { it.jsonPrimitive.content }

    /** A drawn tree as one line, the same in every app: `stack[text(Hello),tabs{A:[stat],B:[list]}]`. */
    private fun outline(n: UiNode): String = when {
        n.type == "text" -> "text(${n.s("text")})"
        n.type == "tabs" -> "tabs{" + n.tabs.joinToString(",") { (t, kids) -> "$t:[" + kids.joinToString(",", transform = ::outline) + "]" } + "}"
        n.p["children"] is JsonArray -> n.type + "[" + n.kids.joinToString(",", transform = ::outline) + "]"
        else -> n.type
    }

    /** Numbers compare by value, so `5` and `5.0` are the same cell whichever app wrote it. */
    private fun same(a: JsonElement?, b: JsonElement?): Boolean = when {
        a is JsonObject && b is JsonObject -> a.keys == b.keys && a.keys.all { same(a[it], b[it]) }
        a is JsonArray && b is JsonArray -> a.size == b.size && a.indices.all { same(a[it], b[it]) }
        a is JsonPrimitive && b is JsonPrimitive -> a.isString == b.isString && (a.content == b.content || (!a.isString && a.content.toDoubleOrNull() != null && a.content.toDoubleOrNull() == b.content.toDoubleOrNull()))
        else -> a == b
    }

    @Test fun `the limits here are the limits in the shared file`() {
        assertEquals(shared.getValue("spec"), UiTrim.spec())
        assertEquals(UiTrim.known, UiTrim.words.keys + UiTrim.known)   // every type with a limit is a type the app knows
        assertTrue(cases.size > 45)
    }

    /** Which columns stand right, heading and all: the desktop app reads the same file. */
    @Test fun `a column stands left or right as one`() {
        val file = HJson.parseToJsonElement(javaClass.classLoader!!.getResource("fixtures/table-columns.json")!!.readText()).jsonObject
        for (c in file.getValue("cases").jsonArray.map { it.jsonObject }) {
            val n = UiNode("table", c.getValue("table").jsonObject)
            assertEquals(c.text("name"), c.words("right").map { it.toBoolean() }, Ui18.tableOf(n)!!.right)
        }
    }

    @Test fun `every shared case is read as the server reads it`() {
        val wrong = ArrayList<String>()
        for (c in cases) {
            val name = c.text("name")!!
            val r = Ui18.read(c.text("info").orEmpty(), c.text("body")!!)
            val got = r.block?.let { outline(it.root) }
            if (got != c.text("outline")) wrong += "$name: outline\n  want ${c.text("outline")?.take(300)}\n  got  ${got?.take(300)}"
            if (r.trims.sorted() != c.words("trims")) wrong += "$name: trims ${r.trims.sorted()} want ${c.words("trims")}"
            if (r.broken.sorted() != c.words("broken")) wrong += "$name: broken ${r.broken.sorted()} want ${c.words("broken")}"
            if ("info" in c && r.block?.title != c.text("title")) wrong += "$name: title"
            // The parts under their own names, in full: what stands in which column is the same in every app.
            c["read"]?.let { want ->
                val kids = UiTrim.trim(HJson.parseToJsonElement(c.text("body")!!)).tree!!.jsonObject.getValue("children").jsonArray.dropLast(1)
                val read = JsonArray(kids.map { UiPieces.normPart(it.jsonObject) })
                if (!same(read, want)) wrong += "$name: read\n  want ${want.toString().take(700)}\n  got  ${read.toString().take(700)}"
            }
            c["trimmed"]?.let { want -> if (!same(UiTrim.trim(HJson.parseToJsonElement(c.text("body")!!)).tree, want)) wrong += "$name: the trimmed tree differs" }
        }
        assertEquals(wrong.joinToString("\n"), 0, wrong.size)
    }

    @Test fun `quotes left out around keys and formulas`() {
        for (l in shared.getValue("loose").jsonArray.map { it.jsonObject }) {
            val got = LenientJson.parse(l.text("body")!!)
            assertTrue("${l.text("body")}: $got", same(got ?: JsonNull, l.getValue("tree")))
        }
    }

    @Test fun `the words of a part that cannot be drawn`() {
        for (f in shared.getValue("fallbacks").jsonArray.map { it.jsonObject }) assertEquals(f.getValue("value").toString(), f.text("text"), UiTrim.fallbackText(f.getValue("value")))
    }

    @Test fun `a moment in words, and the words that count down to it`() {
        for (c in shared.getValue("times").jsonArray.map { it.jsonObject }) assertEquals(c.text("until"), c.text("words"), UiTime.words(c.text("until")))
        for (c in shared.getValue("countdown").jsonArray.map { it.jsonObject }) {
            fun flag(k: String) = c.text(k).toBoolean()
            assertEquals(c.toString(), UiTime.Said(c.text("text")!!, c.text("next")!!.toLong()), UiTime.countdown(c.text("left")!!.toLong(), flag("still"), flag("day")))
        }
    }

    @Test fun `a moment without an offset is the time of this phone`() {
        val zone = java.time.ZoneId.of("America/New_York")
        assertEquals(1767243540000L, UiTime.millis("2025-12-31T23:59:00-05:00", zone)); assertEquals(1767243540000L, UiTime.millis("2025-12-31 23:59", zone))
        assertEquals(1767225600000L, UiTime.millis("2026-01-01T00:00Z", zone)); assertEquals(1767243600000L, UiTime.millis("2026-01-01", zone))
    }

    @Test fun `days are counted as on a calendar, also over a change of the clocks`() {
        val zone = java.time.ZoneId.of("America/New_York")
        fun days(until: String, now: String) = UiTime.countdown(UiTime.left(UiTime.millis(until, zone)!!, UiTime.millis(now, zone)!!, true, zone), false, true).text
        assertEquals("1 day", days("2026-11-02", "2026-11-01T00:30")); assertEquals("55 days", days("2026-12-25", "2026-10-31T00:30")); assertEquals("Today", days("2026-11-01", "2026-11-01T23:30"))
        assertEquals("2 days", days("2027-03-15", "2027-03-13T23:30")); assertEquals("1 day", days("2027-03-15", "2027-03-14T23:30"))
        assertEquals("a moment is not a day", 90_000_000L, UiTime.left(90_000_000L, 0, false, zone))
    }

    @Test fun `a cut never splits a pair and leaves what fits alone`() {
        assertEquals("abcdef", UiTrim.cut("abcdef", 6)); assertEquals("abcde…", UiTrim.cut("abcdefg", 6)); assertEquals("abcd…", UiTrim.cut("abcd  fgh", 6))
        assertEquals("  abcdef  ", UiTrim.cut("  abcdef  ", 6)); assertEquals("abcd…", UiTrim.cut("abcd\uD83D\uDE00fg", 6)); assertEquals("abc\uD83D\uDE00…", UiTrim.cut("abc\uD83D\uDE00fgh", 6))
    }

    @Test fun `eleven tabs draw as eight, the last one holding the rest`() {
        val tabs = (1..11).joinToString(",") { """{"title":"Tab $it","children":[{"type":"text","text":"T$it"}]}""" }
        val b = Ui18.parse("", """{"type":"tabs","tabs":[$tabs]}""")
        assertNotNull(b)
        assertEquals(listOf("Tab 1", "Tab 2", "Tab 3", "Tab 4", "Tab 5", "Tab 6", "Tab 7", "More"), b!!.root.tabs.map { it.first })
        assertEquals(listOf("Tab 8", "Tab 9", "Tab 10", "Tab 11"), b.root.tabs.last().second.map { it.s("title") })
        assertEquals(false, b.partial)
    }

    @Test fun `what is answered with is never cut`() {
        // Five options where four are allowed: words, not four options. A fourth form: words, not a form that answers as the third.
        val b = Ui18.parse("", """{"type":"stack","children":[{"type":"choices","id":"d","prompt":"Day?","options":["a","b","c","d","e"]},{"type":"text","text":"after"}]}""")!!
        assertEquals(listOf("text", "text"), b.root.kids.map { it.type }); assertTrue(b.partial)
        assertNull(Ui18.parse("", """{"type":"choices","id":"d","prompt":"Day?","options":["a","b","c","d","e"]}"""))
    }

    @Test fun `trimming never throws on what it does not understand`() {
        listOf("null", "5", "\"x\"", "[]", "{}", """{"type":5}""", """{"type":"tabs","tabs":5}""", """{"type":"tabs","tabs":[5,null,{}]}""", """{"type":"stack","children":"x"}""",
            """{"type":"table","columns":5,"rows":[5]}""", """{"type":"chart","labels":[1],"series":[5,{"values":5}]}""", """{"type":"pairs","items":[5],"total":5}""").forEach {
            UiTrim.trim(HJson.parseToJsonElement(it)); Ui18.read("", it)
        }
    }
}
