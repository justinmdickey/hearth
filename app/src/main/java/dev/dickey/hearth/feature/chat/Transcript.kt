package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.model.ImageData
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.asObj
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What the transcript shows. Keys are the merge identity: `<role>:<timestamp>`, tool steps by tool call id. */
sealed interface ChatItem { val key: String }

/** The earlier turns were replaced by [summary] (a compaction). */
data class CompactItem(override val key: String, val summary: String, val tokensBefore: Long?, val at: Long? = null) : ChatItem

/**
 * [automation] is the automation's name when this message came from one, not from the person. [entryId]: known once the server stored it.
 * [version] 2 and up: the person changed this message or tried it again; [before] names the [Rewind] that holds what stood here.
 */
data class UserItem(override val key: String, val text: String, val images: List<ImageData> = emptyList(), val queued: Boolean = false, val automation: String? = null, val failed: Boolean = false, val entryId: String? = null, val version: Int = 1, val before: String? = null) : ChatItem
/**
 * [stop] is the server's stop reason for the message this text came from ("stop" = the turn ended here, "toolUse" = more work follows,
 * "aborted" = the person stopped it); null when the server did not say. An item with no text, no error and stop "aborted" only marks the stop.
 * [server]: the server said this itself (how a ship ended, for one), not a model.
 * [model]: the model that wrote it, once the message is stored and says so.
 */
data class AssistantItem(override val key: String, val text: String, val streaming: Boolean = false, val error: String? = null, val automation: String? = null, val entryId: String? = null, val stop: String? = null, val server: Boolean = false, val model: dev.dickey.hearth.model.ModelRef? = null) : ChatItem {
    /** No words of its own: it only says the run was stopped here. */
    val stopMark: Boolean get() = stop == "aborted" && text.isBlank() && error == null
}

/** What a changed message took out of the chat: everything from the old message to the end, which stood at [at]. */
data class Rewind(val items: List<ChatItem>, val at: Int)

/** The next message of the person is version [version] of the one that marker [marker] took out. */
data class NextVersion(val marker: String, val version: Int)

/** A message sent while a run was busy: it waits in the queue row until the server's own entry for it arrives. */
data class WaitingSend(
    val n: Int, val text: String, val images: List<ImageData> = emptyList(),
    /** The id of the copy on the phone's disk ([KeptSend]) when this row stands for one: a stored message with the same words does not settle it. */
    val kept: String? = null,
) {
    /** What the server's queue calls it: a message of files alone goes by their names. */
    val words: String get() = text.trim().ifEmpty { ImageData.names(images) }
    fun isThis(said: String) = said.trim().let { it == text.trim() || it == words }
}

enum class StepKind { Search, Read, Thought, Tool }
enum class StepStatus { Running, Done, Failed, Stopped }

/** Live status for a subagent tool call, from the server's additive `subagent_status` pi.event frame. */
data class SubagentStatus(
    val callId: String,
    val description: String,
    val state: SubagentState,
    val elapsedMs: Long? = null,
    val step: String? = null,
    val result: String? = null,
    val error: String? = null,
)

enum class SubagentState { Queued, Running, Done, Failed }

data class StepItem(
    override val key: String,
    val kind: StepKind,
    val toolName: String,
    val input: String = "",
    val output: String? = null,
    val status: StepStatus = StepStatus.Running,
    val startedAt: Long? = null,
    val endedAt: Long? = null,
    /** This step gave Home another layout. */
    val layout: dev.dickey.hearth.feature.home.LayoutChange? = null,
    /** This step made a live card for this chat. */
    val card: dev.dickey.hearth.feature.live.MadeCard? = null,
) : ChatItem {
    /** A result whose call was never stored (older Claude Code chats): there is no name and no input to show. */
    val nameless: Boolean get() = kind == StepKind.Tool && (toolName.isBlank() || toolName == "tool") && input.isBlank()
}

/**
 * Seam for the later observability view (subagents, the actual work): one record per thing the agent did, in order.
 * v1 collects it and draws nothing from it.
 */
data class ActivityEvent(val at: Long, val kind: String, val label: String, val toolCallId: String? = null, val parentToolCallId: String? = null)

data class Transcript(
    val items: List<ChatItem> = emptyList(),
    val lastEntryId: String? = null,
    val running: Boolean = false,
    /** Texts the server holds in its queue (sent while a run was live). */
    val queued: List<String> = emptyList(),
    val activity: List<ActivityEvent> = emptyList(),
    /** Subagent cards keyed by tool call id. An absent entry means the plain step row renders instead. */
    val subagentStatuses: Map<String, SubagentStatus> = emptyMap(),
    /** Sent from here while a run was busy and not yet in the transcript: shown once, in the queue row. */
    val waiting: List<WaitingSend> = emptyList(),
    /** The chat was opened while a run was live, and no message has started since: live text that arrives now has lost its beginning. */
    val joinedLate: Boolean = false,
    /** The run paused while this many subagents still work in the background (Claude Code's `agent_settled.subagentsRunning`); it starts again by itself. */
    val subagentsLeft: Int = 0,
    /** Sent from here while a run was busy, then dropped by the server when the person pressed Stop (an older server): drawn "Not sent" with Retry, never as sent. */
    val unsent: List<WaitingSend> = emptyList(),
    /** Stop was pressed while messages waited and the server has not yet said what became of them: a settle keeps them in the queue row meanwhile. */
    val held: Boolean = false,
    /** Older versions, by the id of the marker that took them out (PROTOCOL.md "Change a message"). */
    val rewinds: Map<String, Rewind> = emptyMap(),
    /** Markers the server took back: they do not count. */
    val undone: Set<String> = emptySet(),
    val nextVersion: NextVersion? = null,
) {
    /**
     * What the queue row shows: the server's queue, plus what was sent from here and the server has not listed yet.
     * A text in both is one message, so it shows once.
     */
    fun queueTexts(): List<String> {
        val left = queued.toMutableList()
        val extra = waiting.filter { w -> val i = left.indexOfFirst(w::isThis); if (i >= 0) { left.removeAt(i); false } else true }
        return queued + extra.map { it.words }
    }

    fun withWaiting(n: Int, text: String, images: List<ImageData>) = copy(waiting = waiting + WaitingSend(n, text, images))
    fun withoutWaiting(n: Int) = copy(waiting = waiting.filterNot { it.n == n })

    fun withItem(item: ChatItem): Transcript {
        val i = items.indexOfFirst { it.key == item.key }
        return copy(items = if (i >= 0) items.toMutableList().also { it[i] = item } else items + item)
    }

    /** Replies that follow an automation's message belong to it, until the person speaks. */
    fun currentAutomation(): String? = (items.lastOrNull { it is UserItem && !it.key.startsWith("u:local:") } as? UserItem)?.automation

    fun without(prefix: String) = copy(items = items.filterNot { it.key.startsWith(prefix) })

    fun step(key: String): StepItem? = items.firstOrNull { it.key == key } as? StepItem

    /** Anything still "running" while no run is live was stopped, not lost. */
    fun settled(): Transcript = copy(
        running = false, joinedLate = false,
        // A message still waiting when the run ends was not lost: it becomes an ordinary echo until its entry arrives.
        items = items.map { if (it is StepItem && it.status == StepStatus.Running) it.copy(status = StepStatus.Stopped) else if (it is AssistantItem && it.streaming) it.copy(streaming = false) else it } +
            (if (queued.isEmpty() && !held) waiting.map { UserItem("u:local:${it.n}", it.text, it.images) } else emptyList()),
        waiting = if (queued.isEmpty() && !held) emptyList() else waiting,
    )

    /** Optimistic echo of what the user just sent; replaced by the real entry when it arrives. */
    fun withLocalUser(n: Int, text: String, images: List<ImageData>) = withItem(UserItem("u:local:$n", text, images))

    fun clear() = Transcript()
}

object TranscriptReducer {
    /** [settle] false keeps unfinished steps as they are: a saved copy does not know whether the run went on. */
    fun fromEntries(entries: List<JsonObject>, running: Boolean = false, settle: Boolean = true): Transcript {
        var t = Transcript()
        entries.forEach { t = applyEntry(t, it) }
        return if (running) t.copy(running = true) else if (settle) t.settled() else t
    }

    /** The text of a user message entry, or null when [entry] is something else. */
    fun userText(entry: JsonObject): String? {
        val m = entry.obj("message")?.takeIf { entry.str("type") == "message" && it.str("role") == "user" } ?: return null
        return blocks(m["content"]).filterIsInstance<Block.Text>().joinToString("\n") { it.text }
    }

    fun applyEntry(t: Transcript, entry: JsonObject, now: Long = System.currentTimeMillis()): Transcript {
        val id = entry.str("id")
        var out = t
        if (entry.str("type") == "message") entry.obj("message")?.let { out = applyMessage(out, it, entry.str("timestamp"), now, id) }
        if (entry.str("type") == "compaction" && id != null) out = out.withItem(CompactItem("c:$id", entry.str("summary").orEmpty(), entry.long("tokensBefore"), entry.str("timestamp")?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }))
        if (entry.str("type") == "custom") out = applyCustom(out, entry.str("customType"), id, entry.obj("data"))
        return if (id != null) out.copy(lastEntryId = id) else out
    }

    /** The marks around a changed message. Any other custom entry shows nothing. */
    private fun applyCustom(t: Transcript, type: String?, id: String?, data: JsonObject?): Transcript = when (type) {
        "hearth-rewind" -> {
            val from = data?.str("from")
            val at = if (from == null) -1 else t.items.indexOfFirst { it is UserItem && it.entryId == from }
            if (id == null || at < 0 || id in t.undone) t else {
                // What was typed here and is not stored yet belongs to no version.
                val (stay, gone) = t.items.drop(at).partition { it.key.startsWith("u:local:") }
                t.copy(items = t.items.take(at) + stay, rewinds = t.rewinds + (id to Rewind(gone, at)), nextVersion = NextVersion(id, (data?.long("version") ?: 2L).toInt().coerceAtLeast(2)))
            }
        }
        "hearth-rewind-undone" -> {
            val of = data?.str("of")
            val was = of?.let { t.rewinds[it] }
            if (of == null) t else if (was == null) t.copy(undone = t.undone + of) else t.copy(
                undone = t.undone + of, rewinds = t.rewinds - of, nextVersion = t.nextVersion?.takeIf { it.marker != of },
                items = t.items.take(was.at) + was.items + t.items.drop(was.at).map { if (it is UserItem && it.before == of) it.copy(version = 1, before = null) else it },
            )
        }
        else -> t
    }

    /** The server marks automation messages; we accept `automation: "Name"` or `source: "automation"` (+ `name`). */
    fun automationOf(m: JsonObject): String? =
        m.str("automation")?.takeIf { it.isNotBlank() } ?: if (m.str("source") == "automation") (m.str("automationName") ?: m.str("name") ?: "Automation") else null

    /** The server speaks for itself under its own provider name; no model wrote it. */
    private fun byServer(m: JsonObject) = m.str("provider") == "hearth"

    /** The provider and model a stored message names; null for the server's own words. */
    private fun writtenBy(m: JsonObject): dev.dickey.hearth.model.ModelRef? {
        val provider = m.str("provider")?.takeIf { it.isNotEmpty() && it != "hearth" } ?: return null
        return m.str("model")?.takeIf { it.isNotEmpty() }?.let { dev.dickey.hearth.model.ModelRef(provider, it) }
    }

    private val markerLine = Regex("""^\s*\[\[automation:([^\]\n]+)]]\s*\n?""")

    /** Live events may still carry the raw `[[automation:Name]]` first line; history has it stripped by the server. */
    fun stripMarker(text: String): Pair<String, String?> {
        val m = markerLine.find(text) ?: return text to null
        return text.removeRange(m.range).trimStart('\n') to m.groupValues[1].trim().ifBlank { null }
    }

    private fun stamp(message: JsonObject, entryTs: String?): String = message.long("timestamp")?.toString() ?: message.str("timestamp") ?: entryTs ?: "0"

    fun applyMessage(t0: Transcript, m: JsonObject, entryTs: String? = null, now: Long = System.currentTimeMillis(), entryId: String? = null): Transcript {
        val role = m.str("role") ?: return t0
        val ts = stamp(m, entryTs)
        var t = t0
        when (role) {
            "user" -> {
                val (text, images) = blocks(m["content"]).let { b -> b.filterIsInstance<Block.Text>().joinToString("\n") { it.text } to b.filterIsInstance<Block.Image>().map { ImageData(it.data, it.mime) } + dev.dickey.hearth.model.SentFile.ofMessage(m).map { ImageData.of(it) } }
                val local = t.items.indexOfFirst { it is UserItem && it.key.startsWith("u:local:") && (it.text == text || it.text.isBlank() && text.isNotBlank() && ImageData.names(it.images) == text.trim()) }
                val (clean, marked) = stripMarker(text)
                // The live message comes first and its stored entry after it, under the same key: what the first one learned stays.
                val old = t.items.firstOrNull { it.key == "u:$ts" } as? UserItem
                val next = if (old == null) t.nextVersion else null
                val item = UserItem("u:$ts", clean, images, automation = automationOf(m) ?: marked, entryId = entryId ?: old?.entryId, version = next?.version ?: old?.version ?: 1, before = next?.marker ?: old?.before)
                if (next != null) t = t.copy(nextVersion = null)
                // Sent while the run was busy: it leaves the queue row and lands here, where the assistant got it.
                val wait = if (local < 0) t.waiting.firstOrNull { it.isThis(text) } else null
                t = if (wait != null) t.withoutWaiting(wait.n).withItem(if (images.isEmpty()) item.copy(images = wait.images) else item)
                else if (local >= 0) t.copy(items = t.items.toMutableList().also { it[local] = if (images.isEmpty()) item.copy(images = (it[local] as UserItem).images) else item })
                else t.withItem(item)
                // Marked "Not sent" and here after all: it was sent.
                // (Not one that stands for a kept copy: the same words can be sent twice on purpose, so only the count of stored messages settles that.)
                t.unsent.firstOrNull { it.kept == null && it.isThis(text) }?.let { u -> t = t.copy(unsent = t.unsent.filterNot { it.n == u.n }) }
            }
            "assistant" -> {
                t = t.without("a:live").without("k:live").copy(joinedLate = false)
                val stop = m.str("stopReason"); val server = byServer(m)
                // The message was stored when its first tool began. When the others in it began is not known.
                var began = millis(entryTs)
                blocks(m["content"]).forEachIndexed { i, b ->
                    t = when (b) {
                        // Stored first and ended after that (Hearth's own engine): the id it was stored under stays.
                        is Block.Text -> if (b.text.isBlank()) t else t.withItem(AssistantItem("a:$ts:$i", b.text, automation = automationOf(m) ?: t.currentAutomation(), entryId = entryId ?: (t.items.firstOrNull { it.key == "a:$ts:$i" } as? AssistantItem)?.entryId, stop = stop, server = server, model = writtenBy(m)))
                        // Thinking with nothing in it (Claude Code keeps its own) would be an empty "Thought" row: left out.
                        is Block.Thinking -> if (b.text.isBlank()) t else t.withItem(StepItem("k:$ts:$i", StepKind.Thought, "thinking", output = b.text, status = StepStatus.Done))
                        is Block.Call -> {
                            val old = t.step("t:${b.id}")
                            t.withItem(old?.copy(input = b.args, toolName = b.name, kind = kindOf(b.name)) ?: StepItem("t:${b.id}", kindOf(b.name), b.name, input = b.args, startedAt = began))
                                .also { began = null }
                                .logActivity(now, "tool", b.name, b.id)
                        }
                        else -> t
                    }
                }
                val err = if (m.str("stopReason") == "error") (m.str("errorMessage") ?: "The model didn't answer") else null
                if (err != null) t = t.withItem(AssistantItem("a:$ts:err", "", error = err, server = server))
                if (stop == "aborted") t = t.withItem(AssistantItem("a:$ts:stop", "", stop = "aborted"))
            }
            "toolResult" -> {
                val id = m.str("toolCallId")
                if (id != null) {
                    val text = blocks(m["content"]).filterIsInstance<Block.Text>().joinToString("\n") { it.text }
                    val failed = m.bool("isError") == true
                    val base = t.step("t:$id") ?: StepItem("t:$id", kindOf(m.str("toolName").orEmpty()), m.str("toolName").orEmpty())
                    // Of the tools of one message only the last one's end says something: the others may have waited for each other.
                    val at = t.items.indexOfFirst { it.key == base.key }
                    val others = (t.items.getOrNull(at + 1) as? StepItem)?.let { it.kind != StepKind.Thought && it.startedAt == null } == true
                    t = t.withItem(base.copy(output = text, status = if (failed) StepStatus.Failed else StepStatus.Done, endedAt = base.endedAt ?: if (others) null else millis(entryTs),
                        layout = if (failed) null else dev.dickey.hearth.feature.home.LayoutLogic.change(m.obj("details")),
                        card = if (failed) null else dev.dickey.hearth.feature.live.ChatCardsLogic.made(m.obj("details"))))
                }
            }
        }
        return t
    }

    private fun millis(iso: String?): Long? = iso?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }

    private fun Transcript.logActivity(at: Long, kind: String, label: String, toolCallId: String?): Transcript =
        if (activity.any { it.toolCallId == toolCallId && it.kind == kind }) this else copy(activity = activity + ActivityEvent(at, kind, label, toolCallId))

    fun kindOf(tool: String) = when (tool) {
        "web_search" -> StepKind.Search
        "web_fetch" -> StepKind.Read
        "thinking" -> StepKind.Thought
        else -> StepKind.Tool
    }

    /** Live `pi.event` frames. Unknown events change nothing and never throw. */
    fun applyEvent(t: Transcript, event: JsonObject, now: Long = System.currentTimeMillis()): Transcript {
        return when (event.str("type")) {
            "agent_start" -> t.copy(running = true, joinedLate = false, subagentsLeft = 0)
            "agent_settled" -> t.settled().copy(subagentsLeft = (event.long("subagentsRunning") ?: 0L).toInt().coerceAtLeast(0))
            "entry_appended" -> event.obj("entry")?.let { applyEntry(t, it, now) } ?: t
            "message_end" -> event.obj("message")?.let { applyMessage(t, it, null, now) } ?: t
            "message_start" -> event.obj("message")?.let { seedLive(t, it) } ?: t
            "queue_update" -> t.copy(queued = (event.arr("steering").orEmpty() + event.arr("followUp").orEmpty()).mapNotNull { (it as? JsonPrimitive)?.content })
            "message_update" -> applyDelta(t, event.obj("assistantMessageEvent") ?: return t, now)
            "tool_execution_start" -> {
                val id = event.str("toolCallId") ?: return t
                val name = event.str("toolName").orEmpty()
                val old = t.step("t:$id")
                t.withItem((old ?: StepItem("t:$id", kindOf(name), name)).copy(
                    toolName = name.ifEmpty { old?.toolName.orEmpty() }, kind = kindOf(name.ifEmpty { old?.toolName.orEmpty() }),
                    input = event["args"]?.let { render(it) } ?: old?.input.orEmpty(), status = StepStatus.Running, startedAt = now,
                )).logActivity(now, "tool", name, id)
            }
            "tool_execution_update" -> {
                val id = event.str("toolCallId") ?: return t
                val old = t.step("t:$id") ?: return t
                t.withItem(old.copy(output = event["partialResult"]?.let { resultText(it) } ?: old.output))
            }
            "tool_execution_end" -> {
                val id = event.str("toolCallId") ?: return t
                val name = event.str("toolName").orEmpty()
                val old = t.step("t:$id") ?: StepItem("t:$id", kindOf(name), name)
                t.withItem(old.copy(output = event["result"]?.let { resultText(it) } ?: old.output, status = if (event.bool("isError") == true) StepStatus.Failed else StepStatus.Done, endedAt = now,
                    layout = if (event.bool("isError") == true) null else dev.dickey.hearth.feature.home.LayoutLogic.change(event.obj("result")?.obj("details")),
                    card = if (event.bool("isError") == true) null else dev.dickey.hearth.feature.live.ChatCardsLogic.made(event.obj("result")?.obj("details"))))
            }
            "subagent_status" -> applySubagentStatus(t, event)
            else -> t
        }
    }

    /**
     * Additive live frame `{sessionId, callId, description, state, elapsedMs, step?, result?, error?}`.
     * Unknown state or a missing callId/description drops any stored status, so the plain step row renders.
     */
    private fun applySubagentStatus(t: Transcript, event: JsonObject): Transcript {
        val callId = event.str("callId")?.trim().orEmpty()
        if (callId.isEmpty()) return t
        val state = when (event.str("state")) {
            "queued" -> SubagentState.Queued
            "running" -> SubagentState.Running
            "done" -> SubagentState.Done
            "failed" -> SubagentState.Failed
            else -> null
        } ?: return t.copy(subagentStatuses = t.subagentStatuses - callId)
        val description = event.str("description")?.trim().orEmpty()
        if (description.isEmpty()) return t.copy(subagentStatuses = t.subagentStatuses - callId)
        fun opt(k: String): String? = event.str(k)?.trim()?.takeIf { it.isNotEmpty() }
        return t.copy(subagentStatuses = t.subagentStatuses + (callId to SubagentStatus(callId, description, state, event.long("elapsedMs"), opt("step"), opt("result"), opt("error"))))
    }

    /**
     * The start of a streamed assistant message. Hearth's own engine sends the text it already has here and only what is added
     * after it as deltas, so the live text starts from this. An empty start (pi, Claude Code) changes nothing.
     */
    private fun seedLive(t0: Transcript, m: JsonObject): Transcript {
        if (m.str("role") != "assistant") return t0
        // Hearth's own engine stores a finished message first and then says once more that it starts and ends: it is here already.
        if (m["timestamp"] != null && stamp(m, null).let { ts -> t0.items.any { it is AssistantItem && it.key.startsWith("a:$ts:") } }) return t0
        val texts = blocks(m["content"]).mapIndexedNotNull { i, b -> (b as? Block.Text)?.takeIf { it.text.isNotEmpty() }?.let { i to it.text } }
        var t = t0.without("a:live").without("k:live").copy(joinedLate = false)
        texts.forEach { (i, text) -> t = t.withItem(AssistantItem("a:live:$i", text, streaming = true, automation = t.currentAutomation(), server = byServer(m))) }
        return t
    }

    /** Put in front of live text whose beginning was sent before this phone was listening. */
    const val MISSED_START = "… "

    private fun applyDelta(t: Transcript, e: JsonObject, now: Long): Transcript {
        val idx = e.long("contentIndex") ?: 0
        return when (e.str("type")) {
            "text_start" -> t.withItem(AssistantItem("a:live:$idx", "", streaming = true, automation = t.currentAutomation())).copy(joinedLate = false)
            "text_delta" -> {
                val key = "a:live:$idx"
                val cur = t.items.firstOrNull { it.key == key } as? AssistantItem
                // No start was seen for this text: the chat was opened in the middle of it. Say so; the whole text replaces it when the message ends.
                t.withItem(AssistantItem(key, (cur?.text ?: if (t.joinedLate) MISSED_START else "") + e.str("delta").orEmpty(), streaming = true, automation = cur?.automation ?: t.currentAutomation(), server = cur?.server == true))
            }
            "thinking_start", "thinking_delta" -> {
                val key = "k:live:$idx"
                val cur = t.step(key)
                t.withItem((cur ?: StepItem(key, StepKind.Thought, "thinking", startedAt = now)).copy(output = (cur?.output.orEmpty()) + e.str("delta").orEmpty()))
            }
            // toolcall_* deltas are ignored: the step is created by the finished message or by tool_execution_start, so it sits after its text
            else -> t
        }
    }

    // ---- content parsing ----

    sealed interface Block {
        data class Text(val text: String) : Block
        data class Thinking(val text: String) : Block
        data class Image(val data: String, val mime: String) : Block
        data class Call(val id: String, val name: String, val args: String) : Block
        data object Other : Block
    }

    fun blocks(content: JsonElement?): List<Block> = when (content) {
        null, JsonNull -> emptyList()
        is JsonPrimitive -> listOf(Block.Text(content.content))
        is JsonArray -> content.map { el ->
            val o = el.asObj() ?: return@map Block.Other
            when (o.str("type")) {
                "text" -> Block.Text(o.str("text").orEmpty())
                "thinking" -> Block.Thinking(o.str("thinking") ?: o.str("text").orEmpty())
                "image" -> Block.Image(o.str("data").orEmpty(), o.str("mimeType") ?: "image/jpeg")
                "toolCall" -> Block.Call(o.str("id").orEmpty(), o.str("name").orEmpty(), o["arguments"]?.let { render(it) }.orEmpty())
                else -> Block.Other
            }
        }
        else -> emptyList()
    }

    private fun resultText(el: JsonElement): String {
        val o = el.asObj()
        val content = o?.get("content")
        if (content != null) {
            val text = blocks(content).filterIsInstance<Block.Text>().joinToString("\n") { it.text }
            if (text.isNotEmpty()) return text
        }
        return render(el)
    }

    private fun render(el: JsonElement): String = if (el is JsonPrimitive) el.content else el.toString()
}

/** The one-line phrase for a step: verb phrase, then the thing it acted on. */
object StepText {
    fun title(s: StepItem): String = StepsLogic.title(s)

    private fun subject(s: StepItem): String? {
        val args = dev.dickey.hearth.net.parseObject(s.input)
        return when (s.kind) {
            StepKind.Search -> args?.str("query") ?: args?.str("q")
            StepKind.Read -> (args?.str("url"))?.substringAfter("://")?.substringBefore('/')?.removePrefix("www.")
            else -> null
        }?.take(60)
    }

    /**
     * The same step as one plain-English phrase for the home-screen widgets (issue #4): no raw tool names, no markup.
     * Known tools get a real verb; anything unknown falls back to its name with underscores turned into spaces.
     */
    fun plain(s: StepItem): String {
        val subj = subject(s)
        return when (s.kind) {
            StepKind.Search -> if (subj != null) "Looking up $subj" else "Searching the web"
            StepKind.Read -> if (s.toolName == "web_fetch") (if (subj != null) "Reading $subj" else "Opening a page") else "Reading a file"
            StepKind.Thought -> "Thinking"
            StepKind.Tool -> when (s.toolName) {
                "bash", "shell", "exec" -> "Running a command"
                "read" -> "Reading a file"
                "edit", "write", "multiedit", "patch" -> "Editing a file"
                "web_search" -> "Searching the web"
                "web_fetch" -> "Opening a page"
                "list", "ls", "glob", "grep", "find" -> "Looking around"
                else -> s.toolName.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }.take(40)
            }
        }
    }

    fun elapsed(s: StepItem, now: Long): String? {
        val start = s.startedAt ?: return null
        val sec = ((now - start) / 1000).coerceAtLeast(0)
        return if (sec < 60) "${sec} s" else "${sec / 60} min"
    }
}
