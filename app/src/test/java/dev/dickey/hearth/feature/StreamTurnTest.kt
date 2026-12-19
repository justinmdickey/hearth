package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** A whole realistic turn: thinking, a write tool call, its result, then the answer streamed in coarse chunks, with the frames the daemon really sends. */
class StreamTurnTest {
    private fun o(s: String) = Json.parseToJsonElement(s) as JsonObject
    private fun upd(e: String) = o("""{"type":"message_update","assistantMessageEvent":$e}""")
    private val chunks = listOf("A", " focus timer built as a fire — 25 minutes, and the coals glow", " brighter and throw more sparks as the time burns down. Hold the co", "als to stoke them, and it flares when you finish. Your ember bran", "ding, doing something useful.")

    private fun turn(): List<JsonObject> = buildList {
        add(o("""{"type":"agent_start"}"""))
        add(o("""{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        add(upd("""{"type":"thinking_start","contentIndex":0}""")); add(upd("""{"type":"thinking_delta","contentIndex":0,"delta":"Let me build it."}"""))
        add(upd("""{"type":"thinking_end","contentIndex":0}"""))
        add(upd("""{"type":"toolcall_start","contentIndex":1}""")); add(upd("""{"type":"toolcall_delta","contentIndex":1,"delta":"{\"path\""}""")); add(upd("""{"type":"toolcall_end","contentIndex":1}"""))
        add(o("""{"type":"message_end","message":{"role":"assistant","timestamp":1000,"content":[{"type":"thinking","thinking":"Let me build it."},{"type":"toolCall","id":"c1","name":"write","arguments":{"path":"a.html"}}]}}"""))
        add(o("""{"type":"tool_execution_start","toolCallId":"c1","toolName":"write","args":{"path":"a.html"}}"""))
        add(o("""{"type":"tool_execution_end","toolCallId":"c1","toolName":"write","result":{"content":[{"type":"text","text":"ok"}]}}"""))
        add(o("""{"type":"message_end","message":{"role":"toolResult","timestamp":1001,"toolCallId":"c1","toolName":"write","content":[{"type":"text","text":"ok"}]}}"""))
        add(o("""{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        add(upd("""{"type":"text_start","contentIndex":0}"""))
        chunks.forEach { add(upd("""{"type":"text_delta","contentIndex":0,"delta":${kotlinx.serialization.json.JsonPrimitive(it)}}""")) }
    }

    private fun run(frames: List<JsonObject>): Transcript { var t = Transcript(); frames.forEach { t = TranscriptReducer.applyEvent(t, it) }; return t }
    private fun answer(t: Transcript) = t.items.filterIsInstance<AssistantItem>().last().text

    @Test fun `a streamed answer after thinking and a tool call has each chunk once`() {
        assertEquals(chunks.joinToString(""), answer(run(turn())))
    }
}
