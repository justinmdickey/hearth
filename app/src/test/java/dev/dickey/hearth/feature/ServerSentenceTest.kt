package dev.dickey.hearth.feature

import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the server says itself in a chat (provider "hearth") is told apart from what a model wrote: from the history, and live. */
class ServerSentenceTest {
    private fun o(s: String) = Json.parseToJsonElement(s) as JsonObject
    private fun message(provider: String?, text: String = "Shipped 1.4.0.", ts: Int = 1000) =
        """{"role":"assistant",${provider?.let { "\"provider\":\"$it\",\"model\":\"server\"," } ?: ""}"timestamp":$ts,"stopReason":"stop","content":[{"type":"text","text":"$text"}]}"""
    private fun said(t: Transcript) = t.items.filterIsInstance<AssistantItem>().last()

    @Test fun `from the history`() {
        fun entry(provider: String?) = said(TranscriptReducer.applyEntry(Transcript(), o("""{"type":"message","id":"e1","message":${message(provider)}}""")))
        assertTrue(entry("hearth").server); assertEquals("Shipped 1.4.0.", entry("hearth").text)
        assertFalse(entry("some-gateway").server); assertFalse("an older server names nobody", entry(null).server)
    }

    @Test fun `live, from its first words on`() {
        val start = TranscriptReducer.applyEvent(Transcript(), o("""{"type":"message_start","message":${message("hearth", "Shipped")}}"""))
        assertTrue(said(start).server)
        val more = TranscriptReducer.applyEvent(start, o("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","contentIndex":0,"delta":" 1.4.0."}}"""))
        assertTrue(said(more).server); assertEquals("Shipped 1.4.0.", said(more).text)
        val end = TranscriptReducer.applyEvent(more, o("""{"type":"message_end","message":${message("hearth")}}"""))
        assertEquals(1, end.items.filterIsInstance<AssistantItem>().size); assertTrue(said(end).server)
    }

    @Test fun `the model's next reply is a model's again`() {
        var t = TranscriptReducer.applyEvent(Transcript(), o("""{"type":"message_end","message":${message("hearth")}}"""))
        t = TranscriptReducer.applyEvent(t, o("""{"type":"message_end","message":${message("some-gateway", "Next up is the menu.", 2000)}}"""))
        assertEquals(listOf(true, false), t.items.filterIsInstance<AssistantItem>().map { it.server })
    }
}
