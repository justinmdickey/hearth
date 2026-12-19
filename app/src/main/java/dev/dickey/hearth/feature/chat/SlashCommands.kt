package dev.dickey.hearth.feature.chat

enum class SlashCommand(val names: List<String>, val hint: String) {
    New(listOf("/new", "/clear"), "Start a fresh conversation"),
    Compact(listOf("/compact"), "Shrink the conversation");

    val primary get() = names.first()
}

object SlashCommands {
    /** Exactly a command (and nothing else) is a command; anything else is sent to the assistant as typed. */
    fun parse(text: String): SlashCommand? {
        val t = text.trim().lowercase()
        return SlashCommand.entries.firstOrNull { t in it.names }
    }

    /** The popup: shown while the input starts with "/" and has no space yet. */
    fun suggest(text: String): List<SlashCommand> {
        if (!text.startsWith("/") || text.any { it.isWhitespace() }) return emptyList()
        val t = text.lowercase()
        return SlashCommand.entries.filter { c -> c.names.any { it.startsWith(t) } }
    }
}
