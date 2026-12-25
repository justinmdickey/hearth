package dev.dickey.hearth.feature.live

import dev.dickey.hearth.feature.chat.ApprovalText
import dev.dickey.hearth.feature.projects.ProjectLogic
import dev.dickey.hearth.net.ProjectsException
import dev.dickey.hearth.net.arr
import dev.dickey.hearth.net.bool
import dev.dickey.hearth.net.long
import dev.dickey.hearth.net.obj
import dev.dickey.hearth.net.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** [Stale]: the newest try failed, the values are the last good ones. */
enum class LiveState { Ok, Stale, Off }

/** Why a card is in its state. [Replaced]: the assistant made it again in the same turn. [Other]: something that is said in the server's own sentence, a failure or not. */
enum class LiveReason { Waiting, Look, Archived, Deleted, OffPerson, OffServer, Replaced, Other }

/** How fresh the values of a live card are. [at] = when they were true, in ms. [reason]: null while it is fine. */
data class Live(val id: String, val state: LiveState, val at: Long?, val error: String?, val reason: LiveReason? = LiveLogic.reason(null, state, error))

/** The line under a live card. [warns]: the values may not be true any more. */
data class LiveLine(val words: String, val warns: Boolean)

/** One thing the server reads again and again. [placed]: a card shows it. [script]: the whole text, when it has one. [project]: the name of the project whose page has the card, or the title of the chat that has it. [rests]: that project is archived. */
data class LiveWidget(val live: Live, val title: String, val placed: Boolean, val on: Boolean, val source: String, val every: Long, val script: String?, val project: String? = null, val rests: Boolean = false) {
    val name: String get() = title.ifEmpty { source }
    /** Without a title the source is its name already. */
    val about: String get() = listOfNotNull(project, source.takeIf { title.isNotEmpty() }, LiveLogic.every(every).takeIf { every > 0 }).joinToString(" \u00b7 ")
}

/**
 * Cards that keep themselves up to date (PROTOCOL.md "Live cards"): how fresh one is, in words, and the list of what is being read.
 * Nothing here knows where a card is shown. The desktop app says the same words, tested against the same file.
 */
object LiveLogic {
    const val TITLE = "Live cards"
    const val REFRESH = "Refresh now"
    const val REFRESHING = "Updating\u2026"
    const val NONE = "No live cards yet"
    const val ASK_FOR_ONE = "Ask Hearth in a chat for a card that stays up to date."
    /** Over the ones no card uses: the server keeps them a while, for Undo. */
    const val NOT_SHOWN = "Not shown"
    const val SCRIPT = "Script"
    /** The app says this often that somebody looks. */
    const val LOOK_EVERY = 60_000L
    /** Nobody looked for this long: what is here may be old, and no event has said so. */
    const val LOOK_HOLDS = 120_000L

    /** Null for a state this app does not know: the card then shows what the server wrote. */
    fun live(o: JsonObject?): Live? {
        val state = when (o?.str("state")) { "ok" -> LiveState.Ok; "stale" -> LiveState.Stale; "off" -> LiveState.Off; else -> return null }
        val error = o.str("error")?.let(ApprovalText::visible)?.trim()?.takeIf { it.isNotEmpty() }
        return Live(o.str("id")?.takeIf { it.isNotEmpty() } ?: return null, state, o.long("at"), error, reason(o.str("reason"), state, error))
    }

    /** The server's [code] for it. An older server sends none, and a later one may have new words: then its sentence tells, which never changes. */
    internal fun reason(code: String?, state: LiveState, error: String?): LiveReason? = when {
        state == LiveState.Ok -> null
        state == LiveState.Off -> when (code) { "off_person" -> LiveReason.OffPerson; "off_server" -> LiveReason.OffServer; "replaced" -> LiveReason.Replaced; else -> if (error == null) LiveReason.OffPerson else LiveReason.OffServer }
        else -> when (code) {
            "waiting" -> LiveReason.Waiting; "look" -> LiveReason.Look; "archived" -> LiveReason.Archived; "deleted" -> LiveReason.Deleted
            "failed", "late", "unavailable" -> LiveReason.Other
            else -> when {
                error == null -> LiveReason.Other
                error.startsWith("It is being read again") -> LiveReason.Waiting
                error.startsWith("It is read again") -> LiveReason.Look
                error == "This project is archived." -> LiveReason.Archived
                error == "This chat is deleted." -> LiveReason.Deleted
                else -> LiveReason.Other
            }
        }
    }

    /** [now] is this phone's clock: the age is right for a kept copy too. [rests]: its project is archived, and nothing reads it. */
    fun line(l: Live, now: Long, connected: Boolean, rests: Boolean = false): LiveLine {
        // Switched off by the server, not by the person: it says why. Where nothing is read anyway, that is no news.
        if (l.state == LiveState.Off) return LiveLine(listOfNotNull("Switched off", l.error.takeIf { !rests && l.reason != LiveReason.OffPerson }?.let(::first)).joinToString(" \u00b7 "), false)
        val age = l.at?.let { ProjectLogic.span((now - it).coerceAtLeast(0)) }.let { if (it == null) "Not read yet" else if (it == "just now") "Updated just now" else "Updated $it ago" }
        if (rests) return LiveLine("Archived \u00b7 $age", false)
        if (!connected) return LiveLine("Not connected \u00b7 $age", true)
        if (l.state == LiveState.Ok) return LiveLine(age, false)
        when (l.reason) {
            LiveReason.Waiting -> return LiveLine(if (l.at == null || age == "Updated just now") REFRESHING else "$age \u00b7 $REFRESHING", false)
            LiveReason.Look -> return LiveLine(age, false)
            else -> {}
        }
        return LiveLine("$age \u00b7 ${l.error?.trimEnd('.') ?: "Not up to date"}", true)
    }

    /** Old values that nothing went wrong with: nobody had the chat open. */
    private fun waits(l: Live): Boolean = l.reason == LiveReason.Waiting || l.reason == LiveReason.Look
    private fun first(s: String) = s.substringBefore(". ").trimEnd('.')

    /** What the server says about it, whole, where there is room for it. Null: nothing the line does not say already. */
    fun why(l: Live): String? = if (l.state == LiveState.Ok || waits(l)) null else l.error
    /** Its project was archived or its chat deleted: nothing reads it, and nobody can ask for that. */
    fun rests(l: Live): Boolean = l.reason == LiveReason.Archived || l.reason == LiveReason.Deleted

    /** Both in one line. Where it does not fit, it breaks between the two. */
    fun signed(words: String, by: String): String = "$words\u00a0\u00b7 " + by.replace(' ', '\u00a0')

    fun every(seconds: Long): String = when {
        seconds == 60L -> "Every minute"; seconds == 3600L -> "Every hour"; seconds == 86_400L -> "Every day"
        seconds % 3600 == 0L -> "Every ${seconds / 3600} hr"; seconds % 60 == 0L -> "Every ${seconds / 60} min"
        else -> "Every $seconds sec"
    }

    private fun source(o: JsonObject?): String = when (o?.str("type")) {
        "command" -> "A script"
        "device" -> o.str("entity")?.let(ApprovalText::visible)?.takeIf { it.isNotEmpty() }?.let { "A device, $it" } ?: "A device"
        "hearth" -> when (o.str("fact")) { "inbox" -> "Your Inbox"; "reminder" -> "Your next reminder"; "project_checks" -> "Project checks"; "project_changes" -> "Project changes"; "project_release" -> "Project releases"; else -> "Hearth" }
        else -> "Another source"
    }

    private fun widget(o: JsonObject): LiveWidget? {
        val on = o.bool("on") != false
        // A state of a later server: what the switch says still holds.
        val live = live(o) ?: live(JsonObject(o + ("state" to JsonPrimitive(if (on) "stale" else "off")))) ?: return null
        val place = o.obj("place"); val from = o.obj("source")
        // Read by nobody though it is on: only a project at rest does that to a card that is there.
        val inProject = place?.str("type") == "project"; val inChat = place?.str("type") == "chat"
        return LiveWidget(live, place?.str("title")?.let(ApprovalText::visible).orEmpty(), place != null, on, source(from), o.long("every") ?: 0L, from?.takeIf { it.str("type") == "command" }?.str("script")?.let(ApprovalText::visible),
            if (inProject || inChat) place?.str("name")?.let(ApprovalText::visible)?.takeIf { it.isNotEmpty() } else null, inProject && on && o.long("nextAt") == null)
    }

    /** The answer with all of them: first those that a card shows. */
    fun list(o: JsonObject): List<LiveWidget> = o.arr("widgets").orEmpty().mapNotNull { (it as? JsonObject)?.let(::widget) }.sortedBy { !it.placed }

    /** Why it did not work. */
    fun refused(e: ProjectsException): String = when {
        e.offline -> "Couldn\u2019t reach the server"
        e.status == 429 -> "It was read a moment ago"
        e.status == 409 && e.message.orEmpty().let { it.endsWith("is archived.") || it.endsWith("is deleted.") } -> e.message.orEmpty().trimEnd('.')
        e.status == 409 -> "This live card is switched off"
        e.status == 404 -> "This live card is no longer kept"
        else -> e.message.orEmpty().ifEmpty { "That didn\u2019t work" }
    }
}
