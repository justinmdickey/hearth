package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.voice.joinWords

/**
 * The last words of a dictation whose screen went away before the speech service had said them. The words so far are already in
 * that chat's box; what comes after is put there by whoever holds the box then: its new screen, or the copy on disk.
 */
class LateWords(private val onDisk: (chat: String, change: (String) -> String) -> Unit) {
    private class Holder(val take: (String, String) -> Unit)
    private val open = HashMap<String, Holder>()
    private val waiting = HashMap<String, Pair<String, String>>()

    /** The box of [chat] is on a screen: [take] gets what comes, and at once what came while there was none. Returns the way to let go. */
    @Synchronized fun hold(chat: String, take: (had: String, now: String) -> Unit): () -> Unit {
        val h = Holder(take)
        open[chat] = h
        waiting.remove(chat)?.let { (had, now) -> take(had, now) }
        return { letGo(chat, h) }
    }
    @Synchronized private fun letGo(chat: String, h: Holder) { if (open[chat] === h) open.remove(chat) }

    /** The dictation in [chat] ended with [now]; its box already holds [had]. */
    @Synchronized fun deliver(chat: String, had: String, now: String) {
        if (now == had || now.isBlank()) return
        val h = open[chat]
        if (h != null) { h.take(had, now); return }
        // Both: a screen that is being built right now may have read the disk already. Settling twice changes nothing.
        waiting[chat] = had to now
        onDisk(chat) { settle(it, had, now) }
    }

    companion object {
        /** [text] with the words so far replaced by the final ones. Words that are there already are not added again; words that were sent or changed meanwhile are followed by what is new. */
        fun settle(text: String, had: String, now: String): String = when {
            now.isBlank() || now == had || text.contains(now) -> text
            had.isNotBlank() && text.contains(had) -> text.replaceFirst(had, now)
            else -> joinWords(text, if (had.isNotBlank() && now.startsWith(had)) now.removePrefix(had) else now)
        }
    }
}
