package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.model.ChatSessions
import dev.dickey.hearth.model.Handoff
import dev.dickey.hearth.model.ModelInfo
import java.time.ZoneId

/** The handoff card as drawn: nothing here is decided by the phone, the lists are the server's. */
data class HandoffUi(
    val id: String, val line: String, val caption: String, val first: String, val carried: List<String>, val notCarried: List<String>,
    /** "Sent with your next message." while it waits; null once it went. */
    val foot: String?, val folded: String, val spoken: String,
)

/** One group of the picker: its models, or one muted row saying why none can be used. */
data class PickGroup(val provider: String, val title: String, val models: List<ModelInfo>, val blocked: String? = null)

/** 1.29: a chat that changes engine keeps its earlier parts, and the next engine starts from a summary. All sentences, no screen. */
object HandoffLogic {
    const val BUSY = "You can switch when this run ends."
    private fun name(n: String?, fallback: String) = n?.trim()?.takeIf { it.isNotEmpty() } ?: fallback

    fun ui(h: Handoff, sent: Boolean, zone: ZoneId = ZoneId.systemDefault()): HandoffUi {
        val old = name(h.from.name, "the other model"); val new = name(h.to.name, "the new model")
        val time = ProjectLogic.clock(h.at, zone)
        val pending = h.pending && !sent
        val first = if (h.resumed) "$new still has its own memory of this chat. It also gets what happened while it was away:" else "$new starts from a summary, not from $old\u2019s memory."
        val carried = h.carried.map { it.label }; val not = h.notCarried.map { it.label }
        val foot = if (pending) "Sent with your next message." else null
        return HandoffUi(
            h.id, (if (h.resumed) "Switched back from $old to $new" else "Switched from $old to $new") + " · $time",
            (if (h.resumed) "Back to $new" else "Handoff to $new"), first, carried, not, foot, "Handed off to $new · $time",
            buildString {
                append(if (h.resumed) "Back to $new. " else "Handoff to $new. ")
                if (carried.isNotEmpty()) append("It gets: " + carried.joinToString(", ") + ". ")
                if (not.isNotEmpty()) append("It does not get: " + not.joinToString(", ") { it.removePrefix("Not ").removePrefix("not ") } + ". ")
                append(foot ?: "Sent.")
            }.trim(),
        )
    }

    /** The handoff that led into the session the chat runs in now, or null (a chat that never changed engine). */
    fun current(s: ChatSessions?, active: String): Handoff? = s?.handoffs?.lastOrNull { it.to.sessionId == active } ?: s?.handoffs?.lastOrNull()?.takeIf { it.to.sessionId == null }

    /** The earlier parts to read, oldest first: every session of the chat except the one it runs in now, once each. */
    fun earlier(s: ChatSessions, active: String): List<String> = s.sessions.map { it.sessionId }.filter { it != active }.distinct()

    /** "Earlier · with Claude Opus": named after the model that part ran on, when a handoff says. */
    fun earlierTitle(s: ChatSessions, sessionId: String): String =
        (s.handoffs.lastOrNull { it.from.sessionId == sessionId }?.from?.name ?: s.handoffs.lastOrNull { it.to.sessionId == sessionId }?.to?.name)?.trim()?.takeIf { it.isNotEmpty() }?.let { "Earlier · with $it" } ?: "Earlier"

    fun sameEngine(model: String) = "Now with $model · same chat, same files"

    /** What a refused switch says. The server's sentence when it has one. */
    fun refused(code: String?, message: String?, offline: Boolean): String = when {
        offline -> "Couldn\u2019t switch: no connection. The chat is as it was."
        code == "busy" -> BUSY
        !message.isNullOrBlank() -> message
        else -> "Couldn\u2019t switch the model. The chat is as it was."
    }

    private fun heading(provider: String, names: Map<String, String>) = when (provider) {
        "claude-code" -> "Claude"
        "llm-collective" -> (names[provider] ?: "LLM Collective") + " · on your server"
        else -> names[provider] ?: provider
    }
    private fun rank(provider: String, names: Map<String, String>) = dev.dickey.hearth.feature.profiles.ProviderOrder.rank(provider, names[provider])

    /**
     * The picker's groups from a list that says what may be used: Ghost first, then Claude, then the rest by name.
     * A provider that is switched off for the profile is not listed at all; one that is on but cannot answer is one muted row saying why.
     */
    fun groups(models: List<ModelInfo>, names: Map<String, String>): List<PickGroup> =
        models.groupBy { it.provider }.entries.sortedWith(compareBy({ rank(it.key, names) }, { (names[it.key] ?: it.key).lowercase() })).mapNotNull { (prov, list) ->
            val usable = list.filter { it.usable != false }
            val title = heading(prov, names)
            when {
                usable.isNotEmpty() -> PickGroup(prov, title, usable)
                list.all { it.reasonCode == "off_for_profile" } -> null
                else -> PickGroup(prov, title, emptyList(), blockedLine(list.firstOrNull { it.reasonCode != "off_for_profile" } ?: list.first()))
            }
        }

    fun blockedLine(m: ModelInfo): String = when (m.reasonCode) {
        "not_signed_in" -> "Not signed in on this server"
        "no_key" -> "No key saved"
        "unreachable" -> "Not answering right now"
        else -> m.reason?.takeIf { it.isNotBlank() } ?: "Can\u2019t be used right now"
    }
}
