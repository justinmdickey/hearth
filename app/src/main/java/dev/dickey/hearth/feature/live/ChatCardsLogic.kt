package dev.dickey.hearth.feature.live

import dev.dickey.hearth.feature.chat.ApprovalText
import dev.dickey.hearth.feature.chat.AssistantItem
import dev.dickey.hearth.feature.chat.ChatItem
import dev.dickey.hearth.feature.chat.CompactItem
import dev.dickey.hearth.feature.chat.DetailsBlock
import dev.dickey.hearth.feature.chat.Markdown
import dev.dickey.hearth.feature.chat.MdBlock
import dev.dickey.hearth.feature.chat.StepItem
import dev.dickey.hearth.feature.chat.UiBlock
import dev.dickey.hearth.feature.chat.UserItem
import dev.dickey.hearth.feature.home.LayoutLogic
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneId

/** A live card of a chat with its values of now. [live] null: a state this version does not know, drawn as the server wrote it. [home], [page]: where it can be kept. */
data class ChatCard(val id: String, val title: String, val ui: UiBlock, val source: JsonObject, val live: Live?, val home: Boolean, val page: Boolean)

/** What a step of the assistant left: the live card [id] of this chat. */
data class MadeCard(val id: String, val title: String)

/**
 * Live cards inside an answer (PROTOCOL.md "Live cards in a chat"). The answer has an ordinary `ui` block with the card's id in `live`;
 * what is drawn there is the card, as long as this chat has one with that id. The desktop app is tested against the same file.
 */
object ChatCardsLogic {
    const val KEEP_HOME = "Keep on Home"
    const val KEEP_PAGE = "Keep on this page"
    const val KEPT_HOME = "Kept on Home"
    const val KEPT_PAGE = "Kept on this project\u2019s page"
    /** The question stands in the chat, like any other. */
    const val ASKING = "Needs your approval in this chat"
    const val NOT_KEPT = "The card could not be kept"
    const val CHANGED_SINCE = "It has changed again since then"
    const val SWITCH_ON = "Switch on"
    const val SWITCH_OFF = "Switch off"
    const val GONE = "This live card is no longer kept"

    /** Null: it is gone, or nothing of it can be drawn. The block stands there as it was written then. */
    fun card(o: JsonObject): ChatCard? {
        val whole = o.obj("ui") ?: return null
        if (o.obj("live")?.str("state") == "removed") return null
        val c = try { LayoutLogic.card(o) } catch (_: Exception) { null } catch (_: StackOverflowError) { null } ?: return null
        val inner = if (c.live == null) whole else whole.arr("children")?.firstOrNull() as? JsonObject ?: return null
        return ChatCard(c.id, c.title, c.ui, inner, c.live, o.obj("keep")?.bool("home") == true, o.obj("keep")?.bool("page") == true)
    }

    /** The words under it. In a chat only the server tells that its project is archived. */
    fun line(l: Live, now: Long, connected: Boolean): LiveLine = LiveLogic.line(l, now, connected, rests = l.reason == LiveReason.Archived)

    /** `details` of the tool's result. */
    fun made(details: JsonObject?): MadeCard? {
        if (details?.str("kind") != "live_card") return null
        return MadeCard(details.str("id")?.takeIf { it.isNotEmpty() } ?: return null, details.str("title")?.let(ApprovalText::visible)?.trim().orEmpty())
    }

    /** The card a block of an answer names, if any. */
    fun idOf(b: UiBlock): String? = b.root.s("live")?.takeIf { it.isNotEmpty() }

    private val SAYS = Regex("\"live\"|\\blive=")
    /** Quick: could [text] have the block of a live card? */
    fun mentions(text: String): Boolean = "```" in text && SAYS.containsMatchIn(text) || "~~~" in text && SAYS.containsMatchIn(text)

    /** Is there anything here to ask the server for? */
    fun any(items: List<ChatItem>): Boolean = items.any { it is AssistantItem && mentions(it.text) || it is StepItem && it.card != null }

    private fun ids(text: String): Set<String> {
        if (!mentions(text)) return emptySet()
        val out = HashSet<String>()
        fun walk(all: List<MdBlock>) { for (b in all) if (b is UiBlock) idOf(b)?.let { out += it } else if (b is DetailsBlock) walk(Markdown.parse(b.body, inDetails = true)) }
        walk(Markdown.parse(text))
        return out
    }

    /**
     * The cards the assistant made and forgot to put into its answer, by the step that made them: each once, at its last step. A turn
     * that still goes on ([going], or a saved copy that ends before the answer) may yet do it. One that was made again later in the
     * turn, under the same title, was not forgotten.
     */
    fun loose(items: List<ChatItem>, going: Boolean, stale: Boolean): Map<String, MadeCard> {
        if (items.none { it is StepItem && it.card != null }) return emptyMap()
        val out = HashMap<String, MadeCard>()
        var a = 0
        while (a < items.size) {
            var b = a
            while (b < items.size && (b == a || (items[b] !is UserItem && items[b] !is CompactItem))) b++
            val turn = items.subList(a, b)
            val made = turn.filterIsInstance<StepItem>().mapNotNull { s -> s.card?.let { s.key to it } }
            val unfinished = b == items.size && (going || stale && turn.lastOrNull() !is AssistantItem)
            if (made.isNotEmpty() && !unfinished) {
                val pasted = turn.filterIsInstance<AssistantItem>().flatMapTo(HashSet()) { ids(it.text) }
                made.associateBy { it.second.id }.values.let { all -> all.forEachIndexed { n, (step, card) -> if (card.id !in pasted && all.drop(n + 1).none { same(it.second.title, card.title) }) out[step] = card } }
            }
            a = b
        }
        return out
    }

    private val SPACES = Regex("\\s+")
    private fun same(a: String, b: String): Boolean = plain(a).let { it.isNotEmpty() && it == plain(b) }
    private fun plain(title: String) = title.trim().replace(SPACES, " ").lowercase()

    /** The server knows more than the title: it was made again with the same source. Then it is not drawn as a forgotten one. */
    fun replaced(made: MadeCard, cards: Map<String, ChatCard>): Boolean = cards[made.id]?.live?.reason == LiveReason.Replaced

    /** "As of Dec 25, 2026, 2:05 PM", the server's own words. */
    fun asOf(at: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        "As of " + java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy, h:mm a", java.util.Locale.US).format(Instant.ofEpochMilli(at).atZone(zone)).replace('\u202f', ' ')

    /**
     * [text] with the values that are shown now, and when they were true. The id goes: somewhere else the block is only its words.
     */
    fun shown(text: String, cards: Map<String, ChatCard>, zone: ZoneId = ZoneId.systemDefault()): String {
        if (cards.isEmpty() || !mentions(text)) return text
        val lines = text.replace("\r\n", "\n").split('\n')
        val out = ArrayList<String>()
        var i = 0
        while (i < lines.size) {
            val f = Markdown.fenceOpen(lines[i].trim())
            out += lines[i++]
            if (f == null) continue
            val from = i
            while (i < lines.size && !Markdown.isFenceClose(lines[i].trim(), f)) i++
            val body = lines.subList(from, i).joinToString("\n")
            if (i < lines.size) out += now(f.info.substringBefore(' ').lowercase(), f.info, body, cards, zone).split('\n') + lines[i++]
            else out += lines.subList(from, i)
        }
        return out.joinToString("\n")
    }

    private fun now(tag: String, info: String, body: String, cards: Map<String, ChatCard>, zone: ZoneId): String {
        if (tag == "details") return shown(body, cards, zone)
        if (tag != "ui") return body
        val b = Markdown.parse("~~~~~~~~$info\n$body\n~~~~~~~~").singleOrNull() as? UiBlock ?: return body
        val c = cards[idOf(b) ?: return body] ?: return body
        val at = c.live?.at ?: return if (c.live == null) c.source.toString() else body
        return JsonObject(linkedMapOf("type" to JsonPrimitive("stack"), "children" to JsonArray(listOf(c.source, JsonObject(linkedMapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive(asOf(at, zone)))))))).toString()
    }
}
