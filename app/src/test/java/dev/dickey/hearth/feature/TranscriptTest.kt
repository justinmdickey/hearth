package dev.dickey.hearth.feature

import dev.dickey.hearth.FakePiHost
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.CompactItem
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.StepKind
import dev.dickey.hearth.feature.chat.StepStatus
import dev.dickey.hearth.feature.chat.StepText
import dev.dickey.hearth.feature.chat.Transcript
import dev.dickey.hearth.feature.chat.TranscriptReducer
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.net.parseObject
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptTest {
    private val fx = FakePiHost()
    private val entries = fx.fixture("entries-search.json")
    private val events = fx.fixture("events-stream.json")

    @Test fun `entries become user, step and assistant items in order`() {
        val t = TranscriptReducer.fromEntries(entries)
        assertEquals(listOf("u:1764579600000", "k:1764579602000:0", "t:call_1", "a:1764579607000:0"), t.items.map { it.key })
        val step = t.step("t:call_1")!!
        assertEquals(StepKind.Search, step.kind); assertEquals(StepStatus.Done, step.status)
        assertEquals("1. Bin days: Thursday", step.output)
        assertEquals("e4", t.lastEntryId)
        assertFalse(t.running)
    }

    @Test fun `step text is a verb phrase with the subject`() {
        val t = TranscriptReducer.fromEntries(entries)
        assertEquals("Searched the web · bin collection day example council", StepText.title(t.step("t:call_1")!!))
        assertEquals("Thought", StepText.title(t.items[1] as StepItem))
    }

    @Test fun `streaming events build the reply and the tool step live`() {
        var t = Transcript()
        events.take(4).forEach { t = TranscriptReducer.applyEvent(t, it) }
        assertTrue(t.running)
        val live = t.items.single() as AssistantItem
        assertEquals("Looking ", live.text); assertTrue(live.streaming)
        t = TranscriptReducer.applyEvent(t, events[4])
        events.drop(5).take(2).forEach { t = TranscriptReducer.applyEvent(t, it, now = 1000) }
        assertEquals("Looking into it.", (t.items.first() as AssistantItem).text)
        assertFalse((t.items.first() as AssistantItem).streaming)
        assertEquals(StepStatus.Running, t.step("t:call_9")!!.status)
        assertEquals(1000L, t.step("t:call_9")!!.startedAt)
        assertEquals("Reading example.org", StepText.title(t.step("t:call_9")!!)); assertEquals("Read example.org", StepText.title(t.step("t:call_9")!!.copy(status = StepStatus.Done)))
        events.drop(7).forEach { t = TranscriptReducer.applyEvent(t, it, now = 5000) }
        assertEquals(StepStatus.Done, t.step("t:call_9")!!.status)
        assertEquals("page text", t.step("t:call_9")!!.output)
        assertFalse(t.running)
        assertTrue(t.items.last().let { it is AssistantItem && it.text == "Done." })
    }

    @Test fun `an entry that restates a streamed message merges, it does not duplicate`() {
        var t = Transcript()
        events.forEach { t = TranscriptReducer.applyEvent(t, it) }
        val before = t.items.size
        val entry = parseObject("""{"type":"entry_appended","entry":{"type":"message","id":"x9","message":{"role":"assistant","timestamp":1764579710000,"content":[{"type":"text","text":"Done."}]}}}""")!!
        t = TranscriptReducer.applyEvent(t, entry)
        assertEquals(before, t.items.size); assertEquals("x9", t.lastEntryId)
    }

    @Test fun `the local echo is replaced by the real user entry`() {
        var t = Transcript().withLocalUser(1, "hi", emptyList())
        val e = parseObject("""{"type":"message","id":"u1","message":{"role":"user","timestamp":5,"content":[{"type":"text","text":"hi"}]}}""")!!
        t = TranscriptReducer.applyEntry(t, e)
        assertEquals(listOf("u:5"), t.items.map { it.key })
        assertEquals("u1", t.lastEntryId)
    }

    @Test fun `the echo keeps its photo when the server entry has none`() {
        val img = ImageData("AAAA", "image/jpeg")
        var t = Transcript().withLocalUser(1, "look", listOf(img))
        val e = parseObject("""{"type":"message","id":"u1","message":{"role":"user","timestamp":5,"content":[{"type":"text","text":"look"}]}}""")!!
        t = TranscriptReducer.applyEntry(t, e)
        assertEquals(listOf(img), (t.items.single() as UserItem).images)
    }

    @Test fun `a failed model call shows one error line`() {
        val e = parseObject("""{"type":"message","id":"a","message":{"role":"assistant","timestamp":9,"stopReason":"error","content":[]}}""")!!
        val t = TranscriptReducer.applyEntry(Transcript(), e)
        assertEquals("The model didn't answer", (t.items.single() as AssistantItem).error)
    }

    @Test fun `unknown events and entries never throw and change nothing`() {
        val t = Transcript()
        assertEquals(t, TranscriptReducer.applyEvent(t, parseObject("""{"type":"something_new","x":1}""")!!))
        assertEquals(t, TranscriptReducer.applyEvent(t, parseObject("""{"type":"message_update","assistantMessageEvent":{"type":"future_kind"}}""")!!))
        val u = TranscriptReducer.applyEntry(t, parseObject("""{"type":"mystery","id":"m1"}""")!!)
        assertEquals("m1", u.lastEntryId); assertTrue(u.items.isEmpty())
    }

    @Test fun `steps left running when no run is live become stopped, not lost`() {
        val t = TranscriptReducer.applyEvent(Transcript(), events[6]).settled()
        assertEquals(StepStatus.Stopped, t.step("t:call_9")!!.status)
    }

    @Test fun `queue_update lists what the server holds`() {
        val t = TranscriptReducer.applyEvent(Transcript(), parseObject("""{"type":"queue_update","steering":["one"],"followUp":["two"]}""")!!)
        assertEquals(listOf("one", "two"), t.queued)
    }

    @Test fun `activity log records the tool calls for the later observability view`() {
        val t = TranscriptReducer.fromEntries(entries)
        assertEquals(listOf("web_search"), t.activity.map { it.label }); assertEquals("call_1", t.activity.single().toolCallId)
    }

    @Test fun `a tool error is a failed step`() {
        val e = parseObject("""{"type":"message","id":"r","message":{"role":"toolResult","toolCallId":"c","toolName":"web_fetch","isError":true,"timestamp":2,"content":[{"type":"text","text":"boom"}]}}""")!!
        assertEquals(StepStatus.Failed, TranscriptReducer.applyEntry(Transcript(), e).step("t:c")!!.status)
    }

    @Test fun `automation messages are marked, and the reply that follows carries the mark until the person speaks`() {
        val entries = listOf(
            """{"type":"message","id":"e1","message":{"role":"user","timestamp":1,"automation":"Morning check","content":"run"}}""",
            """{"type":"message","id":"e2","message":{"role":"assistant","timestamp":2,"content":[{"type":"text","text":"Two meetings."}]}}""",
            """{"type":"message","id":"e3","message":{"role":"user","timestamp":3,"content":"thanks"}}""",
            """{"type":"message","id":"e4","message":{"role":"assistant","timestamp":4,"content":[{"type":"text","text":"Welcome."}]}}""",
        ).map { dev.dickey.hearth.net.parseObject(it)!! }
        val items = TranscriptReducer.fromEntries(entries).items
        assertEquals("Morning check", (items[0] as UserItem).automation)
        assertEquals("Morning check", (items[1] as AssistantItem).automation)
        assertEquals(null, (items[3] as AssistantItem).automation)
    }

    @Test fun `a compaction entry becomes a marker with its summary`() {
        val e = dev.dickey.hearth.net.parseObject("""{"type":"compaction","id":"e9","summary":"Plans so far.","tokensBefore":48000}""")!!
        val t = TranscriptReducer.fromEntries(listOf(e))
        assertEquals(CompactItem("c:e9", "Plans so far.", 48000), t.items.single()); assertEquals("e9", t.lastEntryId)
    }
}
