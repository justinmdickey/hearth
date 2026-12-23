package dev.dickey.hearth.feature.chat

import dev.dickey.hearth.net.LinkState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The one quiet line under the header while a chat is not attached. [action] is the word at its right ("Try again"), or null. */
data class SavedLine(val text: String, val action: String? = null)

/**
 * A chat that is not attached shows only what this phone saved. It must never pass for the live chat: this says so, in one line,
 * with when the copy was saved and what the app is doing about it. Pure.
 */
object SavedCopyLogic {
    const val GONE = "This chat is no longer on the server"
    const val FAILED = "Couldn't load this chat"
    const val RETRY = "Try again"

    /**
     * Null when attached (the transcript is current) or for the empty new chat. [slow] is true once this has gone on for about
     * three seconds: a connection that takes that long is a reconnect, whatever the socket calls it. [opening] is true for the
     * first second: a chat that attaches normally opens without the line flashing by. A failure is said at once.
     */
    fun line(
        attached: Boolean, draft: Boolean, link: LinkState, slow: Boolean, failed: Boolean, errorCode: String?,
        hasItems: Boolean, savedAt: Long?, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault(), opening: Boolean = false,
    ): SavedLine? {
        if (attached || draft) return null
        if (opening && !failed && (link == LinkState.Connected || link == LinkState.Connecting || link == LinkState.Idle)) return null
        val (state, action) = when {
            failed && errorCode == "not_found" -> GONE to null
            failed -> FAILED to RETRY
            link is LinkState.Reconnecting -> "Reconnecting…" to null
            link == LinkState.Connected || link == LinkState.Connecting -> (if (slow) "Reconnecting…" else "Connecting…") to null
            // Not started yet looks like connecting for a moment; after that it is simply offline.
            link == LinkState.Idle && !slow -> "Connecting…" to null
            else -> "Offline" to RETRY
        }
        if (!hasItems) return SavedLine(state, action)
        val head = if (savedAt != null) "Saved copy from ${time(savedAt, now, zone)}" else "Saved copy"
        return SavedLine("$head · ${state.replaceFirstChar { it.lowercase() }}", action)
    }

    private val TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val DAY = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US)

    /** "1:51 PM" for today, "Dec 3, 1:51 PM" for another day. */
    fun time(at: Long, now: Long, zone: ZoneId): String {
        val then = Instant.ofEpochMilli(at).atZone(zone)
        return (if (then.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) TIME else DAY).format(then)
    }
}
