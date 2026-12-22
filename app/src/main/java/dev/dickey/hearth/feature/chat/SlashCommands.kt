package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.model.CommandEntry

/** A command as typed: which one, and the rest of the line after its name (trimmed, may be empty). */
data class SlashInvocation(val command: CommandEntry, val args: String = "")

/** What Send does with a line that starts with "/": run a command, wait (a prefix of several: the popup stays), or send it as a message. */
sealed interface SlashSend {
    data class Run(val invocation: SlashInvocation) : SlashSend
    data object Hold : SlashSend
    data object Message : SlashSend
}

/** What a tap on a popup row does: run the command now, or put `/name ` in the field for its arguments. */
sealed interface SlashTap {
    data class Run(val command: CommandEntry) : SlashTap
    data class Fill(val text: String) : SlashTap
}

object SlashCommands {
    /** Built-in fallback: /new and /compact, the two every server understands, run by the app as before 1.15. */
    val BUILTIN = listOf(
        CommandEntry("new", "Start a new chat", run = "client", target = "new"),
        CommandEntry("compact", "Shrink this chat", "[instructions]", run = "client", target = "compact"),
    )

    /** run -> the targets this app knows. A command with any other run or target is hidden (a newer server may add some). */
    private val KNOWN = mapOf(
        "client" to setOf("new", "compact"),
        "picker" to setOf("model", "effort"),
        "panel" to setOf("context", "usage", "status"),
        "prompt" to null,
    )

    /** The commands this app can run, in the server's order. An empty result falls back to [BUILTIN]. */
    fun usable(commands: List<CommandEntry>): List<CommandEntry> = commands.filter { c ->
        c.run in KNOWN && KNOWN[c.run].let { it == null || c.target in it }
    }.distinctBy { it.name }.ifEmpty { BUILTIN }

    /** A source tag for pass-through rows ("Skill", "Command", "Plugin"); null for Hearth's own and Claude's built-ins. */
    fun sourceTag(c: CommandEntry): String? = when (c.source) { "skill" -> "Skill"; "command" -> "Command"; "plugin" -> "Plugin"; else -> null }

    /**
     * A typed line as a command: `/name` or `/name args`, matched on the name or an alias (any case). A command that takes no arguments
     * (no hint, not a picker, not a prompt) with text after it is not a command: the line goes to the assistant as typed.
     */
    fun match(text: String, commands: List<CommandEntry>): SlashInvocation? {
        val t = text.trim()
        if (!t.startsWith("/") || t.length < 2) return null
        val head = t.drop(1).takeWhile { !it.isWhitespace() }.lowercase()
        val args = t.drop(1 + head.length).trim()
        val c = commands.firstOrNull { it.name == head } ?: commands.firstOrNull { head in it.aliases } ?: return null
        if (args.isNotEmpty() && !takesArgs(c)) return null
        return SlashInvocation(c, args)
    }

    /** True when something may follow the name: a hint says so, a picker takes a value, a prompt passes anything on. */
    fun takesArgs(c: CommandEntry): Boolean = c.argumentHint.isNotBlank() || c.run == "picker" || c.run == "prompt"

    /**
     * What Send does with the field. An exact command (with its arguments) runs. A bare prefix such as "/mo" runs only when exactly
     * one command (by name or alias) starts with it; a prefix of several does nothing, so "/co" never compacts by surprise.
     * Anything else (no match, text before the slash, a lone slash) is a message.
     */
    fun forSend(text: String, commands: List<CommandEntry>): SlashSend {
        match(text, commands)?.let { return SlashSend.Run(it) }
        val t = text.trim()
        if (!t.startsWith("/") || t.length < 2 || t.any { it.isWhitespace() }) return SlashSend.Message
        val all = suggest(t, commands)
        return when (all.size) { 0 -> SlashSend.Message; 1 -> SlashSend.Run(SlashInvocation(all.first())); else -> SlashSend.Hold }
    }

    /**
     * The popup: shown while the field starts with "/" and has no space yet. Exact name first, then names that start with what was typed,
     * then aliases that do, each in the server's order.
     */
    fun suggest(text: String, commands: List<CommandEntry>): List<CommandEntry> {
        if (!text.startsWith("/") || text.any { it.isWhitespace() }) return emptyList()
        val t = text.drop(1).lowercase()
        val exact = commands.filter { it.name == t }
        val byName = commands.filter { it.name.startsWith(t) && it.name != t }
        val byAlias = commands.filter { c -> c !in byName && c.name != t && c.aliases.any { it.startsWith(t) } }
        return exact + byName + byAlias
    }

    /** A row tap: a command with arguments to type fills `/name ` (pickers open their sheet instead); the rest run at once. */
    fun tap(c: CommandEntry): SlashTap = if (c.run != "picker" && takesArgs(c) && c.argumentHint.isNotBlank()) SlashTap.Fill(c.slash + " ") else SlashTap.Run(c)
}
