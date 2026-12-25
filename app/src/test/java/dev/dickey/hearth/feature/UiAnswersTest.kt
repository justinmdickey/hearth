package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.ChartAxis
import dev.dickey.hearth.feature.chat.FindWords
import dev.dickey.hearth.feature.chat.TableLogic
import dev.dickey.hearth.feature.chat.Ui18
import dev.dickey.hearth.feature.chat.UiAnswers
import dev.dickey.hearth.feature.chat.UiNode
import dev.dickey.hearth.feature.chat.UiPieces
import dev.dickey.hearth.feature.chat.UiSheet
import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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

/** What goes to the assistant when something in a layout is answered: the cases this app and the desktop must read alike. */
class UiAnswersTest {
    private val shared = HJson.parseToJsonElement(javaClass.getResource("/fixtures/ui-answers.json")!!.readText()).jsonObject
    private fun cases(k: String) = shared[k]!!.jsonArray
    private fun JsonElement.at(k: String) = jsonObject[k]
    private fun JsonElement.word(k: String) = at(k)!!.jsonPrimitive.content
    private fun words(e: JsonElement) = e.jsonArray.map { it.jsonPrimitive.content }

    private fun read(e: JsonElement): UiNode = Ui18.read("", e.toString()).let { r -> assertEquals("$e", emptyList<String>(), r.trims + r.broken); r.block!!.root }

    /** Only its words are shown, and it is found again among what was said later. */
    private fun sent(text: String, id: String): JsonObject {
        assertFalse("```" in FindWords.said(text))
        val later = listOf("Hello", text, "And then?")
        assertNull(UiAnswers.find(later, "e:0/other"))
        return UiAnswers.find(later, id)!!
    }

    @Test fun `a list or a table that was changed is sent and read back alike`() {
        for (c in cases("sheets")) {
            val name = c.word("name"); val s = UiSheet.of(read(c.at("node")!!), emptyMap())
            assertEquals(name, c.at("sheet")?.jsonPrimitive?.content != "false", s != null)
            if (s == null) continue
            var now = s.start()
            for (step in c.at("do")!!.jsonArray) {
                val a = step.jsonArray; fun n(i: Int) = a[i].jsonPrimitive.int
                now = when (a[0].jsonPrimitive.content) {
                    "move" -> s.move(now, n(1), n(2)); "set" -> s.set(now, n(1), n(2), a[3].jsonPrimitive.content); "drop" -> s.drop(now, n(1)); else -> s.add(now, a[1].jsonPrimitive.content)
                }
            }
            assertEquals(name, c.at("changed")?.jsonPrimitive?.content != "false", s.changed(now))
            assertEquals(name, now, s.restore(s.write(now)))
            c.at("total")?.let { assertEquals(name, words(it), s.totalNow(now)) }
            c.at("answer")?.jsonPrimitive?.content?.let { answer ->
                assertEquals(name, answer, s.answer("e:0/x", now))
                assertEquals(name, now, s.read(sent(answer, "e:0/x")))
            }
        }
    }

    @Test fun `a kept change of another list is not used`() {
        fun list(items: String) = UiSheet.of(read(HJson.parseToJsonElement("""{"type":"list","edit":true,"items":[$items]}""")), emptyMap())!!
        val abc = list(""""A","B","C""""); val kept = abc.write(abc.start())
        assertNull(list(""""A","B"""").restore(kept))
        assertNull(list(""""A","B"""").restore("nonsense")); assertNull(list(""""A","B"""").restore(null))
    }

    @Test fun `a bare number keeps the sign and the unit`() {
        for (c in cases("like").map(::words)) assertEquals("$c", c[2], UiSheet.like(c[0], c[1]))
    }

    @Test fun `a table is filtered by every word`() {
        val f = shared["filter"]!!; val rows = f.at("rows")!!.jsonArray.map(::words)
        for (c in f.at("cases")!!.jsonArray) assertEquals("$c", c.jsonArray[1].jsonArray.map { it.jsonPrimitive.int }, TableLogic.matching(rows, c.jsonArray[0].jsonPrimitive.content))
    }

    @Test fun `several questions go out as one answer`() {
        for (c in cases("picks")) {
            val root = read(c.at("layout")!!); assertTrue(UiAnswers.together(root))
            val picked = c.at("picked")!!.jsonObject.mapValues { (_, v) -> (v as JsonArray).map { it.jsonPrimitive.int }.toSet() }
            val answer = c.word("answer")
            assertEquals(answer, UiAnswers.picks(root, "e:0/choices", c.word("title"), picked))
            UiAnswers.readPicks(root, sent(answer, "e:0/choices")).forEach { (k, v) -> assertEquals(k, picked[k].orEmpty(), v) }
        }
    }

    @Test fun `a button sends the values that were set`() {
        for (c in cases("buttons")) {
            val root = read(c.at("layout")!!); val setters = UiAnswers.setters(root)
            val at = c.at("set")!!.jsonObject.mapValues { it.value.jsonPrimitive.double }
            val vars = UiPieces.vars(root.p, at - "size"); val answer = c.word("answer")
            assertEquals(c.word("name"), answer, UiAnswers.pressed(c.word("send"), "e:0/set", "Book", setters, at, vars))
            if ("```" in answer) { val back = UiAnswers.readSet(setters, sent(answer, "e:0/set")); setters.forEach { assertNotNull(it.name, back[it.name]); assertEquals(it.name, at[it.name] ?: it.first, back[it.name]!!, 0.0) } }
        }
    }

    @Test fun `the legend hides a series and never all of them`() {
        fun JsonElement.places() = jsonArray.map { it.jsonPrimitive.int }.toSet()
        for (c in shared["legend"]!!.at("cases")!!.jsonArray.map { it.jsonArray }) assertEquals("$c", c[3].places(), ChartAxis.hide(c[0].places(), c[1].jsonPrimitive.int, c[2].jsonPrimitive.int))
    }
}
