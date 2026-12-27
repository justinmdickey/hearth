package dev.dickey.hearth.feature.profiles

/** Which provider lists first. Ghost (the owner's own machine, served as llm-collective) first, then Claude, then the rest by name. Pure. */
object ProviderOrder {
    /** A provider is Ghost when its id or name says so, or when it is the server's own llm-collective. */
    fun isGhost(id: String?, name: String? = null): Boolean {
        val s = listOfNotNull(id, name).joinToString(" ").lowercase()
        return "ghost" in s || "llm-collective" in s
    }

    /** 0 for Ghost, 1 for Claude Code, 2 for everything else. */
    fun rank(id: String, name: String? = null): Int = when {
        isGhost(id, name) -> 0
        id.equals("claude-code", ignoreCase = true) -> 1
        else -> 2
    }

    /** [items] in provider order: Ghost, Claude, then the rest by [name] (falling back to [id]), stable within a rank. */
    fun <T> sorted(items: List<T>, id: (T) -> String, name: (T) -> String?): List<T> =
        items.sortedWith(compareBy({ rank(id(it), name(it)) }, { (name(it) ?: id(it)).lowercase() }))
}