package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.feature.profiles.ConnectorLogic
import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.model.ConnectorParse
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonObject

/**
 * What you approve is what runs. The rules every place that draws or answers an approval follows:
 * the exact text, nothing hidden in it, and no Allow for text that is not whole.
 */
object ApprovalText {
    /** A server from before it said so cut the text here without a word. Text this long from one is treated as cut. */
    const val OLD_SERVER_CUT = 2000
    /** A command up to this long, on one line, is a notification's text as it is. A longer one says how much more there is. */
    const val NOTE_LINE = 60
    /** What an open notification shows of a longer command. */
    private const val NOTE_LINES = 8
    private const val NOTE_CHARS = 400

    /**
     * [s] as it must be drawn: every character that draws as nothing, moves the text around it, or passes for a plain space or line
     * break is written out. Line feeds and tabs stay. A carriage return, an escape, a right-to-left override and the like cannot hide
     * what follows.
     */
    fun visible(s: String): String {
        if (s.none { needsMark(it.code) || it.isSurrogate() }) return s
        val out = StringBuilder(s.length + 16)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp == '\n'.code || cp == '\t'.code -> out.appendCodePoint(cp)
                needsMark(cp) -> out.append("\u27e8U+").append(String.format("%04X", cp)).append('\u27e9')
                else -> out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    private fun needsMark(cp: Int): Boolean {
        if (cp == '\n'.code || cp == '\t'.code || cp == ' '.code) return false
        if (cp < 0x20 || cp in 0x7f..0x9f) return true
        if (cp < 0xa0) return false
        if (cp == 0x2800 || cp == 0x3164 || cp == 0x115f || cp == 0x1160 || cp == 0xffa0) return true   // letters that draw as blank
        return when (Character.getType(cp).toByte()) {
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            Character.SPACE_SEPARATOR, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> true
            else -> false
        }
    }

    /** True when [s] holds nothing [visible] had to write out. */
    fun plain(s: String) = visible(s) == s

    /** The card for one `confirm` request from the server, or null when it is not one. */
    fun card(r: JsonObject): ApprovalCard? {
        if (r.str("method") != "confirm") return null
        val id = r.str("id") ?: return null
        val title = r.str("title").orEmpty()
        val detail = r.str("message").orEmpty()
        val said = r.bool("truncated")
        return ApprovalCard(
            id, headline(title), detail,
            truncated = said ?: (detail.length >= OLD_SERVER_CUT),
            detailLength = r.long("detailLength")?.toInt(),
            tool = r.str("tool"),
            connector = ConnectorParse.ask(r),
        )
    }

    /** "Hearth wants to: run a command" -> "run a command". */
    fun headline(title: String): String = title.removePrefix("Hearth wants to:").removePrefix("Hearth wants to").trim().ifBlank { title.ifBlank { "do something" } }

    /** The words over the title. A connector says so in words the app writes itself, so no name of one can pass for the shell. */
    fun heading(card: ApprovalCard) = if (card.connector != null) "Hearth wants to use a connector" else "Hearth wants to"
    fun title(card: ApprovalCard): String = (card.connector?.let(ConnectorLogic::askTitle) ?: visible(card.summary)).replaceFirstChar { it.uppercase() }

    /** "Always allow" stands under the rule of Allow, only for a connector's tool the server says it may be, and never for one that deletes. */
    fun mayAlways(card: ApprovalCard) = mayAlways(card.connector, card.truncated)
    fun mayAlways(ask: dev.dickey.hearth.model.ConnectorAsk?, truncated: Boolean) = ask != null && ask.whole && ask.canAlways && !ask.destructive && !truncated

    /** Allow works at once, however long the text is, and never for text that is not whole. */
    fun mayAllow(card: ApprovalCard) = !card.truncated

    /** What a box that is too small for its text says about the rest. */
    fun more(lines: Int) = if (lines == 1) "1 more line" else "%,d more lines".format(java.util.Locale.US, lines)

    /** One short line under the text when Allow is held back, or null. */
    fun hold(card: ApprovalCard): String? = if (!card.truncated) null else card.detailLength?.takeIf { it > card.detail.length }?.let { "Only part of ${"%,d".format(java.util.Locale.US, it)} characters is shown, so it can’t be allowed" } ?: "Only part is shown, so it can’t be allowed"

    /** A notification offers Allow only for a whole command without anything hidden in it, long or short. Only the shell: its text is the
     * command itself, while another tool's text does not say on its own what will be done with it. */
    fun noteMayAllow(detail: String, truncated: Boolean, tool: String?) =
        tool == "bash" && !truncated && detail.isNotBlank() && '\t' !in detail && plain(detail) && detail == detail.trim()

    /** The command as a notification shows it, closed and open. Where it does not show all of it, it says how much more there is. */
    fun noteText(command: String): Pair<String, String> {
        if (command.length <= NOTE_LINE && '\n' !in command) return command to command
        fun part(lines: Int, chars: Int, between: String): String {
            val head = command.lineSequence().take(lines).joinToString("\n").let { if (it.length <= chars) it else it.take(chars).let { h -> if (h.last().isHighSurrogate()) h.dropLast(1) else h } }
            val rest = command.substring(head.length)
            // The rest of a line that was cut is said in characters, unless whole lines follow it.
            val left = rest.count { it == '\n' }
            return when {
                rest.isEmpty() -> head
                left > 0 -> "$head$between${more(left)}"
                else -> "$head$between${if (rest.length == 1) "1 more character" else "%,d more characters".format(java.util.Locale.US, rest.length)}"
            }
        }
        return part(1, NOTE_LINE / 2, " \u2026 ") to part(NOTE_LINES, NOTE_CHARS, " \u2026\n")
    }
}
