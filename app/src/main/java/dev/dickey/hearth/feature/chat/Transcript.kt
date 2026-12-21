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

/** [automation] is the automation's name when this message came from one, not from the person. */
data class UserItem(override val key: String, val text: String, val images: List<ImageData> = emptyList(), val queued: Boolean = false, val automation: String? = null, val failed: Boolean = false) : ChatItem
data class AssistantItem(override val key: String, val text: String, val streaming: Boolean = false, val error: String? = null, val automation: String? = null, val entryId: String? = null) : ChatItem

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
) : ChatItem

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
) {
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
        running = false,
        items = items.map { if (it is StepItem && it.status == StepStatus.Running) it.copy(status = StepStatus.Stopped) else if (it is AssistantItem && it.streaming) it.copy(streaming = false) else it },
    )

    /** Optimistic echo of what the user just sent; replaced by the real entry when it arrives. */
    fun withLocalUser(n: Int, text: String, images: List<ImageData>) = withItem(UserItem("u:local:$n", text, images))

    fun clear() = Transcript()
}

object TranscriptReducer {
    fun fromEntries(entries: List<JsonObject>, running: Boolean = false): Transcript {
        var t = Transcript()
        entries.forEach { t = applyEntry(t, it) }
        return if (running) t.copy(running = true) else t.settled()
    }

    fun applyEntry(t: Transcript, entry: JsonObject, now: Long = System.currentTimeMillis()): Transcript {
        val id = entry.str("id")
        var out = t
        if (entry.str("type") == "message") entry.obj("message")?.let { out = applyMessage(out, it, entry.str("timestamp"), now, id) }
        if (entry.str("type") == "compaction" && id != null) out = out.withItem(CompactItem("c:$id", entry.str("summary").orEmpty(), entry.long("tokensBefore"), entry.str("timestamp")?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }))
        return if (id != null) out.copy(lastEntryId = id) else out
    }

    /** The server marks automation messages; we accept `automation: "Name"` or `source: "automation"` (+ `name`). */
    fun automationOf(m: JsonObject): String? =
        m.str("automation")?.takeIf { it.isNotBlank() } ?: if (m.str("source") == "automation") (m.str("automationName") ?: m.str("name") ?: "Automation") else null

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
                val (text, images) = blocks(m["content"]).let { b -> b.filterIsInstance<Block.Text>().joinToString("\n") { it.text } to b.filterIsInstance<Block.Image>().map { ImageData(it.data, it.mime) } }
                val local = t.items.indexOfFirst { it is UserItem && it.key.startsWith("u:local:") && it.text == text }
                val (clean, marked) = stripMarker(text)
                val item = UserItem("u:$ts", clean, images, automation = automationOf(m) ?: marked)
                t = if (local >= 0) t.copy(items = t.items.toMutableList().also { it[local] = if (images.isEmpty()) item.copy(images = (it[local] as UserItem).images) else item })
                else t.withItem(item)
            }
            "assistant" -> {
                t = t.without("a:live").without("k:live")
                blocks(m["content"]).forEachIndexed { i, b ->
                    t = when (b) {
                        is Block.Text -> if (b.text.isBlank()) t else t.withItem(AssistantItem("a:$ts:$i", b.text, automation = automationOf(m) ?: t.currentAutomation(), entryId = entryId))
                        is Block.Thinking -> t.withItem(StepItem("k:$ts:$i", StepKind.Thought, "thinking", output = b.text, status = StepStatus.Done))
                        is Block.Call -> {
                            val old = t.step("t:${b.id}")
                            t.withItem(old?.copy(input = b.args, toolName = b.name, kind = kindOf(b.name)) ?: StepItem("t:${b.id}", kindOf(b.name), b.name, input = b.args, startedAt = null))
                                .logActivity(now, "tool", b.name, b.id)
                        }
                        else -> t
                    }
                }
                val err = if (m.str("stopReason") == "error") (m.str("errorMessage") ?: "The model didn't answer") else null
                if (err != null) t = t.withItem(AssistantItem("a:$ts:err", "", error = err))
            }
            "toolResult" -> {
                val id = m.str("toolCallId")
                if (id != null) {
                    val text = blocks(m["content"]).filterIsInstance<Block.Text>().joinToString("\n") { it.text }
                    val failed = m.bool("isError") == true
                    val base = t.step("t:$id") ?: StepItem("t:$id", kindOf(m.str("toolName").orEmpty()), m.str("toolName").orEmpty())
                    t = t.withItem(base.copy(output = text, status = if (failed) StepStatus.Failed else StepStatus.Done))
                }
            }
        }
        return t
    }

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
            "agent_start" -> t.copy(running = true)
            "agent_settled" -> t.settled()
            "entry_appended" -> event.obj("entry")?.let { applyEntry(t, it, now) } ?: t
            "message_end" -> event.obj("message")?.let { applyMessage(t, it, null, now) } ?: t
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
                t.withItem(old.copy(output = event["result"]?.let { resultText(it) } ?: old.output, status = if (event.bool("isError") == true) StepStatus.Failed else StepStatus.Done, endedAt = now))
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

    private fun applyDelta(t: Transcript, e: JsonObject, now: Long): Transcript {
        val idx = e.long("contentIndex") ?: 0
        return when (e.str("type")) {
            "text_start" -> t.withItem(AssistantItem("a:live:$idx", "", streaming = true, automation = t.currentAutomation()))
            "text_delta" -> {
                val key = "a:live:$idx"
                val cur = t.items.firstOrNull { it.key == key } as? AssistantItem
                t.withItem(AssistantItem(key, (cur?.text.orEmpty()) + e.str("delta").orEmpty(), streaming = true, automation = cur?.automation ?: t.currentAutomation()))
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
    fun title(s: StepItem): String {
        val subject = subject(s)
        val running = s.status == StepStatus.Running
        return when (s.kind) {
            StepKind.Search -> (if (running) "Searching" else "Searched") + (subject?.let { " · $it" } ?: "")
            StepKind.Read -> (if (running) "Reading" else "Read") + (subject?.let { " · $it" } ?: "")
            StepKind.Thought -> if (running) "Thinking" else "Thought"
            StepKind.Tool -> (if (running) "Using " else "Used ") + s.toolName.replace('_', ' ')
        }
    }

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
