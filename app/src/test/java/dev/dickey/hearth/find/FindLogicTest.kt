package dev.dickey.hearth.find

import dev.dickey.hearth.feature.chat.FindLogic
import dev.dickey.hearth.feature.chat.FindWords
import dev.dickey.hearth.net.HJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** Find in chat against the fixture the desktop reads too (docs/fixtures/find-in-chat.json). */
class FindLogicTest {
    private val fixture = HJson.parseToJsonElement(listOf("docs/fixtures/find-in-chat.json", "../docs/fixtures/find-in-chat.json").map(::File).first { it.exists() }.readText()) as JsonObject
    private fun cases(k: String) = (fixture[k] as JsonArray).map { it as JsonObject }
    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun list(e: Any?) = (e as JsonArray).map { (it as JsonPrimitive).content }
    private fun marked(text: String, at: List<IntRange>): String {
        val out = StringBuilder(); var from = 0
        at.forEach { r -> out.append(text, from, r.first).append('⟦').append(text, r.first, r.last + 1).append('⟧'); from = r.last + 1 }
        return out.append(text.substring(from)).toString()
    }

    @Test fun the_same_words_are_found() = cases("marks").forEach { c ->
        val text = c.str("text")!!
        assertEquals(c.str("name"), c.str("marked"), marked(text, FindLogic.Query(c.str("query")!!).ranges(text)))
    }

    @Test fun it_walks_from_the_newest_to_the_oldest() = cases("walks").forEach { w ->
        val q = FindLogic.Query(w.str("query")!!)
        var found = FindLogic.Found()
        (w["steps"] as JsonArray).map { it as JsonObject }.forEachIndexed { i, s ->
            found = when (s.str("do")) {
                "up" -> found.up()
                "down" -> found.down()
                else -> FindLogic.search((s["rows"] as JsonArray).map { r -> FindLogic.Line(((r as JsonArray)[0] as JsonPrimitive).content, list(r[1])) }, q, found)
            }
            val older = when (s.str("more")) { "searching" -> FindLogic.Older.Searching; null -> FindLogic.Older.Done; "saved" -> FindLogic.Older.Saved; else -> FindLogic.Older.Failed }
            assertEquals("${w.str("name")}, step $i", s.str("line"), FindLogic.line(q, found, older))
            assertEquals("${w.str("name")}, step $i", (s["at"] as? JsonArray)?.let(::list), found.current?.let { listOf(it.key, "${it.piece}", "${it.nth}") })
        }
    }

    @Test fun a_match_is_found_among_what_is_drawn() = cases("drawn").forEach { c ->
        val q = FindLogic.Query(c.str("query")!!); val drawn = list(c["drawn"]); val at = (c["at"] as JsonArray).map { (it as JsonPrimitive).int }
        val got = FindLogic.locate(list(c["pieces"]), FindLogic.Match("", at[0], at[1]), q, drawn)
        val want = c["found"] as? JsonArray
        if (want == null) assertNull(c.str("name"), got) else assertEquals(c.str("name"), list(want), got?.let { listOf("${it.index}", marked(drawn[it.index], listOf(it.range))) })
    }

    @Test fun what_an_answer_says() = cases("words").forEach { c -> assertEquals(c.str("name"), list(c["words"]), FindWords.answer(c.str("answer")!!)) }
}
