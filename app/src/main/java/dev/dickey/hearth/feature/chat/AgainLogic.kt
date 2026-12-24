package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.model.ApprovalCard
import dev.dickey.hearth.model.ChatCan

/** Changing one's own message and going on from there. Pure. */
object AgainLogic {
    const val CHANGE = "Change message"
    const val RETRY = "Try again"
    const val CHANGE_SEND = "Change and send"
    /** Asked only where the old version used a tool that does more than look. */
    const val STAYS = "The chat goes back to this message. Files that were changed, commits and anything already sent stay as they are."
    const val LOST = "No answer from the server. Try again: it is sent only once."

    /** Whether [m] can be changed or tried again from here: only where the server says this chat can, and while nothing runs. */
    fun can(m: UserItem, can: ChatCan?, connected: Boolean, busy: Boolean): Boolean =
        connected && !busy && can?.again?.ok == true && m.entryId != null && m.automation == null && !m.queued && !m.failed

    /** The versions of [m] before the one in the chat, oldest first: each is everything that stood from that message to the end. */
    fun older(m: UserItem, rewinds: Map<String, Rewind>): List<List<ChatItem>> {
        val out = ArrayList<List<ChatItem>>()
        var at: UserItem? = m
        while (out.size < rewinds.size) {
            val was = at?.before?.let { rewinds[it] }?.items ?: break
            out += was
            at = was.firstOrNull() as? UserItem
        }
        return out.reversed()
    }

    /** "1 of 3" for version [n] of a message that stands at [of] now. */
    fun label(n: Int, of: Int) = "$n of $of"

    /** An answered request goes with the version it was asked in; without this it would stand at the end of the new one. */
    fun approvals(all: List<ApprovalCard>, rewinds: Map<String, Rewind>): List<ApprovalCard> {
        if (rewinds.isEmpty() || all.isEmpty()) return all
        val gone = rewinds.values.flatMap { r -> r.items.map { it.key } }.toSet()
        return all.filterNot { it.status != dev.dickey.hearth.model.ApprovalStatus.Pending && it.after in gone }
    }
}
